# ELMS-169 Cap-Reached Rework Verification Record — PR #27

## Scope & Traceability
- **Card**: `ELMS-169` (`TaskId: oy0ibn8tbeii4sznfaoswyst`, `Band: S3`, `DebtEscalation: true`)
- **Target PR**: `COPUR/enhanced-loan-management#27` (branch `feat/elms-123-lend-adm-cumulative-no-skips`, previous head `3f23c62354d00a94cab5a2f4fdca5bc30b6a87c4`; updated same PR, zero new PRs opened)
- **Original Cards**: `ELMS-123` / `ELMS-134` / `ELMS-167` (`UseCaseId: UC-LN-01 | FeatureSetId: LEND-FS-01 | FeatureId: LEND-F08`)
- **Base Sync**: `origin/main` (`91ae106fd9d00c1d713b63161a4a3cc72a81331b`), `behind_by = 0`, zero merge conflicts, zero force-push.

## Root Causes & Gate B Findings Cleared
1. **CI Queued / Runner Visibility Isolation (`ci_failed`)**:
   - Both `.github/workflows/publication-guardrails.yml` (3 jobs) and `.github/workflows/required-gates.yml` (5 jobs) still hard-coded `runs-on: [self-hosted, linux, copur-free]`, leaving all 6 initial PR #27 CI runs stuck in `queued` on the public repository.
   - Switched all 8 jobs to `${{ github.event.repository.private && fromJSON('["self-hosted","linux","copur-free"]') || 'ubuntu-latest' }}` (free standard GitHub-hosted `ubuntu-latest` when public; free `["self-hosted","linux","copur-free"]` automatically restored when private) and updated `scripts/ci/test/workflow-runners.test.mjs` to enforce the visibility expression.
   - Restored `.github/workflows/required-gates.yml` `Publish coverage summary` step to the now-public `COPUR/fintechbankx-platform-delivery-iac-cicd-templates/.github/actions/coverage-summary@7835fb2ebd4f2aeeb504bab5620335520cb4c210` action and removed temporary vendored `scripts/ci/coverage_summary.mjs`.
2. **Real Acceptance Failure Fixed (`Only one loan offer can be accepted per request` — HTTP 400 -> 409 Conflict)**:
   - Running `:lend-acceptance-tests:check -Dcucumber.filter.tags='@lend'` exposed a real domain bug in `LoanMarketplaceService.java:399`: attempting to accept a second offer in an already-accepted offer session threw `IllegalStateException` (HTTP `400 INVALID_REQUEST`) instead of HTTP `409 Conflict`.
   - Added `OfferConflictException` mapped to HTTP `409` (`OFFER_ALREADY_ACCEPTED_CONFLICT`) in `LoanMarketplaceProblemAdvice.java`, added MockMvc regression coverage in `LoanMarketplaceControllerAndAdaptersTest.java`, and verified the ADM-B Cucumber scenario passes end-to-end.
3. **Eliminated Remaining ADM Step Tautologies (Independent Audit)**:
   - **Broker outage**: Added `ResilientAcceptanceMarketplaceOutbox` in `LendAcceptanceConfig.java` wired directly into `LoanMarketplaceService`. Outage throws `IllegalStateException` on direct publish, buffers the real `MarketplaceOutboxMessage` in `pendingOutbox` (verified NOT delivered to Kafka while down), and flushes to real Kafka upon recovery where `KafkaEventProbe.awaitTopic` verifies CloudEvents headers.
   - **AsyncAPI 3.0.0 conformance**: `AdmCumulativeSteps` now triggers real domain API actions when the scenario cursor has no contract events yet, asserts non-empty real Kafka records for all 3 contracts (`wallet-ledger-v1.yaml`, `loan-marketplace-v1.yaml`, `merchant-bnpl-v1.yaml`), and validates every emitted payload against parsed AsyncAPI channels, message `$ref`s, required fields, property types, enums, and `additionalProperties: false`.
   - **OpenAPI backward compatibility**: Loads release baseline from classpath snapshot (`contracts/...`) distinct from working-tree candidate contract, checks removed paths/operations/properties/changed types, and cross-verifies against live Spring MVC `RequestMappingHandlerMapping`.
   - **Cumulative suite check**: Verifies zero `@adm-*` exclusions across `junit-platform.properties` and `required-gates.yml`, verifies `scripts/ci/check-cucumber-no-skips.py`, and verifies `target/cucumber.json` (`47` scenarios, `17` `@adm-*`, `0` skipped/pending/undefined/failed).

## Locked Tests (Byte-for-Byte Unchanged, `chmod 444`)
- `lend-acceptance-tests/src/test/java/locked/LendAdmCumulativeLockedTest.java`: SHA-256 `b0819c5d13e815c1e2699110b3ee039084f31fa80e9fd0ab5c222df3ce6e3aae` (`5/5 PASS`)
- `lend-acceptance-tests/src/test/java/regression/elms123/LendAdmCumulativeBehaviourLockedTest.java`: SHA-256 `49932d7cf1469230b86c3aa2bc7e5ba993c86e2065b5d763fe4a3ddb32fe5c62` (`2/2 PASS`)

## Measured Coverage & Gate Verification
- `:loan-marketplace:check`: **PASS** — JaCoCo LINE `1009/1103` (`91.48% >= 85%`)
- `:lend-acceptance-tests:check -Dcucumber.filter.tags='@lend'`: **PASS** — `47/47` Cucumber scenarios (`17` `@adm-*`, `0` skips/failures), JaCoCo LINE `591/670` (`88.21% >= 85%`, zero exclusions)
- `scripts/ci/check-cucumber-no-skips.py target/cucumber.json`: **PASS** (`total_scenarios=47, adm_scenarios=17, bad_steps=0`)
- `scripts/ci/test/workflow-runners.test.mjs`: **PASS** (`3/3`)
- `gherkin-lint@4.2.4`: **PASS** (`0` errors)
- `regression/MVP-2.manifest`, `MVP-3.manifest`, `MVP-4.manifest` + `.eval.sha256` / `mvp3.eval.sha256` / `mvp4.eval.sha256`: **PASS**
- Zero dependency version changes (`RULE-GATE-04` N/A); zero tests deleted, skipped, or weakened; strict anonymity verified.
