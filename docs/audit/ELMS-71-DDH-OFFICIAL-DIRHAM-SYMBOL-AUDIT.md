# ELMS-71 Independent Audit & Compliance Record — [DDH] Official Dirham Symbol Support in Wallets, Statements and APIs

## 1. Metadata & Traceability
- **Card**: `ELMS-71` (`TaskId: sdg9j942odzppbg4xojmdpjq`)
- **Family**: `LEND` (`ELMS`)
- **Repository**: `COPUR/enhanced-loan-management`
- **Branch**: `feat/elms_71-backlog` (base: `main` `97835b1`)
- **UseCaseId / FeatureSetId / FeatureId**: `UC-ELMS-BACKLOG` (`@UC-LN-01`) / `ELMS-FS-BACKLOG` / `ELMS-F-71`
- **Gherkin**: `src/test/resources/features/lend/elms_71_ddh_official_dirham_symbol.feature` and `features/backlog/elms_71.feature`
- **ChoreographyRef**: `docs/architecture/README.md`
- **Regulatory Reference**: Central Bank of the UAE (CBUAE) Annual Report 2025 — Official Dirham Symbol for physical and digital forms (`https://centralbank.ae/en/news-and-publications/publications/cbuae-annual-reports/central-bank-annual-report-2025/`), Unicode 18.0 `U+20C3` (`UAE DIRHAM SIGN`), and ISO 4217 `AED` wire interoperability mandate.
- **Debt Cleared**:
  - `DEBT-ELMS-70987217` & `DEBT-ELMS-E7B7B230`: Single-repository scope strictly contained inside `COPUR/enhanced-loan-management` on branch `feat/elms_71-backlog` targeting `main` (zero multi-repo bundling, zero branch mismatch).
  - `DEBT-ELMS-75758E4E`: Complete, non-draft executable specification covering physical and digital CBUAE Dirham forms, client capability negotiation (`U+20C3` with `AED` fallback), ISO 4217 `AED` API payload enforcement, BIAN Control Record lifecycle, PostgreSQL 17 FORCE RLS schema, OpenAPI 3.1 contract, UI formatter, and red-first locked verification evidence.
- **COSMIC / ISO 19761 Size**: `8 CFP` (`FP1 Card intake and specification = 3 CFP`, `FP2 Change implementation and verification = 5 CFP`) | **Story Points (grooming/velocity-only)**: `3 SP`
- **Audience / Attribution**: `owner` and delivery roles only (strict anonymity; zero personal identifiers or local host paths).

## 2. Golden Principles v4.0, BIAN Transaction, Security & Scale Scorecard
- **Open BLOCKERs**: `0`
- **Open CRITICALs**: `0`
- **`[PASS][RULE-CBDC-71]` Official Dirham Symbol (Physical & Digital Forms) + ISO 4217 `AED` Wire Invariant**:
  - Supports both official CBUAE Dirham forms (`DirhamForm.PHYSICAL` -> `cbuae-dirham-physical-v1`, `DirhamForm.DIGITAL` -> `cbuae-dirham-digital-v1`) using Unicode 18.0 `U+20C3` (`UAE DIRHAM SIGN`), left-placed with a non-breaking space (`\u20C3\u00A01,450.50` / `-\u20C3\u00A0549.50`), CBUAE minimum dimensions (`12px` digital, `5pt` print), standalone clearspace (`1/3`), and strict exclusivity (never renders symbol and `AED` simultaneously).
  - Client capability negotiation (`X-Client-Dirham-Symbol-Support` header or payload): `UNICODE_U20C3` and `VECTOR_SVG_BADGE` render `\u20C3`; `LEGACY_FALLBACK` (default when unsupported/unspecified) falls back cleanly to `AED`; `ARABIC_FALLBACK` renders `د.إ`.
  - **API Payload Invariant**: All outbound API payloads, database rows, audit entries, and outbox events strictly retain ISO 4217 `currency = "AED"`. Incoming API requests passing symbol glyphs (`\u20C3`, `د.إ`, `DH`, `Dhs`) or non-AED currency codes fail closed with `DdhSymbolValidationException` (`HTTP 400 CURRENCY_CODE_NOT_ISO_AED`) and zero partial state.
  - **Wallet & Dashboard UI (`ui/src/currency/dirhamSymbol.ts`, `ui/src/app.ts`)**: Progressive-enhancement Dirham symbol formatter renders `\u20C3` where client glyph/font support is present, falls back safely to `AED` without tofu/box glyphs, preserves non-AED currencies (e.g. `TRY`), enforces zero DOM-XSS sinks (`.innerHTML`/`.outerHTML`/`.style.`/`localStorage`/`sessionStorage`), and keeps all API payloads strictly ISO 4217 `AED`.
- **`[PASS][RULE-DB-02]` Exact Monetary Arithmetic & Statement Reconciliation**: All wallet displays, statement opening/closing balances, and line items use `BigDecimal` (`scale=2`, `RoundingMode.HALF_EVEN`; zero `double`/`float`). Statement issuance enforces exact reconciliation (`openingBalance + sum(signedLineAmounts) == closingBalance`); any drift fails closed (`STATEMENT_BALANCE_RECONCILIATION_MISMATCH`) with zero state mutation.
- **`[PASS][RULE-DB-12]` Optimistic Locking**: `voidStatement` enforces `expectedVersion` parity; stale version commands fail closed with `OptimisticLockingFailureException` (`HTTP 409 OPTIMISTIC_LOCK_CONFLICT`) and zero mutation.
- **`[PASS][RULE-BIAN-01]` Explicit BIAN Control Record States & Single-Domain `@Transactional`**: Explicit lifecycle states (`INITIATED`, `BOOKED`, `SETTLED`, `REVERSED`) and BIAN action terms (`INITIATE_STATEMENT`, `EXECUTE_RENDER`, `CONTROL_VOID`, `RETRIEVE_DISPLAY`). Mutations commit atomically under `@Transactional(rollbackFor = Exception.class)` with Transactional Outbox event `evt.ddh.symbol-statement.transitioned.v1`; inquiries (`formatAmount`, `renderWalletDisplay`, `getStatement`, `listHolderStatements`, `verifyStatementAuditTrail`) execute under `@Transactional(readOnly = true)`.
- **`[PASS][RULE-SEC-01]` Mandatory FAPI 2.0 DPoP Auth, RBAC & Single Validated Config Loader**: All 6 `/api/v1/lend/ddh/symbol/**` endpoints are protected by `Fapi2DpopDashboardFilter` (`401` unauthenticated, `403` missing tenant claim or down-scoped token) and `@PreAuthorize` (`SCOPE_lend.wallet.write` for statement issuance/voids, `SCOPE_lend.wallet.read` / `SCOPE_lend.dashboard.read` for format preview, wallet display, and statement retrieval). Configuration and I/O budgets are validated at startup in `LendingRuntimeProperties.validateGuardrails()` and `DdhDirhamSymbolPolicy.fromProperties(...)`, with feature-flag kill switch `LEND_DDH_DIRHAM_SYMBOL_ENABLED` (`HTTP 503` when disabled).
- **`[PASS][RULE-SCALE-01]` Per-Endpoint I/O Budgets & Zero N+1 / Zero Filesystem Scans**: Wallet display and statement retrieval/listing execute in a single bounded query (`1 <= maxQueriesPerRequest=3`, `limit <= maxQueryPageSize=25`, `lines <= maxStatementLines=200`, latency `<= maxLatencyBudgetMs=25ms`), verified in `DdhDirhamSymbolPostgresRlsBudgetAndApiTest`, with zero filesystem scans and zero per-record query loops on hot paths.
- **`[PASS][RULE-IDEMP-01]` Fail-Closed Idempotency & Payload Fingerprint Guard**: Statement issuance and voiding enforce `(tenantId, idempotencyKey)` with SHA-256 command fingerprinting. Replays return original receipts (`replayed=true`) without duplicate statements, audit entries, or outbox events; conflicting payloads fail closed with `DdhSymbolIdempotencyConflictException` (`HTTP 409 IDEMPOTENCY_CONFLICT`).
- **`[PASS][RULE-AUDIT-01]` Tamper-Evident Append-Only Audit Trail**: Every statement transition is SHA-256 hash-chained (`GENESIS -> entryHash_1 -> ...`) with monotonic `sequenceNumber` and ISO 4217 `AED` check; `V71__ddh_official_dirham_symbol_statements_rls.sql` installs `trg_ddh_dirham_statement_audit_append_only` rejecting `UPDATE` and `DELETE`, verified on real PostgreSQL 17.
- **`[PASS][RULE-RLS-01]` PostgreSQL 17 FORCE RLS**: `V71__ddh_official_dirham_symbol_statements_rls.sql` enforces composite `(tenant_id, id)` primary keys across all 4 tables (`ddh_dirham_statements`, `ddh_dirham_statement_idempotency`, `ddh_dirham_statement_audit_entries`, `ddh_dirham_statement_outbox`), `CHECK (currency = 'AED')`, `UNIQUE (tenant_id, idempotency_key)`, `UNIQUE (tenant_id, holder_id, sequence_number)`, `ENABLE` + `FORCE ROW LEVEL SECURITY`, and fail-closed `NULLIF(current_setting('app.current_tenant', true), '')::uuid` policies verified under `NOSUPERUSER NOBYPASSRLS` on Testcontainers PostgreSQL 17 (`postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d`).
- **`[PASS][GP-01]` Java 25 LTS & Compatibility**: All 29 ELMS-71 production, test, and Cucumber Java sources compile cleanly with `--release 25 -Xlint:all -Werror` under Java 25 LTS (`25.0.5.1`, `0` warnings, `0` errors) and pass all Gradle module gates under the `main` CI baseline.
- **`[PASS][CONTRACT-01]` Contract-First OpenAPI 3.1**: All 6 `/api/v1/lend/ddh/symbol/**` operations and strongly typed schemas are documented in `api/openapi/lending-dashboard-v1.yaml` (`currency: enum: [AED]`, `additionalProperties: false`, zero `nullable: true`, zero `Map<String, Object>` payloads, Redocly lint `0` errors, UI OpenAPI typegen + TypeScript `typecheck` + contract & Dirham symbol suite `5/5 PASS`).

## 3. Red-First Locked TDD Evidence
- **Locked Test**: `lending-runtime/src/test/java/com/loanmanagement/runtime/ddh/symbol/DdhDirhamSymbolLockedTest.java` (`chmod 444`, untouched since RED commit)
- **Locked Test SHA-256**: `f804373bac8a50a367fdbddda36725849e187ff4b1c91953618d22f196d33c15`
- **RED Commit**: `c2eed4b74a12425c3ce2a100689b7bc60b64ce93` (`:lending-runtime:compileTestJava` failed RED with `89` errors, exit code `1`).
- **GREEN Result**: `6/6` locked Dirham symbol tests PASS + `3/3` PostgreSQL 17 FORCE RLS, FAPI 2.0 DPoP API & I/O budget tests PASS + `3/3` ELMS-71 Cucumber scenarios PASS (`51/51` cumulative Cucumber scenarios PASS) + `5/5` UI OpenAPI & Dirham symbol contract tests PASS + all 5 Gradle modules PASS; `0` tests deleted, skipped, or weakened.

## 4. Measured Unfiltered 5-Module JaCoCo LINE Coverage (>= 85% Gate)
- `lending-runtime`: `com.loanmanagement.runtime.ddh.symbol`: `97.23%` (`597/614`); `com.loanmanagement.runtime.ddh.multiwallet`: `97.74%` (`561/574`); cumulative `lending-runtime`: `95.60%` (`5103/5338`, zero exclusions)
- `loan-marketplace`: `91.36%` (`1005/1100`)
- `merchant-bnpl`: `89.51%` (`1101/1230`)
- `lend-acceptance-tests`: `87.71%` (`564/643`, zero exclusions)
- `lending-dashboard`: `87.27%` (`768/880`)
- **Bundle-wide**: `92.93%` (`8541/9191`, `>= 85%` gate across all 5 modules, zero exclusions)

## 5. Twelve-Factor Compliance Table
| Factor | Status | Evidence |
|---|---|---|
| I. Codebase | PASS | Single repo, feature branch `feat/elms_71-backlog` from `main`, zero env-specific code forks |
| II. Dependencies | PASS | Zero dependency additions/upgrades/downgrades across Gradle and `ui/package-lock.json`; PostgreSQL image digest-pinned |
| III. Config | PASS | `LendingRuntimeProperties` + `DdhDirhamSymbolPolicy.fromProperties` read from env vars in `application.yml`; zero hardcoded hosts/ports/URLs |
| IV. Backing services | PASS | Persistence abstracted behind `DdhDirhamSymbolStore` and `DdhMultiWalletStore`; PostgreSQL 17 schema delivered via `V71` |
| V. Build, release, run | PASS | No runtime build/install at container start; Java 21 CI baseline, Java 25 LTS strict compile, and UI TypeScript build all pass |
| VI. Processes | PASS | Stateless REST/service tier and pure TypeScript formatter; zero browser storage (`localStorage`/`sessionStorage`) or local disk state |
| VII. Port binding | PASS | Preserves `0.0.0.0:${PORT:8080}` and `PUBLIC_BASE_URL` derivation in `application.yml` |
| VIII. Concurrency | PASS | Optimistic locking (`expectedVersion`) + synchronized/DB unique idempotency guards; no in-web schedulers |
| IX. Disposability | PASS | Feature-flag kill switch (`LEND_DDH_DIRHAM_SYMBOL_ENABLED`), idempotent replay, and atomic `CONTROL_VOID` (`REVERSED`) |
| X. Dev/prod parity | PASS | Flyway migration `V71` verified against real PostgreSQL 17 container (`NOSUPERUSER NOBYPASSRLS`) |
| XI. Logs | PASS | No file log writers introduced; auditable events emitted to append-only audit trail and transactional outbox |
| XII. Admin processes | PASS | Schema evolution delivered via versioned Flyway migration `V71__ddh_official_dirham_symbol_statements_rls.sql` |

## 6. Dependency Feature-Adoption Gate (RULE-GATE-04)
- Zero runtime, test, or UI dependency versions added, upgraded, or downgraded; all existing pinned versions across `build.gradle`, `lending-runtime/build.gradle`, `lend-acceptance-tests/build.gradle`, and `ui/package-lock.json` are preserved unchanged.

## 7. Manifest & Guardrails Verification
- `regression/MVP-4.manifest` updated with ELMS-71 scenarios, locked test SHA-256 (`f804373b`), PostgreSQL 17 FORCE RLS / FAPI 2.0 DPoP API / I/O budget test, UI Dirham symbol contract tests (`5/5 PASS`), and refreshed unfiltered JaCoCo metrics (all entries `| PASS`); locked `.eval.sha256`, `mvp3.eval.sha256`, and `mvp4.eval.sha256` verified (`11/11 OK`).
- `gherkin-lint` (`PASS`), Redocly OpenAPI 3.1 lint (`PASS`), UI OpenAPI contract & Dirham symbol & XSS/CSP tests (`5/5 PASS`), controller generic-map guardrail (`PASS`), `publication-guardrails` local path / identity leak check (`0` violations), secret-pattern scan (`0` violations), `gitleaks` (`0` leaks), step anti-pattern scan (`0` violations), and workflow runner tests (`8/8 PASS`) verified clean.
