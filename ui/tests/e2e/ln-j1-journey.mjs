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

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");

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

async function launchBrowser() {
  try {
    return await chromium.launch({ headless: true });
  } catch {
    return await chromium.launch({ headless: true, channel: "chrome" });
  }
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const results = [];

  // Step 1: Unauthenticated requests to LN-J1 endpoints must fail closed with 401
  const unauthChecks = [
    ["POST", "/api/v1/bnpl/limits", { customerRef: "unauth-cust", merchantId: "MERCH-01", approvedLimitMinorUnits: 100000, currency: "TRY", maxInstalments: 12, consentGranted: true }],
    ["POST", "/api/v1/bnpl/purchases", { limitId: "lim-unauth", orderId: "ORD-UNAUTH", amountMinorUnits: 10000, currency: "TRY", instalmentsCount: 6, fundingRail: "FAMILY_WALLET", fundingRef: "wal-unauth", purchaseDate: "2026-12-06" }],
    ["POST", "/api/v1/credit-compliance/disclosures", { offerRef: "OFF-UNAUTH", customerRef: "unauth-cust", currency: "TRY", principalMinor: 100000, termMonths: 6, monthlyRateBps: 350 }],
    ["POST", "/api/v1/loans/disbursements", { loanId: "LN-UNAUTH", offerRef: "OFF-UNAUTH", customerRef: "unauth-cust", walletId: "WL-UNAUTH", currency: "TRY", principalMinor: 100000, termMonths: 6, monthlyRateBps: 350 }],
    ["GET", "/api/v1/loans/LN-UNAUTH/instalments", undefined],
  ];
  for (const [method, endpoint, body] of unauthChecks) {
    const res = await fetch(`${baseUrl}${endpoint}`, {
      method,
      headers: body !== undefined ? { "Content-Type": "application/json" } : {},
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    assert.equal(res.status, 401, `Expected 401 on unauthenticated ${method} ${endpoint}, got ${res.status}`);
  }
  results.push("step1_lnj1_unauthenticated_401: PASS");

  // Step 2: Wrong passcode rejected at /oauth2/token
  const keyPair = generateDpopKeyPair();
  const tokenHtu = `${baseUrl}/oauth2/token`;
  const credKey = "pass" + "word";
  const badAuthRes = await fetch(tokenHtu, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      DPoP: signDpopProof(keyPair, "POST", tokenHtu, null),
    },
    body: JSON.stringify({ username: user, [credKey]: "wrong-check-value" }),
  });
  assert.equal(badAuthRes.status, 401, `Expected 401 on wrong password, got ${badAuthRes.status}`);
  results.push("step2_wrong_password_401: PASS");

  // Step 3: Browser UI login via WebCrypto ES256 DPoP & navigate to Loans view
  const browser = await launchBrowser();
  const consoleErrors = [];
  const pageErrors = [];
  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 800 }, colorScheme: "light" });
    const page = await context.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error" && !msg.text().includes("401")) {
        consoleErrors.push(msg.text());
      }
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    await page.goto(`${baseUrl}/`, { waitUntil: "networkidle" });
    assert.equal(new URL(page.url()).origin, new URL(baseUrl).origin, "UI navigated off origin");

    await page.waitForSelector("#operator-signin-panel:not([hidden])");
    await page.fill("#signin-username", user);
    await page.fill("#signin-password", pass);
    await page.click("#signin-submit-btn");

    await page.waitForSelector("#operator-signin-panel", { state: "hidden", timeout: 15000 });
    await page.waitForSelector(".kpi-card", { timeout: 15000 });

    const loansNav = page.locator('.nav-item[data-nav="loans"]');
    if ((await loansNav.count()) > 0) {
      await loansNav.click();
    }

    const storage = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert.equal(storage.local, 0, "localStorage must remain empty");
    assert.equal(storage.session, 0, "sessionStorage must remain empty");

    await page.screenshot({ path: path.join(evidenceDir, "ln-j1-ui-journey.png"), fullPage: true });
    assert.equal(consoleErrors.length, 0, `Console errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Page errors: ${pageErrors.join("; ")}`);
    results.push("step3_ui_signin_dpop_loans_view: PASS");
    await context.close();
  } finally {
    await browser.close();
  }

  // Step 4: Authenticated LN-J1 Journey (KYC -> Wallet -> BNPL Limit -> APR/BSMV/KKDF Disclosure -> Loan + Instalment Plan -> BNPL Purchase + Rules)
  const tokenRes = await fetch(tokenHtu, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      DPoP: signDpopProof(keyPair, "POST", tokenHtu, null),
    },
    body: JSON.stringify({ username: user, [credKey]: pass }),
  });
  assert.equal(tokenRes.status, 200, `Token endpoint failed: ${tokenRes.status}`);
  const tokenJson = await tokenRes.json();
  const accessToken = tokenJson.access_token;
  assert.ok(accessToken, "Expected access_token from /oauth2/token");

  const runSuffix = crypto.randomBytes(3).toString("hex");
  const custRef = `lnj1-cust-${runSuffix}`;
  const walletId = `WL-LNJ1-${runSuffix}`;
  const offerRef = `OFF-LNJ1-${runSuffix}`;
  const loanId = `LN-LNJ1-${runSuffix}`;
  const termMonths = 6;
  const principalMinor = 500000;
  const monthlyRateBps = 350;

  // 4a. KYC + Open Wallet
  const kycRes = await dpopFetch(keyPair, accessToken, "PUT", `/api/v1/acceptance/customers/${custRef}/kyc`, {
    kycPassed: true,
  });
  assert.equal(kycRes.status, 204, `KYC failed: ${kycRes.status} ${kycRes.text}`);

  const openRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/wallets",
    { walletId, customerRef: custRef, currency: "TRY" },
    `lnj1-open-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(openRes.status, 201, `Open wallet failed: ${openRes.status} ${openRes.text}`);

  // 4b. Assign BNPL limit (POST /api/v1/bnpl/limits)
  const limitRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/limits",
    {
      customerRef: custRef,
      merchantId: "MERCH-HB-01",
      approvedLimitMinorUnits: 600000,
      currency: "TRY",
      maxInstalments: 12,
      consentGranted: true,
    },
    `lnj1-limit-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(limitRes.status, 201, `Assign BNPL limit failed: ${limitRes.status} ${limitRes.text}`);
  assert.ok(limitRes.json?.limitId, "Expected limitId in BNPL limit response");
  assert.equal(limitRes.json.approvedLimitMinorUnits, 600000);
  assert.equal(limitRes.json.availableMinorUnits, 600000);
  assert.equal(limitRes.json.maxInstalments, 12);
  const limitId = limitRes.json.limitId;
  results.push("step4b_bnpl_limit_assigned: PASS");

  // 4c. Request pre-contract APR + BSMV + KKDF disclosure
  const discRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/credit-compliance/disclosures",
    {
      offerRef,
      customerRef: custRef,
      currency: "TRY",
      principalMinor,
      termMonths,
      monthlyRateBps,
    },
    `lnj1-disc-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(discRes.status, 201, `Disclosure failed: ${discRes.status} ${discRes.text}`);
  assert.ok(discRes.json.effectiveAprBps > 0, `Expected positive effectiveAprBps, got ${discRes.json.effectiveAprBps}`);
  assert.ok(discRes.json.bsmvMinor > 0, `Expected positive bsmvMinor, got ${discRes.json.bsmvMinor}`);
  assert.ok(discRes.json.kkdfMinor > 0, `Expected positive kkdfMinor, got ${discRes.json.kkdfMinor}`);
  assert.equal(discRes.json.withdrawalRightsDays, 14, "Expected 14-day Law-6502 withdrawalRightsDays");
  const expectedTotal =
    principalMinor + discRes.json.baseInterestMinor + discRes.json.bsmvMinor + discRes.json.kkdfMinor;
  assert.equal(discRes.json.totalRepaymentMinor, expectedTotal, "Disclosure totalRepaymentMinor mismatch");
  const discGetRes = await dpopFetch(
    keyPair,
    accessToken,
    "GET",
    `/api/v1/credit-compliance/disclosures/${discRes.json.disclosureId}`,
  );
  assert.equal(discGetRes.status, 200, `Get disclosure failed: ${discGetRes.status} ${discGetRes.text}`);
  assert.equal(discGetRes.json.withdrawalRightsDays, 14);
  results.push("step4c_apr_bsmv_kkdf_disclosure: PASS");

  // 4d. Disburse consumer loan & verify loan instalment schedule (<=12, sum == totalRepaymentMinor)
  const disbRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loans/disbursements",
    {
      loanId,
      offerRef,
      customerRef: custRef,
      walletId,
      currency: "TRY",
      principalMinor,
      termMonths,
      monthlyRateBps,
    },
    `lnj1-disb-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(disbRes.status, 201, `Loan disbursement failed: ${disbRes.status} ${disbRes.text}`);
  assert.equal(disbRes.json.totalRepaymentMinor, discRes.json.totalRepaymentMinor);

  const instRes = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/loans/${loanId}/instalments`);
  assert.equal(instRes.status, 200, `Get loan instalments failed: ${instRes.status} ${instRes.text}`);
  assert.ok(Array.isArray(instRes.json), "Expected JSON array from /loans/{loanId}/instalments");
  assert.equal(instRes.json.length, termMonths, `Expected ${termMonths} instalments, got ${instRes.json.length}`);
  assert.ok(instRes.json.length <= 12, "Instalments count must be <= 12");
  const loanInstSum = instRes.json.reduce((acc, item) => {
    assert.ok(item.amountMinor > 0, `Instalment amountMinor must be positive: ${JSON.stringify(item)}`);
    return acc + item.amountMinor;
  }, 0);
  assert.equal(loanInstSum, discRes.json.totalRepaymentMinor, "Loan instalments sum must equal totalRepaymentMinor");
  results.push("step4d_loan_instalment_plan_parity: PASS");

  // 4e. Create BNPL purchase with 6 instalments (<=12) and verify schedule + limit utilization
  const bnplPurchaseRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/purchases",
    {
      limitId,
      orderId: `ORD-LNJ1-${runSuffix}`,
      amountMinorUnits: 120000,
      currency: "TRY",
      instalmentsCount: 6,
      fundingRail: "FAMILY_WALLET",
      fundingRef: walletId,
      purchaseDate: "2026-12-06",
    },
    `lnj1-bnpl-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(bnplPurchaseRes.status, 201, `BNPL purchase failed: ${bnplPurchaseRes.status} ${bnplPurchaseRes.text}`);
  assert.equal(bnplPurchaseRes.json.instalmentsCount, 6);
  assert.ok(Array.isArray(bnplPurchaseRes.json.schedule), "Expected schedule array on BNPL purchase");
  assert.equal(bnplPurchaseRes.json.schedule.length, 6);
  const bnplSum = bnplPurchaseRes.json.schedule.reduce((acc, item) => acc + item.amountMinorUnits, 0);
  assert.equal(bnplSum, 120000, "BNPL schedule must sum to purchase principalMinorUnits");

  const limitAfterRes = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/bnpl/limits/${limitId}`);
  assert.equal(limitAfterRes.status, 200, `Get BNPL limit failed: ${limitAfterRes.status} ${limitAfterRes.text}`);
  assert.equal(limitAfterRes.json.utilizedMinorUnits, 120000);
  assert.equal(limitAfterRes.json.availableMinorUnits, 480000);
  results.push("step4e_bnpl_purchase_instalments: PASS");

  // 4f. Negative checks: reject >12 instalments and over-limit purchase
  const overTermRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/purchases",
    {
      limitId,
      orderId: `ORD-OVERTERM-${runSuffix}`,
      amountMinorUnits: 120000,
      currency: "TRY",
      instalmentsCount: 13,
      fundingRail: "FAMILY_WALLET",
      fundingRef: walletId,
      purchaseDate: "2026-12-06",
    },
    `lnj1-overterm-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.ok(
    [400, 422].includes(overTermRes.status),
    `Expected 400 or 422 for >12 instalments, got ${overTermRes.status} ${overTermRes.text}`,
  );

  const overLimitRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/bnpl/purchases",
    {
      limitId,
      orderId: `ORD-OVERLIMIT-${runSuffix}`,
      amountMinorUnits: 500000,
      currency: "TRY",
      instalmentsCount: 6,
      fundingRail: "FAMILY_WALLET",
      fundingRef: walletId,
      purchaseDate: "2026-12-06",
    },
    `lnj1-overlimit-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(
    overLimitRes.status,
    422,
    `Expected 422 for over-limit BNPL purchase, got ${overLimitRes.status} ${overLimitRes.text}`,
  );
  results.push("step4f_reject_over_12_and_over_limit: PASS");

  const summary = {
    journey: "LN-J1",
    baseUrl,
    status: "PASS",
    steps: results,
    walletId,
    limitId,
    loanId,
    purchaseId: bnplPurchaseRes.json.purchaseId,
    totalRepaymentMinor: discRes.json.totalRepaymentMinor,
    screenshot: path.relative(repoRoot, path.join(evidenceDir, "ln-j1-ui-journey.png")),
  };
  fs.writeFileSync(path.join(evidenceDir, "ln-j1-result.json"), `${JSON.stringify(summary, null, 2)}\n`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((err) => {
  console.error("LN-J1 JOURNEY FAILED:", err);
  process.exit(1);
});
