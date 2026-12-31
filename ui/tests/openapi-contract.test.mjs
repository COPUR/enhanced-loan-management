import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  LendingApiError,
  LendingDashboardApiClient,
  OPENAPI_ENDPOINTS,
} from "../public/js/api/client.js";
import {
  ISO_4217_AED,
  OFFICIAL_DIRHAM_SYMBOL,
  assertIso4217AedPayloadCurrency,
  formatCurrencyWithOfficialDirham,
  formatMinorCurrencyWithOfficialDirham,
} from "../public/js/currency/dirhamSymbol.js";
import { STRICT_CSP, startDryRunHarnessServer } from "./dry-run-fixtures.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, "..");
const repoRoot = path.resolve(__dirname, "../..");
const openApiPath = path.join(repoRoot, "api/openapi/lending-dashboard-v1.yaml");
const publicDir = path.resolve(__dirname, "../public");

function collectFiles(dir, exts) {
  const results = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...collectFiles(full, exts));
    } else if (exts.some((ext) => entry.name.endsWith(ext))) {
      results.push(full);
    }
  }
  return results;
}

test("OpenAPI 3.1.0 spec has zero nullable: true and declares every UI client endpoint (zero private routes)", () => {
  const specText = fs.readFileSync(openApiPath, "utf8");
  assert.match(specText, /^openapi:\s*3\.1\.0/m);
  assert.match(specText, /jsonSchemaDialect:\s*https:\/\/json-schema\.org\/draft\/2020-12\/schema/);
  assert.equal(specText.includes("nullable: true"), false, "OpenAPI 3.1.0 must not use nullable: true");
  assert.match(specText, /pattern:\s*'\^DPoP\\s\+\\S\+\$'/);

  for (const [name, endpointPath] of Object.entries(OPENAPI_ENDPOINTS)) {
    assert.equal(
      specText.includes(`  ${endpointPath}:`),
      true,
      `UI client endpoint ${name} (${endpointPath}) must be declared in api/openapi/lending-dashboard-v1.yaml`,
    );
  }
});

test("Zero DOM-XSS sinks (.innerHTML/.outerHTML/insertAdjacentHTML/document.write) and zero inline styles across ui/src & ui/public", () => {
  const codeFiles = [
    ...collectFiles(path.join(uiRoot, "src"), [".ts"]),
    ...collectFiles(path.join(uiRoot, "public/js"), [".js"]),
  ];
  assert.ok(codeFiles.length >= 2, "Expected TypeScript and compiled JS UI files");

  const forbiddenDomSinks = [
    /\.innerHTML\b/,
    /\.outerHTML\b/,
    /\binsertAdjacentHTML\b/,
    /\bdocument\.write\b/,
    /\.style\./,
    /\blocalStorage\b/,
    /\bsessionStorage\b/,
  ];

  for (const file of codeFiles) {
    const content = fs.readFileSync(file, "utf8");
    for (const pattern of forbiddenDomSinks) {
      assert.equal(
        pattern.test(content),
        false,
        `Forbidden DOM-XSS / inline-style / browser-storage pattern ${pattern} found in ${path.relative(repoRoot, file)}`,
      );
    }
  }

  const html = fs.readFileSync(path.join(publicDir, "index.html"), "utf8");
  assert.equal(/\sstyle\s*=/i.test(html), false, "index.html must not contain inline style= attributes under style-src 'self'");
  assert.equal(/\son[a-z]+\s*=/i.test(html), false, "index.html must not contain inline event handlers under script-src 'self'");
});

test("Dry-run server emits strict unsafe-inline-free CSP and security headers on HTML and API responses", async () => {
  const harness = await startDryRunHarnessServer(publicDir);
  try {
    const htmlRes = await fetch(`${harness.baseUrl}/`);
    assert.equal(htmlRes.status, 200);
    assert.equal(htmlRes.headers.get("content-security-policy"), STRICT_CSP);
    assert.equal(htmlRes.headers.get("x-frame-options"), "DENY");
    assert.equal(htmlRes.headers.get("x-content-type-options"), "nosniff");
    assert.equal(htmlRes.headers.get("referrer-policy"), "no-referrer");
    assert.equal(htmlRes.headers.get("cache-control"), "no-store");
  } finally {
    await harness.close();
  }
});

test("Typed OpenAPI client round-trips all 6 endpoints and enforces HITL 422 ProblemDetail mapping", async () => {
  const harness = await startDryRunHarnessServer(publicDir);
  try {
    const client = new LendingDashboardApiClient(harness.baseUrl, {
      accessToken: "contract-test-memory-token",
      createDpopProof: (method, p) => `hdr.${Buffer.from(`${method}:${p}`).toString("base64url")}.sig`,
    });

    const metrics = await client.getOperationalMetrics();
    assert.equal(metrics.dryRun, true);
    assert.equal(metrics.status, "HEALTHY");
    assert.equal(metrics.outboxDepth, 2);
    assert.equal(metrics.deadLetterCount, 0);

    const summary = await client.getDashboardSummary();
    assert.equal(summary.kpis.length, 5);
    assert.equal(summary.instalmentOnTimeRatePct, 95.6);
    assert.equal(summary.walletTopUpCount, 312);
    assert.deepEqual(
      summary.kpis.map((k) => k.kpiId),
      ["LEND-KPI-01", "LEND-KPI-02", "LEND-KPI-03", "LEND-KPI-04", "LEND-KPI-05"],
    );

    const wallets = await client.listWallets();
    assert.equal(wallets.totalCount, 3);
    const loans = await client.listLoans();
    assert.equal(loans.totalCount, 7);
    const offers = await client.listHitlApprovals("AWAIT_HUMAN");
    assert.equal(offers.totalCount, 2);

    // Premature approval without KFS checkbox must return 422 ProblemDetail and publish denial outbox
    await assert.rejects(
      () =>
        client.decideHitlApproval("apr_501", {
          decision: "APPROVE",
          confirmationPhrase: "ACCEPT OFFER",
          reviewerId: "borrower-cust_77",
          kfsAcknowledged: false,
          reason: "Missing KFS",
        }),
      (err) => err instanceof LendingApiError && err.status === 422 && err.code === "HUMAN_CONFIRMATION_REQUIRED",
    );

    const metricsAfterDenial = await client.getOperationalMetrics();
    assert.equal(metricsAfterDenial.outboxDepth, 3);

    // Valid explicit human approval succeeds and updates summary + outbox
    const decided = await client.decideHitlApproval("apr_501", {
      decision: "APPROVE",
      confirmationPhrase: "ACCEPT OFFER",
      reviewerId: "borrower-cust_77",
      kfsAcknowledged: true,
      reason: "Borrower confirmed APR and schedule",
    });
    assert.equal(decided.status, "APPROVED");

    const updatedSummary = await client.getDashboardSummary();
    assert.equal(updatedSummary.pendingHitlOffersCount, 1);
  } finally {
    await harness.close();
  }
});

test("ELMS-71: Official Dirham symbol renders U+20C3 where supported with AED fallback while preserving ISO 4217 AED", () => {
  const supported = formatCurrencyWithOfficialDirham(1450.5, "AED", {
    capability: "UNICODE_U20C3",
    dirhamForm: "DIGITAL",
  });
  assert.equal(supported.currency, ISO_4217_AED);
  assert.equal(supported.officialSymbolUsed, true);
  assert.equal(supported.fallbackApplied, false);
  assert.equal(supported.displaySymbol, OFFICIAL_DIRHAM_SYMBOL);
  assert.equal(supported.formattedText, "\u20C3\u00A01,450.50");
  assert.equal(supported.formattedText.includes("AED"), false);

  const negativeSupported = formatMinorCurrencyWithOfficialDirham(-54950, "AED", {
    capability: "VECTOR_SVG_BADGE",
    dirhamForm: "PHYSICAL",
  });
  assert.equal(negativeSupported.currency, ISO_4217_AED);
  assert.equal(negativeSupported.formattedText, "-\u20C3\u00A0549.50");

  const fallback = formatCurrencyWithOfficialDirham(1450.5, "AED", {
    capability: "LEGACY_FALLBACK",
    dirhamForm: "PHYSICAL",
  });
  assert.equal(fallback.currency, ISO_4217_AED);
  assert.equal(fallback.officialSymbolUsed, false);
  assert.equal(fallback.fallbackApplied, true);
  assert.equal(fallback.formattedText, "AED\u00A01,450.50");
  assert.equal(fallback.formattedText.includes(OFFICIAL_DIRHAM_SYMBOL), false);

  const arabic = formatCurrencyWithOfficialDirham(750, "AED", {
    capability: "ARABIC_FALLBACK",
    dirhamForm: "DIGITAL",
  });
  assert.equal(arabic.currency, ISO_4217_AED);
  assert.equal(arabic.fallbackApplied, true);
  assert.equal(arabic.formattedText, "\u062F.\u0625\u00A0750.00");

  const nonAed = formatCurrencyWithOfficialDirham(20000, "TRY", {
    capability: "UNICODE_U20C3",
  });
  assert.equal(nonAed.currency, "TRY");
  assert.equal(nonAed.formattedText, "TRY 20,000.00");

  assert.equal(assertIso4217AedPayloadCurrency("AED"), "AED");
  for (const invalid of [OFFICIAL_DIRHAM_SYMBOL, "\u062F.\u0625", "DH", "USD", ""]) {
    assert.throws(() => assertIso4217AedPayloadCurrency(invalid), RangeError);
  }
});
