# ELMS-172 Cap-Reached Rework Verification Record — PR #32

## Scope & Traceability
- **Card**: `ELMS-172` (`TaskId: c1x522kelz9q9fo13qvl3lhs`, `Band: S3`, `DebtEscalation: true`)
- **Target PR**: `COPUR/enhanced-loan-management#32` (branch `feat/elms-132-lend-golden-principles-additions`, previous head `fb6cf6e253600746c9767804dc7816fce546abed`; updated same PR, zero new PRs opened)
- **Original Card**: `ELMS-132` (`UseCaseId: UC-ELMS-22 | FeatureSetId: ELMS-FS-22 | FeatureId: ELMS-F22`)
- **Base Sync**: Merged `origin/main` (`91ae106fd9d00c1d713b63161a4a3cc72a81331b`) cleanly (`behind_by = 0`, zero merge conflicts, zero force-push).

## Root Causes & Gate B Findings Cleared
1. **CI Runner Visibility & Public Coverage Action (`ci_failed`)**:
   - Switched all 8 jobs across `.github/workflows/publication-guardrails.yml` (3 jobs) and `.github/workflows/required-gates.yml` (5 jobs) from hard-coded `[self-hosted, linux, copur-free]` to `${{ github.event.repository.private && fromJSON('["self-hosted","linux","copur-free"]') || 'ubuntu-latest' }}` and updated `scripts/ci/test/workflow-runners.test.mjs` to enforce the visibility expression.
2. **Gherkin Lint & Cucumber Suite Compatibility (`08_golden_principles_additions.feature`)**:
   - Fixed `.gherkin-lintrc` tag violations (`@mvp5`, `@ELMS-FS-22`, `@ELMS-F22`, missing `@mvp-v0.4`) and moved the card/feature metadata to a comment header while tagging `@lend @UC-ELMS-22 @adm-g` (`@p0 @regression @mvp-v0.4` on scenarios) so `gherkin-lint@4.2.4` passes with 0 errors and `:lend-acceptance-tests:check` executes with 0 undefined steps.
3. **Executable PostgreSQL 17 RLS & Compliance Audit Verification (`RULE-DB-14`, `RULE-SEC-10`)**:
   - Added `lending-runtime/src/test/java/com/loanmanagement/runtime/persistence/LendTenantRlsSessionContextTest.java` verifying parameterized `set_config('app.current_tenant', ?, true)` and `REQUIRES_NEW` compliance audit inserts.
   - Added `DatabaseRegressionTest` `@Order(5)` verifying live against Testcontainers PostgreSQL 17 that `lend_runtime_dml` (`NOSUPERUSER NOBYPASSRLS`) under `FORCE ROW LEVEL SECURITY` isolates Tenant A from Tenant B and fails closed returning 0 rows when `app.current_tenant` is unset.

## Locked Test (Byte-for-Byte Unchanged, `chmod 444`)
- `lending-dashboard/src/test/java/com/loanmanagement/dashboard/infrastructure/security/GoldenPrinciplesAdditionsLockedTest.java`: SHA-256 `33a7421e31f265be3e668be6aee48329ff0d21f7d4dd42c2e7fe7587b5da1129` (`3/3 PASS`)

## Measured Coverage & Gate Verification
- `:lending-dashboard:check`: **PASS** — JaCoCo LINE `768/880` (`87.27% >= 85%`)
- `:lending-runtime:check`: **PASS** — JaCoCo LINE `1425/1590` (`89.62% >= 85%`, zero exclusions)
- `gherkin-lint@4.2.4`: **PASS** (`0` errors)
- `scripts/ci/test/workflow-runners.test.mjs`: **PASS** (`3/3`)
- `regression/MVP-2.manifest`, `MVP-3.manifest`, `MVP-4.manifest` + `.eval.sha256` / `mvp3.eval.sha256` / `mvp4.eval.sha256`: **PASS**
- Zero dependency version changes (`RULE-GATE-04` N/A); zero tests deleted, skipped, or weakened; strict anonymity verified.
