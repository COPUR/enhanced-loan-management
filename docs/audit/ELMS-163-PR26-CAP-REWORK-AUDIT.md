# ELMS-163 Cap-Reached Rework Verification Record — PR #26

## Rework Scope & Traceability
- **Card**: `ELMS-163` (`TaskId: ffhj4eis8ub8t7n0bd7qxe4h`) — Cap-reached rework for oldest open PR `#26`
- **Original Cards**: `ELMS-119` / `ELMS-126` (`UseCaseId: UC-ELMS-02 | FeatureSetId: ELMS-FS-DEP-01 | FeatureId: ELMS-F-DEP-06`)
- **Repository**: `COPUR/enhanced-loan-management`
- **Branch**: `feat/elms-119-enh-loan-java25-boot4` (same PR `#26`; zero new PRs opened)
- **Previous Head**: `e51ee0aa49d327cd57807f8ba0270ceade90b360`
- **Base Rebase Target**: `origin/main` (`91ae106fd9d00c1d713b63161a4a3cc72a81331b`)

## Root Causes & Gate B Findings Resolved
1. **Up-to-date with `main` (`rebase`)**: Merged `origin/main` (`91ae106`, incorporating `docs/audit/ELMS-117-ENH-LOAN-GP-V4-SCORECARD.md` and `docs/features/lend/adm/16_enhanced_loan_gp_audit.feature`) cleanly into `feat/elms-119-enh-loan-java25-boot4` (`behind_by = 0`, zero conflicts, zero force-push per repository push policy).
2. **CI Failure — Java 21 workflow vs Java 25 build (`ci_failed`, `java_25_required`, `[BLOCKER][GP-01]`)**: Updated all 4 Java setup steps in `.github/workflows/required-gates.yml` (`ci/build`, `ci/test`, `ci/regression`, `ci/cumulative-regression`) from `java-version: '21'` to `java-version: '25'`.
3. **CI Failure — Private action resolution error in `ci/test` (`ci_failed`)**: `ci/test` failed in step 1 (`Set up job`) with `Unable to resolve action copur/fintechbankx-platform-delivery-iac-cicd-templates, repository not found`. Vendored the exact script `coverage_summary.mjs` (from commit `7835fb2ebd4f2aeeb504bab5620335520cb4c210`, SHA-256 `00ab3c8db63cbd72967282aebf01b46170dd85f8030860cf419f18c71bd30c88`) into `scripts/ci/coverage_summary.mjs` and invoked it directly with identical `MIN_COVERAGE=85`, `FAIL_ON_MISSING=true`, `build/reports/coverage-summary.json`, and `GITHUB_STEP_SUMMARY` gates.
4. **Manifest gate violation (`manifest_broken`)**: Fixed `regression/MVP-4.manifest` line 86 (`ELMS-119-LOCKED-TEST`), which previously ended with `| LOCKED` instead of `| PASS` (causing `ci/cumulative-regression`'s `not ln.endswith("| PASS")` check to fail), and synchronized all 5 module JaCoCo LINE percentages to measured Java 25 / Boot 4.2.1 values.
5. **Stale Testcontainers 1.20.5 & Dockerfile Java 21 labels (`dep_adoption`, `java_25_required`)**:
   - Upgraded `lending-runtime/build.gradle` from `org.testcontainers:{junit-jupiter,postgresql,kafka}:1.20.5` to `org.testcontainers:testcontainers-{junit-jupiter,postgresql,kafka}:2.0.5` and updated `LendRegressionContainers.java` to `org.testcontainers.postgresql.PostgreSQLContainer`; removed stale `nimbus-jose-jwt:9.47` pin to align with Spring Boot 4.2.1 BOM.
   - Updated stale `LABEL spring-boot-version="3.3.6"`, `LABEL java-version="21"`, and `RUN gradle` -> `RUN ./gradlew` in `Dockerfile` (all 5 Dockerfiles retain digest-pinned `eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:...` and non-root `USER banking`).
   - Updated `docs/audit/ELMS-119-FEATURE-ADOPTION.md` to record every version change and remove the obsolete workflow-scope note.

## Locked Test & Verification Evidence (Java 25 LTS + Gradle 9.9.4)
- **Locked Test Unchanged**: `src/test/java/com/loanmanagement/governance/Elms119DepUpgradesLockedTest.java` (`chmod 444`, SHA-256 `75435e84d56335acec4e38b99e71f9fd48e4d2551853245fac9af51ea149d2bd`, `3/3` assertions PASS).
- **Per-Module & Bundle JaCoCo LINE Coverage (zero exclusions, measured via `scripts/ci/coverage_summary.mjs`)**:
  - `loan-marketplace`: `978/1119` (**`87.40%`** >= `85%`) — PASS
  - `merchant-bnpl`: `1102/1231` (**`89.52%`** >= `85%`) — PASS
  - `lending-dashboard`: `763/874` (**`87.30%`** >= `85%`) — PASS
  - `lending-runtime`: `1425/1584` (**`89.96%`** >= `85%`) — PASS (PostgreSQL 17, Redis 8.6, Kafka via Testcontainers 2.0.5)
  - `lend-acceptance-tests`: `579/667` (**`86.81%`** >= `85%`) — PASS (`33/33` active Cucumber scenarios + `3/3` Arch/Unit tests)
  - **Bundle Total**: `4847/5475` (**`88.53%`** >= `85%`, `0` failed tests)
## ELMS-164 Follow-Up Verification & External CI Runner Blocker
- **Additional Fixes Applied**:
  - Migrated `deploy/lend-deliverable/Dockerfile` builder and runtime stages from Java 21 (`eclipse-temurin:21-{jdk,jre}-alpine`) to digest-pinned Java 25 LTS (`eclipse-temurin:25.0.5.1_2-{jdk,jre}-alpine-3.24@sha256:...`), keeping non-root `USER lend:lend`.
  - Aligned `docs/features/lend/adm/18_enhanced_loan_dependency_upgrades.feature` tags (`@lend @UC-ELMS-02`, `@p0 @regression @mvp-v0.4`) and trailing newline to `.gherkin-lintrc`.
- **External Infrastructure Blocker (Outside Chief Authority)**:
  - GitHub Actions self-hosted runner `copur-free-lend` (`id: 21`, labels `[self-hosted, Linux, ARM64, copur-free]`) is reported by GitHub API as `status: "offline", busy: true` (`in_progress: 0`, `queued: 31` workflow runs since `2026-12-30T02:42:43Z`).
  - Independent non-author Gate B audit (`independent_audit`) must be recorded on the exact head SHA after CI completes; per policy, chief does not self-approve, merge, deploy, or restart host runners.

## Additional Gates
  - `regression/MVP-2.manifest`, `MVP-3.manifest`, `MVP-4.manifest`: all non-comment/non-section entries end with `| PASS`.
  - `docs/evidence/lend-proof/{.eval.sha256,mvp3.eval.sha256,mvp4.eval.sha256}`: all hashes intact.
  - `scripts/ci/test/workflow-runners.test.mjs`: `3/3 PASS`.
  - `publication-guardrails.yml` checks (`local-path-leak-check`, `secret-pattern-scan`): `PASS` across all changed files.
  - Strict anonymity verified (`owner`/roles and repository-relative paths only); no merge, approval, deploy, or restart performed.
