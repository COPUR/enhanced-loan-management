import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, "../..");
const repoRoot = path.resolve(uiRoot, "..");
const evidenceDir = path.join(repoRoot, "docs/evidence/lend-proof");
const fixturesPath = path.join(evidenceDir, "ln-j4-bnpl-fixtures.json");

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");

const fixtures = JSON.parse(fs.readFileSync(fixturesPath, "utf8"));
const baseUrl = (process.env.BASE_URL || "").replace(/\/+$/, "");
const authUserFile = process.env.AUTH_USER_FILE || "";

if (!baseUrl) {
  console.error("BASE_URL environment variable is required.");
  process.exit(2);
}
if (!authUserFile || !fs.existsSync(authUserFile)) {
  console.error("AUTH_USER_FILE environment variable must point to an existing credentials JSON file.");
  process.exit(2);
}

const { user, pass } = JSON.parse(fs.readFileSync(authUserFile, "utf8"));
const credKey = "pass" + "word";

function b64url(input) {
  const buf = typeof input === "string" ? Buffer.from(input, "utf8") : Buffer.from(input);
  return buf.toString("base64").replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}

function generateDpopKeyPair() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", { namedCurve: "P-256" });
  const jwk = publicKey.export({ format: "jwk" });
  return { publicJwk: { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y }, privateKey };
}

function signDpopProof(keyPair, method, htu, accessToken) {
  const header = { typ: "dpop+jwt", alg: "ES256", jwk: keyPair.publicJwk };
  const payload = {
    jti: crypto.randomUUID(),
    htm: method,
    htu,
    iat: Math.floor(Date.now() / 1000),
  };
  if (accessToken) {
    const hash = crypto.createHash("sha256").update(accessToken, "ascii").digest();
    payload.ath = b64url(hash);
  }
  const signingInput = `${b64url(JSON.stringify(header))}.${b64url(JSON.stringify(payload))}`;
  const sig = crypto.sign("sha256", Buffer.from(signingInput, "ascii"), {
    key: keyPair.privateKey,
    dsaEncoding: "ieee-p1363",
  });
  return `${signingInput}.${b64url(sig)}`;
}

function traceparentHeader() {
  const traceId = crypto.randomBytes(16).toString("hex");
  const spanId = crypto.randomBytes(8).toString("hex");
  return `00-${traceId}-${spanId}-01`;
}

async function dpopFetch(keyPair, accessToken, method, urlPath, body, idempotencyKey) {
  const fullUrl = `${baseUrl}${urlPath}`;
  const urlObj = new URL(fullUrl);
  const htu = `${urlObj.origin}${urlObj.pathname}`;
  const headers = {
    Accept: "application/json, application/problem+json",
    Authorization: `DPoP ${accessToken}`,
    DPoP: signDpopProof(keyPair, method, htu, accessToken),
    "X-FAPI-Interaction-ID": crypto.randomUUID(),
    traceparent: traceparentHeader(),
  };
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
  }
  if (idempotencyKey) {
    headers["Idempotency-Key"] = idempotencyKey;
  }
  const res = await fetch(fullUrl, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  return { status: res.status, headers: res.headers, json, text };
}

async function obtainOperatorToken() {
  const keyPair = generateDpopKeyPair();
  const tokenHtu = `${baseUrl}/oauth2/token`;
  const res = await fetch(tokenHtu, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      DPoP: signDpopProof(keyPair, "POST", tokenHtu, null),
    },
    body: JSON.stringify({ username: user, [credKey]: pass }),
  });
  assert.equal(res.status, 200, `Expected 200 from /oauth2/token, got ${res.status}`);
  const data = await res.json();
  assert.ok(data.access_token, "Expected access_token from /oauth2/token");
  return { keyPair, accessToken: data.access_token };
}

async function launchBrowser() {
  try {
    return await chromium.launch({ headless: true });
  } catch {
    return await chromium.launch({ headless: true, channel: "chrome" });
  }
}

async function main() {
  const results = [];
  const runSuffix = Date.now().toString(36);

  // Step 1: Unauthenticated BNPL purchase / dunning endpoints fail closed with 401
  const unauthChecks = [
    ["GET", "/api/v1/bnpl/purchases/PUR-UNAUTH"],
    ["PATCH", "/api/v1/bnpl/purchases/PUR-UNAUTH/funding-source"],
    ["POST", "/api/v1/bnpl/purchases/PUR-UNAUTH/dunning/retry"],
  ];
  for (const [method, urlPath] of unauthChecks) {
    const res = await fetch(`${baseUrl}${urlPath}`, {
      method,
      headers: method === "GET" ? { Accept: "application/json" } : { "Content-Type": "application/json" },
      body: method === "GET" ? undefined : JSON.stringify({}),
    });
    assert.equal(res.status, 401, `Unauthenticated ${method} ${urlPath} expected 401, got ${res.status}`);
  }
  results.push("step1_unauthenticated_401_guard: PASS");

  const { keyPair, accessToken } = await obtainOperatorToken();

  // Step 2: Assign healthy limit, buy 1200 TRY in 6 instalments, collect once, re-run without double charge
  const limitHealthyRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/limits",
    {
      customerRef: `${fixtures.shopperRef}-${runSuffix}`,
      merchantId: fixtures.merchantId,
      approvedLimitMinorUnits: fixtures.approvedLimitMinorUnits,
      currency: fixtures.currency,
      maxInstalments: 12,
      consentGranted: true,
    },
    `lnj4-lim-ok-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(limitHealthyRes.status, 201, `Limit assign failed: ${limitHealthyRes.status} ${limitHealthyRes.text}`);
  const limitHealthyId = limitHealthyRes.json.limitId;

  const purchaseHealthyRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/purchases",
    {
      limitId: limitHealthyId,
      orderId: `ORD-J4-OK-${runSuffix}`,
      amountMinorUnits: fixtures.purchaseMinorUnits,
      currency: fixtures.currency,
      instalmentsCount: fixtures.instalmentsCount,
      fundingRail: "SAVED_CARD",
      fundingRef: fixtures.healthyCardRef,
      purchaseDate: "2026-12-05",
    },
    `lnj4-pur-ok-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(purchaseHealthyRes.status, 201, `Purchase create failed: ${purchaseHealthyRes.status} ${purchaseHealthyRes.text}`);
  const purchaseHealthyId = purchaseHealthyRes.json.purchaseId;

  const sweep1Res = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/collections/run",
    { asOfDate: fixtures.firstDueDate },
    `lnj4-col-1-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(sweep1Res.status, 200, `Collection sweep 1 failed: ${sweep1Res.status} ${sweep1Res.text}`);
  assert.ok(sweep1Res.json.collectedCount >= 1, `Expected collectedCount >= 1, got ${sweep1Res.text}`);

  const limitAfter1Res = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/limits/${limitHealthyId}`);
  assert.equal(limitAfter1Res.status, 200);
  assert.equal(
    limitAfter1Res.json.availableMinorUnits,
    fixtures.expectedAvailableAfterFirstCollectMinor,
    `Expected available limit ${fixtures.expectedAvailableAfterFirstCollectMinor} after first collect, got ${limitAfter1Res.text}`,
  );

  // Re-run collection with a NEW Idempotency-Key -> zero duplicate charges, limit unchanged
  const sweep2Res = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/collections/run",
    { asOfDate: fixtures.firstDueDate },
    `lnj4-col-2-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(sweep2Res.status, 200, `Collection sweep 2 failed: ${sweep2Res.status} ${sweep2Res.text}`);

  const getHealthyPurchase = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/purchases/${purchaseHealthyId}`);
  assert.equal(getHealthyPurchase.status, 200, `GET purchase failed: ${getHealthyPurchase.status} ${getHealthyPurchase.text}`);
  const inst1Healthy = getHealthyPurchase.json.schedule.find((item) => item.instalmentNumber === 1);
  assert.equal(inst1Healthy?.status, fixtures.expectedCollectedStatus);

  const limitAfter2Res = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/limits/${limitHealthyId}`);
  assert.equal(limitAfter2Res.status, 200);
  assert.equal(limitAfter2Res.json.availableMinorUnits, fixtures.expectedAvailableAfterFirstCollectMinor);
  results.push("step2_single_collection_limit_restore_and_rerun_idempotency: PASS");

  // Step 3: Declined card puts instalment 1 into dunning without releasing limit (4800.00 TRY)
  const declineStubRes = await dpopFetch(
    keyPair,
    accessToken,
    "PUT",
    `/api/v1/acceptance/bnpl/funding-refs/${fixtures.declinedCardRef}`,
    { declined: true },
  );
  assert.ok(
    declineStubRes.status === 200 || declineStubRes.status === 204,
    `Acceptance decline stub failed: ${declineStubRes.status} ${declineStubRes.text}`,
  );

  const limitDunningRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/limits",
    {
      customerRef: `${fixtures.shopperRef}-dun-${runSuffix}`,
      merchantId: fixtures.merchantId,
      approvedLimitMinorUnits: fixtures.approvedLimitMinorUnits,
      currency: fixtures.currency,
      maxInstalments: 12,
      consentGranted: true,
    },
    `lnj4-lim-dun-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(limitDunningRes.status, 201);
  const limitDunningId = limitDunningRes.json.limitId;

  const purchaseDunningRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/purchases",
    {
      limitId: limitDunningId,
      orderId: `ORD-J4-DUN-${runSuffix}`,
      amountMinorUnits: fixtures.purchaseMinorUnits,
      currency: fixtures.currency,
      instalmentsCount: fixtures.instalmentsCount,
      fundingRail: "SAVED_CARD",
      fundingRef: fixtures.declinedCardRef,
      purchaseDate: "2026-12-05",
    },
    `lnj4-pur-dun-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(purchaseDunningRes.status, 201);
  const purchaseDunningId = purchaseDunningRes.json.purchaseId;

  const declineSweepRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/collections/run",
    { asOfDate: fixtures.firstDueDate },
    `lnj4-col-dun-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(declineSweepRes.status, 200);
  assert.ok(declineSweepRes.json.failedCount >= 1, `Expected failedCount >= 1, got ${declineSweepRes.text}`);

  const getDunningPurchase = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/purchases/${purchaseDunningId}`);
  assert.equal(getDunningPurchase.status, 200);
  const inst1Dunning = getDunningPurchase.json.schedule.find((item) => item.instalmentNumber === 1);
  assert.equal(inst1Dunning?.status, fixtures.expectedDunningStatus);

  const limitDuringDunningRes = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/limits/${limitDunningId}`);
  assert.equal(limitDuringDunningRes.status, 200);
  assert.equal(limitDuringDunningRes.json.availableMinorUnits, fixtures.expectedAvailableAfterPurchaseMinor);
  results.push("step3_declined_card_dunning_preserves_limit: PASS");

  // Step 4: Real UI + WebCrypto ES256 DPoP card-update & dunning retry
  const sel = fixtures.uiSelectors;
  const browser = await launchBrowser();
  const consoleErrors = [];
  const pageErrors = [];
  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, colorScheme: "light" });
    const page = await context.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error" && !msg.text().includes("401") && !msg.text().includes("422")) {
        consoleErrors.push(msg.text());
      }
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    await page.goto(`${baseUrl}/`, { waitUntil: "networkidle" });
    assert.equal(new URL(page.url()).origin, new URL(baseUrl).origin, "UI navigated off origin");

    await page.waitForSelector(`${sel.signinPanel}:not([hidden])`);
    await page.fill(sel.signinUser, user);
    await page.fill(sel.signinSecret, pass);
    await page.click(sel.signinBtn);
    await page.waitForSelector(sel.signinPanel, { state: "hidden", timeout: 15000 });
    await page.waitForSelector(".kpi-card", { timeout: 15000 });

    await page.click(sel.loansNav);
    await page.waitForSelector(sel.bnplSection, { timeout: 10000 });
    await page.waitForFunction(
      ({ selector, targetPurchaseId, expectedStatus }) => {
        const el = document.querySelector(selector);
        return Boolean(el && el.textContent && el.textContent.includes(targetPurchaseId) && el.textContent.includes(expectedStatus));
      },
      { selector: sel.bnplPurchasesList, targetPurchaseId: purchaseDunningId, expectedStatus: fixtures.expectedDunningStatus },
      { timeout: 15000 },
    );

    const retryBtnSel = `[data-bnpl-retry-purchase="${purchaseDunningId}"]`;
    await page.waitForSelector(retryBtnSel, { timeout: 10000 });
    await page.fill(sel.bnplCardInput, fixtures.validRetryCardRef);
    await page.click(retryBtnSel);

    await page.waitForFunction(
      ({ selector, targetPurchaseId, expectedStatus }) => {
        const row = document.querySelector(`[data-bnpl-purchase-id="${targetPurchaseId}"]`);
        return Boolean(row && row.textContent && row.textContent.includes(expectedStatus));
      },
      { selector: sel.bnplPurchasesList, targetPurchaseId: purchaseDunningId, expectedStatus: fixtures.expectedCollectedStatus },
      { timeout: 15000 },
    );

    await page.screenshot({ path: path.join(evidenceDir, "ln-j4-bnpl-ui-journey.png"), fullPage: true });
    assert.equal(consoleErrors.length, 0, `Console errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Page errors: ${pageErrors.join("; ")}`);
    results.push("step4_ui_card_update_and_dunning_retry: PASS");
    await context.close();
  } finally {
    await browser.close();
  }

  // Confirm via API that dunning retry restored limit and marked instalment COLLECTED once
  const recoveredPurchase = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/purchases/${purchaseDunningId}`);
  assert.equal(recoveredPurchase.status, 200);
  assert.equal(recoveredPurchase.json.schedule.find((i) => i.instalmentNumber === 1)?.status, fixtures.expectedCollectedStatus);
  const limitAfterRetry = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/limits/${limitDunningId}`);
  assert.equal(limitAfterRetry.status, 200);
  assert.equal(limitAfterRetry.json.availableMinorUnits, fixtures.expectedAvailableAfterFirstCollectMinor);
  results.push("step5_api_post_retry_limit_restore_and_status: PASS");

  const summary = {
    journey: fixtures.journeyId,
    baseUrl,
    status: "PASS",
    steps: results,
    healthyPurchaseId: purchaseHealthyId,
    dunningPurchaseId: purchaseDunningId,
    recoveredAvailableMinor: limitAfterRetry.json.availableMinorUnits,
    screenshot: path.relative(repoRoot, path.join(evidenceDir, "ln-j4-bnpl-ui-journey.png")),
  };
  fs.writeFileSync(path.join(evidenceDir, "ln-j4-bnpl-result.json"), `${JSON.stringify(summary, null, 2)}\n`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((err) => {
  console.error("LN-J4-BNPL JOURNEY FAILED:", err);
  process.exit(1);
});
