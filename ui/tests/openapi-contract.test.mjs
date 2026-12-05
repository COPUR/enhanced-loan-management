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
import { startDryRunHarnessServer } from "./dry-run-fixtures.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, "../..");
const openApiPath = path.join(repoRoot, "api/openapi/lending-dashboard-v1.yaml");
const publicDir = path.resolve(__dirname, "../public");

test("OpenAPI 3.1.0 spec has zero nullable: true and declares every UI client endpoint (zero private routes)", () => {
  const specText = fs.readFileSync(openApiPath, "utf8");
  assert.match(specText, /^openapi:\s*3\.1\.0/m);
  assert.match(specText, /jsonSchemaDialect:\s*https:\/\/json-schema\.org\/draft\/2020-12\/schema/);
  assert.equal(specText.includes("nullable: true"), false, "OpenAPI 3.1.0 must not use nullable: true");

  for (const [name, endpointPath] of Object.entries(OPENAPI_ENDPOINTS)) {
    assert.equal(
      specText.includes(`  ${endpointPath}:`),
      true,
      `UI client endpoint ${name} (${endpointPath}) must be declared in api/openapi/lending-dashboard-v1.yaml`,
    );
  }
});

test("UI client source keeps tokens strictly in memory (zero localStorage/sessionStorage token persistence)", () => {
  const clientSrc = fs.readFileSync(path.resolve(__dirname, "../src/api/client.ts"), "utf8");
  const appSrc = fs.readFileSync(path.resolve(__dirname, "../src/app.ts"), "utf8");
  assert.equal(clientSrc.includes("localStorage"), false);
  assert.equal(clientSrc.includes("sessionStorage"), false);
  assert.equal(appSrc.includes("localStorage"), false);
  assert.equal(appSrc.includes("sessionStorage"), false);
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
    assert.ok(metrics.availabilityPct >= 99.9);
    assert.ok(metrics.jobOutcomes.completedCount > 0);

    const summary = await client.getDashboardSummary();
    assert.equal(summary.kpis.length, 5);
    assert.deepEqual(
      summary.kpis.map((k) => k.kpiId),
      ["LEND-KPI-01", "LEND-KPI-02", "LEND-KPI-03", "LEND-KPI-04", "LEND-KPI-05"],
    );
    for (const kpi of summary.kpis) {
      assert.equal(kpi.owner, "business-architect");
      assert.ok(kpi.definition.length > 10);
      assert.ok(kpi.dataSource.includes("/api/v1/"));
    }

    const wallets = await client.listWallets();
    assert.equal(wallets.totalCount, 3);
    const loans = await client.listLoans();
    assert.equal(loans.totalCount, 6);
    const offers = await client.listHitlApprovals("AWAIT_HUMAN");
    assert.equal(offers.totalCount, 2);

    // Premature approval without KFS checkbox must return 422 ProblemDetail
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

    // Valid explicit human approval succeeds and updates summary count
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
