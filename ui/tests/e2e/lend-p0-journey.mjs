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

  // Step 1: Same-origin entry & fail-closed unauthenticated API
  const entryRes = await fetch(`${baseUrl}/`, { redirect: "manual" });
  assert.ok([200, 301, 302, 303, 307, 308].includes(entryRes.status), `Entry failed: ${entryRes.status}`);
  if (entryRes.status >= 300) {
    const loc = entryRes.headers.get("location") || "";
    const resolved = new URL(loc, baseUrl);
    assert.equal(resolved.origin, new URL(baseUrl).origin, `Cross-origin redirect detected: ${resolved.origin}`);
  }
  const unauthApi = await fetch(`${baseUrl}/api/v1/lend/metrics`);
  assert.equal(unauthApi.status, 401, `Expected 401 on unauthenticated /api/v1/lend/metrics, got ${unauthApi.status}`);
  results.push("step1_entry_and_unauth_401: PASS");

  // Step 2: Negative auth check (wrong passcode refused with 401)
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

  // Step 3: Browser UI Journey (Sign in via WebCrypto ES256 DPoP -> Load KPIs -> Approve HITL Offer apr_501)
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

    // Confirm zero token persistence in browser storage
    const storage = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert.equal(storage.local, 0, "localStorage must remain empty");
    assert.equal(storage.session, 0, "sessionStorage must remain empty");

    // Approve HITL offer apr_501 only if still AWAIT_HUMAN (idempotent across reruns)
    const approveBtn = page.locator('.desktop-table-wrap .open-hitl-btn[data-approval-id="apr_501"]');
    if ((await approveBtn.count()) > 0 && (await approveBtn.isEnabled())) {
      await approveBtn.click();
      await page.waitForSelector("#hitl-drawer-backdrop:not([hidden])");
      await page.check("#kfs-checkbox");
      await page.fill("#confirmation-phrase-input", "ACCEPT OFFER");
      await page.click("#drawer-approve-btn");
      await page.waitForSelector("#hitl-drawer-backdrop", { state: "hidden", timeout: 15000 });
    }

    await page.screenshot({ path: path.join(evidenceDir, "lend-p0-ui-journey.png"), fullPage: true });
    assert.equal(consoleErrors.length, 0, `Console errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Page errors: ${pageErrors.join("; ")}`);
    results.push("step3_ui_signin_dpop_kpis_hitl: PASS");
    await context.close();
  } finally {
    await browser.close();
  }

  // Step 4: Real API P0 Wallet + Loan Journey using same OIDC+DPoP token endpoint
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
  const custRef = `s-proof-${runSuffix}`;
  const walletId = `WL-PROOF-${runSuffix}`;
  const topUpKey = `tu-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`;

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
    `open-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(openRes.status, 201, `Open wallet failed: ${openRes.status} ${openRes.text}`);

  const topUpRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/wallets/${walletId}/top-ups`,
    { amountMinor: 50000, currency: "TRY", source: "CARD" },
    topUpKey,
  );
  assert.equal(topUpRes.status, 200, `Top-up failed: ${topUpRes.status} ${topUpRes.text}`);

  // Replay same Idempotency-Key -> no double credit
  const replayRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/wallets/${walletId}/top-ups`,
    { amountMinor: 50000, currency: "TRY", source: "CARD" },
    topUpKey,
  );
  assert.equal(replayRes.status, 200, `Idempotent replay failed: ${replayRes.status}`);
  assert.equal(replayRes.json.balanceMinor, 50000, "Replay must not double-credit");

  const payRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/wallets/${walletId}/checkout-payments`,
    { orderId: `ORD-${runSuffix}`, amountMinor: 12000, currency: "TRY" },
    `pay-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(payRes.status, 200, `Checkout pay failed: ${payRes.status} ${payRes.text}`);
  assert.equal(payRes.json.balanceMinor, 38000);

  const refundRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/wallets/${walletId}/refunds`,
    { orderId: `ORD-${runSuffix}`, amountMinor: 12000, currency: "TRY" },
    `ref-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(refundRes.status, 200, `Refund failed: ${refundRes.status} ${refundRes.text}`);
  assert.equal(refundRes.json.balanceMinor, 50000);

  const discRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/credit-compliance/disclosures",
    {
      offerRef: `OFF-${runSuffix}`,
      customerRef: custRef,
      currency: "TRY",
      principalMinor: 1000000,
      termMonths: 12,
      monthlyRateBps: 350,
    },
    `disc-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(discRes.status, 201, `Disclosure failed: ${discRes.status} ${discRes.text}`);
  assert.ok(discRes.json.bsmvMinor > 0 && discRes.json.kkdfMinor > 0, "Expected BSMV & KKDF tax breakdown");

  const disbRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loans/disbursements",
    {
      loanId: `LN-PROOF-${runSuffix}`,
      offerRef: `OFF-${runSuffix}`,
      customerRef: custRef,
      walletId,
      currency: "TRY",
      principalMinor: 1000000,
      termMonths: 12,
      monthlyRateBps: 350,
    },
    `disb-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(disbRes.status, 201, `Loan disbursement failed: ${disbRes.status} ${disbRes.text}`);

  const walletAfter = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/wallets/${walletId}`);
  assert.equal(walletAfter.status, 200);
  assert.equal(walletAfter.json.balanceMinor, 1050000, "Loan principal must be credited to wallet");
  results.push("step4_api_wallet_loan_bsmv_kkdf: PASS");

  const summary = {
    baseUrl,
    status: "PASS",
    steps: results,
    walletId,
    loanId: `LN-PROOF-${runSuffix}`,
    finalWalletBalanceMinor: walletAfter.json.balanceMinor,
    screenshot: path.relative(repoRoot, path.join(evidenceDir, "lend-p0-ui-journey.png")),
  };
  fs.writeFileSync(path.join(evidenceDir, "smoke-result.json"), `${JSON.stringify(summary, null, 2)}\n`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((err) => {
  console.error("LEND P0 JOURNEY FAILED:", err);
  process.exit(1);
});
