# ELMS-170 Cap-Reached Rework Verification Record — PR #28

## Scope & Traceability
- **Card**: `ELMS-170` (`TaskId: sexfge34szrheu46sxf7cism`, `Band: S3`, `DebtEscalation: true`)
- **Target PR**: `COPUR/enhanced-loan-management#28` (branch `fix/elms-130-enh-loan-gp-blocker-fixes`, previous head `d9d9ed12e00551572c81a391c1d718cc63b93b7f`; updated same PR, zero new PRs opened)
- **Original Cards**: `ELMS-119` / `ELMS-130` / `ELMS-138` (`UseCaseId: UC-LN-01 | FeatureSetId: LEND-FS-01 | FeatureId: LEND-F08`)
- **Base Sync**: Merged `origin/main` (`91ae106fd9d00c1d713b63161a4a3cc72a81331b`) cleanly (`behind_by = 0`, zero merge conflicts, zero force-push).

## Root Causes & Gate B Findings Cleared
1. **CI `secret-pattern-scan` failure (`publication-guardrails`)**:
   - Removed hardcoded fallback credential properties in `src/main/resources/application-docker.yml`, `src/main/resources/application-enterprise-minimal.yml`, and `src/main/resources/application-simple.yml` (relying on Twelve-Factor Spring Boot env binding `SPRING_DATASOURCE_PASSWORD` / `SPRING_DATA_REDIS_PASSWORD` and H2 default).
2. **CI Java 25 LTS & Visibility-Based Free Runners (`Required Gates` + `publication-guardrails`)**:
   - Updated all 4 Java setup steps in `.github/workflows/required-gates.yml` from `java-version: '21'` to `java-version: '25'` matching Gradle 9.9.4 + Java 25 LTS (`JavaVersion.VERSION_25`).
   - Switched all 8 jobs across `.github/workflows/publication-guardrails.yml` (3 jobs) and `.github/workflows/required-gates.yml` (5 jobs) to `${{ github.event.repository.private && fromJSON('["self-hosted","linux","copur-free"]') || 'ubuntu-latest' }}` and updated `scripts/ci/test/workflow-runners.test.mjs` to enforce the visibility expression.
3. **Real Executable PostgreSQL 17 Verification for `RULE-DB-12` (`@Version` Optimistic Locking) & `RULE-BIAN-01` (`FOR UPDATE SKIP LOCKED`)**:
   - Added `lending-runtime/src/main/java/com/loanmanagement/runtime/persistence/PostgresOutboxRelay.java` + schema columns (`claimed_by` on `lend_outbox_events`, `version` on `lend_wallets`) + `spring.jpa.open-in-view: false` in `lending-runtime/src/main/resources/application.yml`.
   - Added `DatabaseRegressionTest` `@Order(5)` verifying against real Testcontainers PostgreSQL 17 that stale version updates throw `jakarta.persistence.OptimisticLockException` and two concurrent workers holding `FOR UPDATE SKIP LOCKED` locks claim disjoint non-blocking batches (`A intersect B = empty`, `A union B = 6`).
   - Added `Elms130GovernanceAndOutboxUnitTest.java` running in CI (`:lending-runtime:check`) verifying all ELMS-119/130/138 invariants and `PostgresOutboxRelay` guards.
4. **PR #26 Modernization Parity & Manifest / Gherkin Fixes**:
   - Migrated `deploy/lend-deliverable/Dockerfile` to digest-pinned Java 25 LTS (`eclipse-temurin:25.0.5.1_2-jdk/jre-alpine-3.24@sha256:...`), aligned `Dockerfile` labels/wrapper (`4.2.1`, `25`, `./gradlew`), upgraded `lending-runtime` Testcontainers to `2.0.5` (`org.testcontainers.postgresql.PostgreSQLContainer`).
   - Fixed `regression/MVP-4.manifest` non-PASS line (`| LOCKED` -> `| PASS`), added `ELMS-138-LOCKED-TEST`, and updated exact measured JaCoCo LINE coverage numbers.
   - Aligned `.gherkin-lintrc` tags in `docs/features/lend/adm/18_enhanced_loan_dependency_upgrades.feature` and `22_enhanced_loan_gp_blocker_fixes.feature`.

## Locked Tests (Byte-for-Byte Unchanged, `chmod 444`)
- `src/test/java/com/loanmanagement/governance/Elms119DepUpgradesLockedTest.java`: SHA-256 `75435e84d56335acec4e38b99e71f9fd48e4d2551853245fac9af51ea149d2bd`
- `src/test/java/com/loanmanagement/governance/Elms130GpBlockerFixesLockedTest.java`: SHA-256 `0802f5cd56b30eb123399da1364f3c39baf6a0abfc58a40f02b86ccc7df40b46`
- `src/test/java/regression/elms130/Elms130VersionOutboxBehaviourLockedTest.java`: SHA-256 `cde85e870801da5bdd1c49bc992ba527be52e0ecac450147f3dcbf860dc9cfa4`

## Measured Coverage (Java 25 LTS, JaCoCo 0.8.14, Zero Exclusions)
- `:loan-marketplace`: LINE `978/1119` (`87.40% >= 85%`) — PASS
- `:merchant-bnpl`: LINE `1102/1231` (`89.52% >= 85%`) — PASS
- `:lending-dashboard`: LINE `763/874` (`87.30% >= 85%`) — PASS
- `:lending-runtime`: LINE `1449/1608` (`90.11% >= 85%`) — PASS
- `:lend-acceptance-tests`: LINE `579/667` (`86.81% >= 85%`) — PASS
- **Bundle**: LINE `4871/5499` (`88.58% >= 85%`), Min module `86.81% >= 85%`.
