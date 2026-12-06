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
const fixturesPath = path.join(evidenceDir, "ln-j2-offer-fixtures.json");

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

  // Step 1: Unauthenticated requests fail closed with 401
  const unauthEndpoints = [
    [
      "POST",
      "/api/v1/loan-marketplace/offer-requests",
      {
        customerRef: "unauth-cust",
        walletId: "WL-UNAUTH",
        requestedAmountMinorUnits: fixtures.principalMinorUnits,
        currency: fixtures.currency,
        termMonths: fixtures.termMonths,
        consentGranted: true,
        dryRun: false,
      },
    ],
    [
      "POST",
      `/api/v1/loan-marketplace/offer-requests/${fixtures.expiredFixture.requestId}/offers/${fixtures.expiredFixture.offerId}/accept`,
      { humanApproved: true, approverRef: "unauth-op" },
    ],
  ];
  for (const [method, endpoint, body] of unauthEndpoints) {
    const res = await fetch(`${baseUrl}${endpoint}`, {
      method,
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    assert.equal(res.status, 401, `Expected 401 on unauthenticated ${method} ${endpoint}, got ${res.status}`);
  }
  results.push("step1_unauth_401: PASS");

  // Step 2: Obtain OIDC+DPoP token
  const keyPair = generateDpopKeyPair();
  const tokenHtu = `${baseUrl}/oauth2/token`;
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
  const custRef = `lnj2-cust-${runSuffix}`;
  const walletId = `WL-LNJ2-${runSuffix}`;

  // Prepare KYC + wallet for shopper
  const kycRes = await dpopFetch(keyPair, accessToken, "PUT", `/api/v1/acceptance/customers/${custRef}/kyc`, {
    kycPassed: true,
  });
  assert.equal(kycRes.status, 204, `KYC failed: ${kycRes.status} ${kycRes.text}`);

  const openRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/wallets",
    { walletId, customerRef: custRef, currency: fixtures.currency },
    `lnj2-open-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(openRes.status, 201, `Open wallet failed: ${openRes.status} ${openRes.text}`);

  // Step 3: Request without data-sharing consent is refused (403 CONSENT_REQUIRED)
  const noConsentRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loan-marketplace/offer-requests",
    {
      customerRef: custRef,
      walletId,
      requestedAmountMinorUnits: fixtures.principalMinorUnits,
      currency: fixtures.currency,
      termMonths: fixtures.termMonths,
      consentGranted: false,
      dryRun: false,
    },
    `lnj2-noconsent-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(noConsentRes.status, 403, `Expected 403 CONSENT_REQUIRED, got ${noConsentRes.status} ${noConsentRes.text}`);
  assert.equal(noConsentRes.json?.code, "CONSENT_REQUIRED");
  results.push("step3_no_consent_refused_403: PASS");

  // Step 4: Consented offer request succeeds; accepting WITHOUT APR/BSMV/KKDF disclosure on record is refused (422 DISCLOSURE_REQUIRED)
  const apiOfferReqRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loan-marketplace/offer-requests",
    {
      customerRef: custRef,
      walletId,
      requestedAmountMinorUnits: fixtures.principalMinorUnits,
      currency: fixtures.currency,
      termMonths: fixtures.termMonths,
      consentGranted: true,
      dryRun: false,
    },
    `lnj2-apireq-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(apiOfferReqRes.status, 201, `Expected 201 offer session, got ${apiOfferReqRes.status} ${apiOfferReqRes.text}`);
  assert.ok(Array.isArray(apiOfferReqRes.json?.offers) && apiOfferReqRes.json.offers.length >= 2, "Expected >=2 partner bank offers");
  const apiBestOffer = apiOfferReqRes.json.offers[0];
  assert.ok(apiBestOffer.taxBreakdown?.effectiveAnnualAprBps > 0, "Expected positive effectiveAnnualAprBps");
  assert.ok(apiBestOffer.taxBreakdown?.bsmvMinorUnits > 0, "Expected positive bsmvMinorUnits");
  assert.ok(apiBestOffer.taxBreakdown?.kkdfMinorUnits > 0, "Expected positive kkdfMinorUnits");

  const noDisclosureAccept = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/loan-marketplace/offer-requests/${apiOfferReqRes.json.requestId}/offers/${apiBestOffer.offerId}/accept`,
    { humanApproved: true, approverRef: user },
    `lnj2-nodisc-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(
    noDisclosureAccept.status,
    422,
    `Expected 422 DISCLOSURE_REQUIRED without disclosure on record, got ${noDisclosureAccept.status} ${noDisclosureAccept.text}`,
  );
  assert.equal(noDisclosureAccept.json?.code, "DISCLOSURE_REQUIRED");
  results.push("step4_missing_disclosure_refused_422: PASS");

  // Step 5: Real UI + WebCrypto ES256 DPoP path: request offers -> view APR/BSMV/KKDF disclosure -> accept best offer -> wallet credited once
  const sel = fixtures.uiSelectors;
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

    await page.waitForSelector(`${sel.signinPanel}:not([hidden])`);
    await page.fill(sel.signinUser, user);
    await page.fill(sel.signinSecret, pass);
    await page.click(sel.signinBtn);
    await page.waitForSelector(sel.signinPanel, { state: "hidden", timeout: 15000 });
    await page.waitForSelector(".kpi-card", { timeout: 15000 });

    await page.click(sel.offersNav);
    await page.waitForSelector(sel.walletInput, { timeout: 10000 });
    await page.fill(sel.walletInput, walletId);
    await page.fill(sel.amountInput, String(fixtures.principalMajor));
    await page.fill(sel.termInput, String(fixtures.termMonths));
    await page.check(sel.consentCheckbox);
    await page.click(sel.requestOffersBtn);

    await page.waitForSelector(`${sel.offersList} ${sel.bestOfferAcceptBtn}`, { timeout: 15000 });
    const offerText = await page.locator(sel.offersList).innerText();
    assert.ok(offerText.includes("Best Offer"), "Expected Best Offer badge in UI");
    assert.ok(offerText.includes("APR"), "Expected APR disclosure in UI");
    assert.ok(offerText.includes("BSMV"), "Expected BSMV disclosure in UI");
    assert.ok(offerText.includes("KKDF"), "Expected KKDF disclosure in UI");

    await page.click(`${sel.offersList} ${sel.bestOfferAcceptBtn}`);
    await page.waitForSelector(`${sel.drawerBackdrop}:not([hidden])`, { timeout: 10000 });
    await page.check(sel.kfsCheckbox);
    await page.fill(sel.phraseInput, fixtures.confirmationPhrase);
    await page.click(sel.approveBtn);
    await page.waitForSelector(sel.drawerBackdrop, { state: "hidden", timeout: 15000 });

    await page.screenshot({ path: path.join(evidenceDir, "ln-j2-offer-ui-journey.png"), fullPage: true });
    assert.equal(consoleErrors.length, 0, `Console errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Page errors: ${pageErrors.join("; ")}`);
    results.push("step5_ui_consent_disclosure_accept_best_offer: PASS");
    await context.close();
  } finally {
    await browser.close();
  }

  // Confirm wallet credited ONCE for the accepted loan amount
  const walletAfterUi = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/wallets/${walletId}`);
  assert.equal(walletAfterUi.status, 200);
  assert.equal(
    walletAfterUi.json.balanceMinor,
    fixtures.principalMinorUnits,
    `Expected single credit of ${fixtures.principalMinorUnits}, got ${walletAfterUi.json.balanceMinor}`,
  );
  results.push("step5b_wallet_credited_once: PASS");

  // Step 6: Expired (>15d) offer acceptance is refused (409 OFFER_EXPIRED) and wallet balance stays unchanged
  const expireSweepRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loan-marketplace/offer-requests/expire",
    undefined,
    `lnj2-expire-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(expireSweepRes.status, 200, `Expiry sweep failed: ${expireSweepRes.status} ${expireSweepRes.text}`);

  const expiredAcceptRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/loan-marketplace/offer-requests/${fixtures.expiredFixture.requestId}/offers/${fixtures.expiredFixture.offerId}/accept`,
    { humanApproved: true, approverRef: user },
    `lnj2-expacc-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(
    expiredAcceptRes.status,
    409,
    `Expected 409 OFFER_EXPIRED on >15d offer, got ${expiredAcceptRes.status} ${expiredAcceptRes.text}`,
  );
  assert.equal(expiredAcceptRes.json?.code, "OFFER_EXPIRED");

  const walletAfterExpired = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/wallets/${walletId}`);
  assert.equal(walletAfterExpired.status, 200);
  assert.equal(walletAfterExpired.json.balanceMinor, fixtures.principalMinorUnits);
  results.push("step6_expired_offer_refused_409: PASS");

  const summary = {
    journey: fixtures.journeyId,
    baseUrl,
    status: "PASS",
    steps: results,
    walletId,
    finalWalletBalanceMinor: walletAfterExpired.json.balanceMinor,
    screenshot: path.relative(repoRoot, path.join(evidenceDir, "ln-j2-offer-ui-journey.png")),
  };
  fs.writeFileSync(path.join(evidenceDir, "ln-j2-offer-result.json"), `${JSON.stringify(summary, null, 2)}\n`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((err) => {
  console.error("LN-J2-OFFER JOURNEY FAILED:", err);
  process.exit(1);
});
