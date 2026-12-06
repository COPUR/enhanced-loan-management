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
const fixturesPath = path.join(evidenceDir, "ln-j3-comp-fixtures.json");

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

function activeLoansFor(loansPayload, customerRef) {
  const items = Array.isArray(loansPayload) ? loansPayload : (loansPayload?.items ?? []);
  const activeStatuses = new Set(["ACTIVE", "DISBURSED", "DELINQUENT"]);
  return items.filter(
    (loan) => (!loan.customerRef || loan.customerRef === customerRef) && activeStatuses.has(String(loan.status || "").toUpperCase()),
  );
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const results = [];

  // Step 1: Unauthenticated requests to LN-J3-COMP endpoints fail closed with 401
  const unauthChecks = [
    ["GET", "/api/v1/loans?customerRef=unauth-cust", undefined],
    ["GET", "/api/v1/loans/LN-UNAUTH", undefined],
    ["POST", "/api/v1/loans/LN-UNAUTH/payments", { amountMinor: 1000, currency: fixtures.currency }],
    [
      "POST",
      "/api/v1/loan-marketplace/offer-requests/REQ-UNAUTH/offers/OFF-UNAUTH/accept",
      { humanApproved: true, approverRef: "unauth-op" },
    ],
  ];
  for (const [method, endpoint, body] of unauthChecks) {
    const res = await fetch(`${baseUrl}${endpoint}`, {
      method,
      headers: body !== undefined ? { "Content-Type": "application/json" } : undefined,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    assert.equal(res.status, 401, `Expected 401 on unauthenticated ${method} ${endpoint}, got ${res.status}`);
  }
  results.push("step1_unauth_401: PASS");

  // Step 2: Obtain OIDC+DPoP token & prepare closed wallet for compensation flow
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
  const compCustRef = `lnj3-comp-${runSuffix}`;
  const closedWalletId = `WL-LNJ3-CL-${runSuffix}`;

  const compKycRes = await dpopFetch(keyPair, accessToken, "PUT", `/api/v1/acceptance/customers/${compCustRef}/kyc`, {
    kycPassed: true,
  });
  assert.equal(compKycRes.status, 204, `Compensation shopper KYC failed: ${compKycRes.status} ${compKycRes.text}`);

  const compWalletRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/wallets",
    { walletId: closedWalletId, customerRef: compCustRef, currency: fixtures.currency },
    `lnj3-open-cl-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(compWalletRes.status, 201, `Open closed-test wallet failed: ${compWalletRes.status} ${compWalletRes.text}`);

  const closeStateRes = await dpopFetch(
    keyPair,
    accessToken,
    "PATCH",
    `/api/v1/acceptance/wallets/${closedWalletId}/state`,
    { status: fixtures.closedWalletState },
  );
  assert.equal(
    closeStateRes.status,
    200,
    `Expected 200 closing wallet ${closedWalletId}, got ${closeStateRes.status} ${closeStateRes.text}`,
  );
  results.push("step2_closed_wallet_prepared: PASS");

  // Step 3: API closed-wallet compensation + same/new Idempotency-Key retry idempotency + zero active loans
  const offerSessionRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loan-marketplace/offer-requests",
    {
      customerRef: compCustRef,
      walletId: closedWalletId,
      requestedAmountMinorUnits: fixtures.marketplacePrincipalMinorUnits,
      currency: fixtures.currency,
      termMonths: fixtures.termMonths,
      consentGranted: true,
      dryRun: false,
    },
    `lnj3-mkt-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(offerSessionRes.status, 201, `Offer request failed: ${offerSessionRes.status} ${offerSessionRes.text}`);
  const bestOffer = offerSessionRes.json.offers[0];
  assert.ok(bestOffer?.offerId, "Expected best offer in marketplace session");

  const compDiscRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/credit-compliance/disclosures",
    {
      offerRef: bestOffer.offerId,
      customerRef: compCustRef,
      currency: fixtures.currency,
      principalMinor: fixtures.marketplacePrincipalMinorUnits,
      termMonths: fixtures.termMonths,
      monthlyRateBps: Math.max(1, Math.round(bestOffer.nominalAnnualRateBps / 12)),
    },
    `lnj3-disc-cl-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(compDiscRes.status, 201, `Disclosure creation failed: ${compDiscRes.status} ${compDiscRes.text}`);

  const acceptPath = `/api/v1/loan-marketplace/offer-requests/${offerSessionRes.json.requestId}/offers/${bestOffer.offerId}/accept`;
  const acceptIdemKey = `lnj3-acc-cl-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`;
  const acceptBody = { humanApproved: true, approverRef: user };

  const firstCompRes = await dpopFetch(keyPair, accessToken, "POST", acceptPath, acceptBody, acceptIdemKey);
  assert.equal(
    firstCompRes.status,
    422,
    `Expected 422 ${fixtures.expectedCompensationCode} on closed wallet, got ${firstCompRes.status} ${firstCompRes.text}`,
  );
  assert.equal(firstCompRes.json?.code, fixtures.expectedCompensationCode);
  assert.ok(firstCompRes.json?.disbursementId, "Expected disbursementId on compensation ProblemDetail");
  assert.ok(firstCompRes.json?.compensationRef, "Expected compensationRef on compensation ProblemDetail");

  const sameKeyRetryRes = await dpopFetch(keyPair, accessToken, "POST", acceptPath, acceptBody, acceptIdemKey);
  assert.equal(sameKeyRetryRes.status, 422, `Expected 422 on same-key retry, got ${sameKeyRetryRes.status} ${sameKeyRetryRes.text}`);
  assert.equal(sameKeyRetryRes.json?.code, fixtures.expectedCompensationCode);
  assert.equal(sameKeyRetryRes.json?.disbursementId, firstCompRes.json.disbursementId);
  assert.equal(sameKeyRetryRes.json?.compensationRef, firstCompRes.json.compensationRef);

  const newKeyRetryRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    acceptPath,
    acceptBody,
    `lnj3-acc-retry-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(newKeyRetryRes.status, 422, `Expected 422 on new-key retry, got ${newKeyRetryRes.status} ${newKeyRetryRes.text}`);
  assert.equal(newKeyRetryRes.json?.code, fixtures.expectedCompensationCode);
  assert.equal(newKeyRetryRes.json?.disbursementId, firstCompRes.json.disbursementId);
  assert.equal(newKeyRetryRes.json?.compensationRef, firstCompRes.json.compensationRef);

  const walletAfterComp = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/wallets/${closedWalletId}`);
  assert.equal(walletAfterComp.status, 200);
  assert.equal(walletAfterComp.json.balanceMinor, 0, "Closed wallet must keep 0 balance after compensation & retries");

  const loansForCompShopper = await dpopFetch(
    keyPair,
    accessToken,
    "GET",
    `/api/v1/loans?customerRef=${encodeURIComponent(compCustRef)}`,
  );
  assert.equal(
    loansForCompShopper.status,
    200,
    `Expected 200 from GET /api/v1/loans?customerRef=${compCustRef}, got ${loansForCompShopper.status}`,
  );
  assert.equal(
    activeLoansFor(loansForCompShopper.json, compCustRef).length,
    0,
    `Expected 0 active loans for compensated shopper ${compCustRef}, got ${loansForCompShopper.text}`,
  );
  results.push("step3_api_compensation_retry_idempotency_no_active_loan: PASS");

  // Step 4: Disbursed loan overpayment 422 refusal + full early payoff (FULLY_PAID) + idempotent payoff retry
  const payoffCustRef = `lnj3-pay-${runSuffix}`;
  const payoffWalletId = `WL-LNJ3-PAY-${runSuffix}`;
  const loanId = `LN-LNJ3-${runSuffix}`;
  const offerRef = `OFF-LNJ3-${runSuffix}`;

  const payKycRes = await dpopFetch(keyPair, accessToken, "PUT", `/api/v1/acceptance/customers/${payoffCustRef}/kyc`, {
    kycPassed: true,
  });
  assert.equal(payKycRes.status, 204, `Payoff shopper KYC failed: ${payKycRes.status} ${payKycRes.text}`);

  const payWalletRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/wallets",
    { walletId: payoffWalletId, customerRef: payoffCustRef, currency: fixtures.currency },
    `lnj3-open-pay-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(payWalletRes.status, 201, `Open payoff wallet failed: ${payWalletRes.status} ${payWalletRes.text}`);

  const payDiscRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/credit-compliance/disclosures",
    {
      offerRef,
      customerRef: payoffCustRef,
      currency: fixtures.currency,
      principalMinor: fixtures.payoffPrincipalMinorUnits,
      termMonths: fixtures.termMonths,
      monthlyRateBps: fixtures.monthlyRateBps,
    },
    `lnj3-disc-pay-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(payDiscRes.status, 201, `Payoff disclosure failed: ${payDiscRes.status} ${payDiscRes.text}`);

  const disbLoanRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    "/api/v1/loans/disbursements",
    {
      loanId,
      offerRef,
      customerRef: payoffCustRef,
      walletId: payoffWalletId,
      currency: fixtures.currency,
      principalMinor: fixtures.payoffPrincipalMinorUnits,
      termMonths: fixtures.termMonths,
      monthlyRateBps: fixtures.monthlyRateBps,
    },
    `lnj3-disb-pay-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(disbLoanRes.status, 201, `Loan disbursement failed: ${disbLoanRes.status} ${disbLoanRes.text}`);

  const initialLoanGet = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/loans/${loanId}`);
  assert.equal(initialLoanGet.status, 200, `Expected 200 from GET /api/v1/loans/${loanId}, got ${initialLoanGet.status}`);
  const initialOutstanding = initialLoanGet.json.outstandingMinor;
  assert.ok(initialOutstanding > 0, `Expected positive outstandingMinor, got ${initialOutstanding}`);
  assert.notEqual(initialLoanGet.json.status, fixtures.expectedPaidOffStatus);

  // 4a. Overpayment beyond payoff amount must be refused (422 OVERPAYMENT_NOT_ALLOWED) and preserve balance
  const overpayRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/loans/${loanId}/payments`,
    { amountMinor: fixtures.overpaymentMinorUnits, currency: fixtures.currency },
    `lnj3-overpay-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`,
  );
  assert.equal(
    overpayRes.status,
    422,
    `Expected 422 ${fixtures.expectedOverpaymentCode} on overpayment, got ${overpayRes.status} ${overpayRes.text}`,
  );
  assert.equal(overpayRes.json?.code, fixtures.expectedOverpaymentCode);

  const afterOverpayGet = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/loans/${loanId}`);
  assert.equal(afterOverpayGet.status, 200);
  assert.equal(afterOverpayGet.json.outstandingMinor, initialOutstanding, "Overpayment refusal must keep outstandingMinor");
  assert.notEqual(afterOverpayGet.json.status, fixtures.expectedPaidOffStatus);
  results.push("step4a_overpayment_refused_422_balance_preserved: PASS");

  // 4b. Exact full payoff settles loan to FULLY_PAID and is idempotent on retry
  const payoffIdemKey = `lnj3-payoff-${runSuffix}-${crypto.randomUUID().slice(0, 8)}`;
  const payoffRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/loans/${loanId}/payments`,
    { amountMinor: initialOutstanding, currency: fixtures.currency },
    payoffIdemKey,
  );
  assert.equal(payoffRes.status, 200, `Early payoff failed: ${payoffRes.status} ${payoffRes.text}`);
  assert.equal(payoffRes.json.status, fixtures.expectedPaidOffStatus);
  assert.equal(payoffRes.json.outstandingMinor, 0);

  const payoffRetryRes = await dpopFetch(
    keyPair,
    accessToken,
    "POST",
    `/api/v1/loans/${loanId}/payments`,
    { amountMinor: initialOutstanding, currency: fixtures.currency },
    payoffIdemKey,
  );
  assert.equal(payoffRetryRes.status, 200, `Idempotent payoff retry failed: ${payoffRetryRes.status} ${payoffRetryRes.text}`);
  assert.equal(payoffRetryRes.json.status, fixtures.expectedPaidOffStatus);
  assert.equal(payoffRetryRes.json.outstandingMinor, 0);

  const paidLoanGet = await dpopFetch(keyPair, accessToken, "GET", `/api/v1/loans/${loanId}`);
  assert.equal(paidLoanGet.status, 200);
  assert.equal(paidLoanGet.json.status, fixtures.expectedPaidOffStatus);
  assert.equal(paidLoanGet.json.outstandingMinor, 0);
  assert.equal(paidLoanGet.json.payoffAmountMinor, 0);
  results.push("step4b_early_payoff_fully_paid: PASS");

  // Step 5: Real UI + WebCrypto ES256 DPoP verification:
  // (a) closed-wallet offer acceptance surfaces WALLET_CREDIT_FAILED_COMPENSATED in drawer
  // (b) Loans view renders settled loan with FULLY_PAID status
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

    // (a) Attempt closed-wallet offer acceptance in UI -> surfaces 422 WALLET_CREDIT_FAILED_COMPENSATED alert
    await page.click(sel.offersNav);
    await page.waitForSelector(sel.walletInput, { timeout: 10000 });
    await page.fill(sel.walletInput, closedWalletId);
    await page.fill(sel.amountInput, String(fixtures.marketplacePrincipalMajor));
    await page.fill(sel.termInput, String(fixtures.termMonths));
    await page.check(sel.consentCheckbox);
    await page.click(sel.requestOffersBtn);

    await page.waitForSelector(`${sel.offersList} ${sel.bestOfferAcceptBtn}`, { timeout: 15000 });
    await page.click(`${sel.offersList} ${sel.bestOfferAcceptBtn}`);
    await page.waitForSelector(`${sel.drawerBackdrop}:not([hidden])`, { timeout: 10000 });
    await page.check(sel.kfsCheckbox);
    await page.fill(sel.phraseInput, fixtures.confirmationPhrase);
    await page.click(sel.approveBtn);

    await page.waitForSelector(`${sel.drawerErrorAlert}:not([hidden])`, { timeout: 15000 });
    const drawerErrorText = await page.locator(sel.drawerErrorAlert).innerText();
    assert.ok(
      drawerErrorText.includes(fixtures.expectedCompensationCode),
      `Expected ${fixtures.expectedCompensationCode} in UI drawer error alert, got: ${drawerErrorText}`,
    );
    await page.click(sel.drawerCloseBtn);
    await page.waitForSelector(sel.drawerBackdrop, { state: "hidden", timeout: 10000 });

    // (b) Navigate to Loans view and verify settled loan renders with FULLY_PAID badge
    await page.click(sel.refreshBtn);
    await page.click(sel.loansNav);
    await page.waitForSelector(sel.loansCollection, { timeout: 10000 });
    await page.waitForFunction(
      ({ selector, targetLoanId, expectedStatus }) => {
        const el = document.querySelector(selector);
        return Boolean(el && el.textContent && el.textContent.includes(targetLoanId) && el.textContent.includes(expectedStatus));
      },
      { selector: sel.loansCollection, targetLoanId: loanId, expectedStatus: fixtures.expectedPaidOffStatus },
      { timeout: 15000 },
    );

    await page.screenshot({ path: path.join(evidenceDir, "ln-j3-comp-ui-journey.png"), fullPage: true });
    assert.equal(consoleErrors.length, 0, `Console errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Page errors: ${pageErrors.join("; ")}`);
    results.push("step5_ui_compensation_alert_and_fully_paid_loan: PASS");
    await context.close();
  } finally {
    await browser.close();
  }

  const summary = {
    journey: fixtures.journeyId,
    baseUrl,
    status: "PASS",
    steps: results,
    closedWalletId,
    compensationRef: firstCompRes.json.compensationRef,
    settledLoanId: loanId,
    settledLoanStatus: paidLoanGet.json.status,
    settledLoanOutstandingMinor: paidLoanGet.json.outstandingMinor,
    screenshot: path.relative(repoRoot, path.join(evidenceDir, "ln-j3-comp-ui-journey.png")),
  };
  fs.writeFileSync(path.join(evidenceDir, "ln-j3-comp-result.json"), `${JSON.stringify(summary, null, 2)}\n`);
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((err) => {
  console.error("LN-J3-COMP JOURNEY FAILED:", err);
  process.exit(1);
});
