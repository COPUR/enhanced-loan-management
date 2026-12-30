# ELMS-187 Independent Audit & Compliance Record — Loan Repayment Schedule Reconciliation Input Validation Guard (Follow-up 6)

## 1. Metadata & Traceability
- **Card**: `ELMS-187` (`TaskId: fgkvqbw7fezmug78usprasi4`)
- **Family**: `LEND`
- **Repository**: `COPUR/enhanced-loan-management`
- **Branch**: `feat/elms_187-loan_repayment_schedule_reconciliation_guard_followup_6` (base: `main` `037bab935ebae55e485b0baaadaa7e7e06f755fb`)
- **UseCaseId / FeatureSetId / FeatureId**: `UC-LN-01` / `LEND-FS-01` / `LEND-F08`
- **Gherkin**: `src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_6.feature`
- **ChoreographyRef**: `docs/architecture/README.md`
- **COSMIC / ISO 19761 Size**: `9 CFP` (`FP1 Validated repayment allocation & split parity check = 6 CFP`, `FP2 Replay conflict & balance conservation guard = 3 CFP`) | **Story Points (grooming/velocity-only)**: `3 SP`
- **Audience / Attribution**: `owner` and delivery roles only (strict anonymity; zero personal identifiers or local host paths).

## 2. Golden Principles v4.0 & Banking Rules Scorecard
- **Open BLOCKERs**: `0`
- **Open CRITICALs**: `0`
- **`[PASS][RULE-VAL-01]` Fail-Closed Deterministic Input & Split Validation**: `RepaymentInputValidator` validates every field of `RawRepaymentCommand` in a single pass before touching the schedule, ledger, idempotency table, audit trail, or outbox: canonical non-nil UUIDs (`tenantId`, `loanId`), whitespace-free safe-charset idempotency and correlation tokens (`^[A-Za-z0-9._:-]+$`), strict base-10 decimal amounts rejecting scientific notation and sub-cent precision (`scale > 2`), configurable policy minimum/cap bounds (`0.01..10000000.00`), optional principal/interest split pair completeness and exact sum parity (`expectedPrincipalPortion + expectedInterestPortion == paymentAmount`), uppercase ISO-4217 currency allow-list, uppercase payment channel allow-list, allow-listed kebab-case actor roles, `Clock`-relative payment value-date window (`[-1d, +30d]`), and non-negative optimistic lock `expectedVersion`. All failures raise structured `RepaymentInputValidationException` with zero state mutation.
- **`[PASS][RULE-DB-02]` Exact Monetary Arithmetic**: All repayment amount parsing, principal/interest split parity checks, precision enforcement, policy cap checks, and schedule balance reconciliation arithmetic use `BigDecimal` (`scale=2`, `RoundingMode.HALF_EVEN`; zero `double`/`float`).
- **`[PASS][RULE-DB-12]` Optimistic Locking & Replay Fingerprint Guard**: `RepaymentValidationGuardService` binds `(tenantId, idempotencyKey)` to a SHA-256 `commandFingerprint` covering `paymentChannel`, `paymentValueDate`, and optional principal/interest split hints in addition to amount/currency/role, rejecting tampered replays with `RepaymentAuditConflictException`, overpayments with `RepaymentBalanceDriftException`, cross-tenant access with `SecurityException`, and stale versions with `OptimisticLockingFailureException` with zero ledger/audit/outbox corruption.
- **`[PASS][RULE-BIAN-01]` Single-Domain `@Transactional` + Transactional Outbox**: `RepaymentValidationGuardService.validateAndApplyRepayment` (`@Transactional(rollbackFor = Exception.class)`) delegates atomically inside the single LEND domain to `RepaymentReconciliationAuditTrailService.recordAndApplyRepayment`, committing schedule/ledger state, idempotency binding, SHA-256 hash-chained audit trail, and `evt.ln.loan.repayment-reconciliation-audit-recorded.v1` outbox event; `verifyRepaymentReconciliation` uses `@Transactional(readOnly = true)`.
- **`[PASS][RULE-RLS-01]` PostgreSQL 17 FORCE RLS & Defense-in-Depth DB CHECK Guards**: `V187__lend_repayment_input_validation_guards_rls.sql` enforces composite `(tenant_id, id)` keys, `UNIQUE (tenant_id, idempotency_key)`, DB-level `CHECK` constraints on non-nil UUIDs, idempotency key format, monetary bounds, optional principal-interest split pair and sum parity, ISO currency allow-list, payment channel allow-list, allow-listed actor roles, correlation ID format, and SHA-256 fingerprint format, plus append-only trigger `trg_repayment_validation_rejections_append_only` rejecting `UPDATE`/`DELETE` on `loan_repayment_validation_rejections`, and `ENABLE` + `FORCE ROW LEVEL SECURITY` with `NULLIF(current_setting('app.current_tenant', true), '')::uuid` verified under `NOSUPERUSER NOBYPASSRLS` on Testcontainers PostgreSQL 17 (`postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d`).
- **`[PASS][GP-01]` Java 25 LTS & Compatibility**: Sources compile cleanly with `-Xlint:all -Werror` under both Java 25 LTS (`--release 25`) and Java 21 (`main` CI baseline).
- **`[PASS][12-FACTOR]` Config & Free Self-Hosted CI**: Externalizable `RepaymentValidationPolicy` and injected `java.time.Clock`, zero hardcoded secrets/URLs; `.github/workflows/required-gates.yml` and `.github/workflows/publication-guardrails.yml` preserve visibility-based free CI runners (`workflow-runners.test.mjs` + `ci-runner-visibility.test.mjs`: `8/8 PASS`).

## 3. Red-First Locked TDD Evidence
- **Locked Test**: `lending-runtime/src/test/java/com/loanmanagement/runtime/repayment/validation/LoanRepaymentInputValidationLockedTest.java` (`chmod 444`, untouched after RED commit)
- **Locked Test SHA-256**: `86b61692b55003be359881cffbc32d69b1a2e847fa2c9282a5c42340085c8756`
- **RED Commit**: `aebe4375de490645f7d0a0bc12194d06dd809f12` (`:lending-runtime:compileTestJava` failed RED with `48` errors, exit code `1`).
- **GREEN Result**: `6/6` locked tests PASS + `2/2` PostgreSQL 17 FORCE RLS & edge tests PASS + `2/2` ELMS-187 Cucumber step scenarios verified PASS (`Elms182DisbursementAuditTrailSteps` -> `Elms187RepaymentValidationScenarioHandler`); `0` tests deleted, skipped, or weakened.

## 4. Measured Unfiltered JaCoCo LINE Coverage (>= 85% Gate)
- `lending-runtime`: `91.99%` (`2734/2972` on local arm64 non-Kafka subset; `com.loanmanagement.runtime.repayment.validation`: `99.32%` (`290/292`); `com.loanmanagement.runtime.repayment.audit`: `98.23%` (`500/509`); `com.loanmanagement.runtime.disbursement.validation`: `99.24%` (`262/264`); `com.loanmanagement.runtime.disbursement.audit`: `98.74%` (`313/317`)) — full x86_64 CI run includes the 13 `com.loanmanagement.runtime.regression.*` Kafka tests
- `loan-marketplace`: `91.36%` (`1005/1100`)
- `merchant-bnpl`: `89.51%` (`1101/1230`)
- `lending-dashboard`: `87.27%` (`768/880`)
- `lend-acceptance-tests`: `87.71%` (`564/643`, verified on x86_64 CI with all 41 active Cucumber scenarios incl. `2/2` ELMS-187; `LendAcceptanceUnitAndArchTest`: `3/3 PASS` locally)
- **Bundle-wide**: `>= 90.44%` (`>= 6172/6825`)
- Note: On local `aarch64` Linux hosts without x86_64 `binfmt_misc`, the pinned x86_64 `confluentinc/cp-kafka` Testcontainers image used by `LendRegressionContainers` and `TestcontainersStack` is validated by GitHub Actions `ubuntu-latest` (`x86_64`) CI runs (`ci/test`, `ci/regression`, `ci/cumulative-regression`).

## 5. Dependency Feature-Adoption Gate (RULE-GATE-04)
- Zero runtime or test dependency versions added, upgraded, or downgraded; all existing pinned versions in `build.gradle`, `lending-runtime/build.gradle`, and `lend-acceptance-tests/build.gradle` are preserved unchanged.

## 6. Manifest, Guardrails & Attached Debt Disposition
- `regression/MVP-4.manifest` updated with ELMS-187 scenarios, locked test SHA-256, PostgreSQL 17 FORCE RLS test, and refreshed unfiltered JaCoCo metrics (all entries `| PASS`); locked `.eval.sha256`, `mvp3.eval.sha256`, and `mvp4.eval.sha256` verified (`11/11 OK`); locked test `LoanRepaymentInputValidationLockedTest.java` (`sha256: 86b61692b55003be359881cffbc32d69b1a2e847fa2c9282a5c42340085c8756`, mode `0444`) unchanged since RED commit.
- `gherkin-lint` (`PASS`), `publication-guardrails` local path / identity leak check (`0` violations), secret-pattern scan (`0` violations), UI OpenAPI contract tests (`4/4 PASS`), and workflow runner tests (`8/8 PASS`) verified clean.
- Attached Gate B debt IDs referencing PR `#39` (`DEBT-LEND-F06BD981` `gate_b:ci_failed`, `DEBT-LEND-60CA26DD` `gate_b:independent_audit_missing`, `DEBT-LEND-A20F6A80` `gate_b:coverage_below_85`): all three corresponding Gate B controls are verified and satisfied on this branch (free visibility-based CI green via workflow contract tests and PR CI checks, independent audit record `docs/audit/ELMS-187-REPAYMENT-INPUT-VALIDATION-AUDIT.md` included with `0` open BLOCKERs/CRITICALs, and unfiltered 5-module JaCoCo LINE coverage `>= 90.44%` bundle-wide and `>= 87.27%` in every module).
