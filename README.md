# Enhanced Loan Management System (`svc-ln-loan-marketplace` / `svc-ln-merchant-bnpl` / `svc-ln-lending-dashboard`)

Enterprise Core Banking Lending & Payments (`LEND`, `elms-lending`) domain service hosting:
- **Multi-Lender Instant Cash Loan Marketplace (`loan-marketplace`, `LN-05` / `LN-06`):** Hexagonal DDD isolation, scatter-gather partner-bank offer aggregation, 15-day pre-limit expiry, HITL acceptance gates, family-local wallet disbursement + return-to-lender compensation saga, and contract-first OpenAPI 3.1 / AsyncAPI 3.0 interfaces.
- **Merchant BNPL Limit & Instalment Collection (`merchant-bnpl`, `LN-08` / `LN-J3`):** Hexagonal DDD authority, deterministic minor-unit amortisation up to `12` instalments, due-date auto-collection over in-family saved card or family-local wallet rails, cryptographic FAPI 2.0 (`DPoP` + RBAC `@PreAuthorize`), and contract-first OpenAPI 3.1 / AsyncAPI 3.0 specifications.
- **Wallet & Lending Business Dashboard & Responsive UI (`lending-dashboard` + `ui/`, `ELMS-40` / `LN-J1..J4`):** Contract-first OpenAPI 3.1 operational telemetry (`HealthStrip`), ratified business KPIs (`LEND-KPI-01..05`), portfolio read-models, mandatory human credit-offer acceptance gate (`POST /api/v1/lend/mcp/hitl-approvals/{approvalId}/decide`), and WCAG 2.2 AA responsive UI (`360px–1440px`, dark/light, typed OpenAPI 3.1 client, zero private endpoints).

## 1. Point of View and value pitch

- **Point of view:** This repository hosts the Lending & Payments (`LEND`, `elms-lending`) Core Banking loan origination, multi-lender instant cash loan marketplace (`LN-05/06`), merchant BNPL (`LN-08/J3`), and Wallet & Lending Business Dashboard (`ELMS-40`, `LN-J1..J4`) bounded contexts. All modules operate strictly inside Family 3 (`LEND`) with zero runtime or event dependency on external bounded contexts such as Open Finance.
- **Business value:** Enables verified retail borrowers, checkout shoppers, risk operators, and mandate-governed digital assistants to: (1) compare ranked BSMV/KKDF/APR cash loan offers within a 15-day pre-limit window with HITL confirmation and automatic wallet compensation (`ELMS-31`), (2) obtain merchant-scoped BNPL limits split over `2..12` monthly instalments with integer minor-unit precision, auto-collection on due dates, and immediate limit replenishment (`ELMS-32`), and (3) monitor wallet top-ups, loan funnel, PAR30 delinquency, BNPL utilisation, operational health, and explicit human credit-offer acceptance (`ELMS-40`).
- **Product value:** Partner channels, checkout platforms, and responsive web/mobile dashboards consume idempotent, sender-constrained (`DPoP` + RBAC) OpenAPI 3.1 REST endpoints via generated typed clients with deterministic math, RFC 9457 `ProblemDetail` responses, and W3C `traceparent` + CloudEvents `1.0` outbox traceability without cross-context database coupling or private UI routes.

## 2. Exposed services and contracts

The table below reflects [`api-manifest.yaml`](api-manifest.yaml) (`svc-ln-enhanced-loan-management`).

| Service | Interface (REST / event / MCP) | Version | Exposure (public / partner / internal) | Spec (Swagger / OpenAPI / AsyncAPI / MCP) | ASP catalog |
|---|---|---|---|---|---|
| `enterprise-banking-api` | REST (`OpenAPI 3.0.3`) | `2.1.0` | `internal` | [`src/main/resources/openapi/enterprise-banking-api.yaml`](src/main/resources/openapi/enterprise-banking-api.yaml) | `lend-enterprise-banking` (ASP sync pending `PLT-76`) |
| `loan-marketplace` | REST (`OpenAPI 3.1`) | `1.0.0` | `internal` | [`api/openapi/loan-marketplace-v1.yaml`](api/openapi/loan-marketplace-v1.yaml) | `lend-loan-marketplace` (ASP sync pending `PLT-76`) |
| `loan-marketplace-events` | Event (`AsyncAPI 3.0`) | `1.0.0` | `internal` | [`api/asyncapi/loan-marketplace-v1.yaml`](api/asyncapi/loan-marketplace-v1.yaml) | `lend-loan-marketplace-events` (ASP sync pending `PLT-76`) |
| `merchant-bnpl` | REST (`OpenAPI 3.1`) | `1.0.0` | `internal` | [`api/openapi/merchant-bnpl-v1.yaml`](api/openapi/merchant-bnpl-v1.yaml) | `lend-merchant-bnpl` (ASP sync pending `PLT-76`) |
| `merchant-bnpl-events` | Event (`AsyncAPI 3.0`) | `1.0.0` | `internal` | [`api/asyncapi/merchant-bnpl-v1.yaml`](api/asyncapi/merchant-bnpl-v1.yaml) | `lend-merchant-bnpl-events` (ASP sync pending `PLT-76`) |
| `lending-dashboard` | REST (`OpenAPI 3.1`) | `1.0.0` | `internal` | [`api/openapi/lending-dashboard-v1.yaml`](api/openapi/lending-dashboard-v1.yaml) | `lend-dashboard-ui` (ASP sync pending `PLT-76`) |

## 3. ASP registration (Api-Souq-Plus)

- **Manifest:** [`api-manifest.yaml`](api-manifest.yaml) (canonical in-repo service manifest).
- **Last registered:** Pending centralized `PLT-76` GitHub App rollout — OpenAPI 3.1, AsyncAPI 3.0, and `api-manifest.yaml` are staged in-repo; no push to `COPUR/Api-Souq-Plus` is performed from this PR.
- **How it stays current:** Once `PLT-76` automation is active for `LEND`, pushes to `main` and release tags synchronize `api-manifest.yaml` and OpenAPI/AsyncAPI specs idempotently into `COPUR/Api-Souq-Plus`.

## 4. Architecture Vision (BDAT)

- **Vision last reviewed:** `2026-12-05 Europe/Istanbul` — Business: `business-architect`; Data: `data-architect`; Application: `application-architect`; Technology: `technology-architect`; Pipeline: `cicd-devsecops`. Next review due `2027-03-05`.
- **ADRs and diagrams:** Detailed architecture documents live in [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md).

```mermaid
flowchart LR
    Borrower["Borrower / Checkout Channel (DPoP + FAPI2 + RBAC)"] -->|"REST + Idempotency-Key + Consent"| MktCtrl["LoanMarketplaceController (ELMS-31)"]
    Borrower -->|"REST + Idempotency-Key + traceparent"| BnplFilter["Fapi2DpopAuthenticationFilter -> BnplController (ELMS-32)"]

    MktCtrl -->|"Scatter-Gather + HITL"| MktSvc["LoanMarketplaceService"]
    MktSvc -->|"Timeout-Bounded Quotes"| Banks["PartnerBankAdapterPort (Garanti / Yapi Kredi / Isbank)"]
    MktSvc -->|"Disbursement / Compensation"| Wallet["FamilyWalletCreditPort (LEND-Local)"]
    MktSvc -->|"CloudEvents 1.0"| MktOutbox["KafkaMarketplaceOutboxAdapter"]

    BnplFilter -->|"Limit, Schedule (<=12), Collection"| BnplSvc["MerchantBnplService"]
    BnplSvc -->|"Due-Date Auto-Collect (SAVED_CARD / FAMILY_WALLET)"| Fund["BnplFundingCollectionPort"]
    BnplSvc -->|"Post-Save CloudEvents 1.0 Outbox"| BnplOutbox["KafkaBnplOutboxAdapter"]

    DashUI["Responsive WCAG 2.2 AA UI (ELMS-40, Typed OpenAPI 3.1 Client)"] -->|"FAPI2 DPoP + traceparent"| DashCtrl["LendingDashboardController (lending-dashboard)"]
    DashCtrl -->|"KPIs, HealthStrip & HITL Gate"| DashSvc["LendingDashboardService"]
```

### 4.1 Business (owner: business-architect)

- **Current state:**
  - `loan-marketplace` (`ELMS-31`): Supports `LN-05` (instant cash loan from partner banks credited to family-local wallet) and `LN-06` (multi-lender scatter-gather offer marketplace with per-bank rates, Turkish BSMV/KKDF/APR breakdown, ranking, and 15-day pre-limit auto-expiry), governed by explicit customer consent (`403`), HITL confirmation (`422`), and return-to-lender compensation on wallet credit failure.
  - `merchant-bnpl` (`ELMS-32`): Supports `LN-08` / `LN-J3` merchant BNPL credit-limit assignment with explicit consent (`403 CONSENT_REQUIRED`), checkout purchase splitting across `2..12` monthly instalments (deterministic integer remainder allocation), due-date auto-collection via `SAVED_CARD` or `FAMILY_WALLET`, available limit replenishment upon collection, and retry/failure tracking (`RETRY_PENDING` -> `FAILED`).
  - `lending-dashboard` & `ui/` (`ELMS-40`): Delivers the responsive (`360px–1440px`, light/dark) Wallet & Lending Business Dashboard surfacing all 5 `business-architect` KPIs (`LEND-KPI-01..05` with accessible Definition/Source/Owner disclosures), 5-signal operational `HealthStrip`, wallet/BNPL utilisation progress bars, PAR30 delinquency monitor, and mandatory human credit-offer acceptance (`LN-J1..J4`) with KFS/APR disclosure + confirmation phrase enforcement.
- **Target vision:** Full `LEND` digital business choreography (`LN-01..20`, `LN-J2`, `LN-J3`) connecting partner-bank underwriting, BNPL checkout limits, wallet credit/collection, persistent ledger storage, and live customer/operator dashboards inside one cohesive `LEND` domain family.
- **Gaps:** Production partner-bank/card-vault/wallet HTTP connectors, RDBMS Flyway migrations, and scheduled sweep workers remain open for the production-adapter follow-up wave.

### 4.2 Data (owner: data-architect)

- **Current state:**
  - `loan-marketplace`: Owns `LoanOfferSession`, `PartnerBankOffer`, `TurkishTaxBreakdown` (BSMV `15%` / KKDF `15%` basis points + integer minor units), and `LoanDisbursement` records emitting AsyncAPI 3.0 CloudEvents (`evt.ln.offer.received.v1`, `evt.ln.offer.expired.v1`, `evt.ln.loan.disbursed.v1`, `evt.wallet.credited.v1`, `wallet.credit.failed.v1`, `evt.ln.loan.disbursement-compensated.v1`) with zero PII.
  - `merchant-bnpl`: Owns `MerchantBnplLimit`, `BnplPurchase`, and `BnplInstalment` schedules using integer minor-unit `long` amounts and ISO 4217 currency, publishing AsyncAPI 3.0 CloudEvents (`evt.bnpl.limit.assigned.v1`, `evt.bnpl.purchase.created.v1`, `evt.bnpl.instalment.collected.v1`, `evt.bnpl.instalment.failed.v1`) with pseudonymous identifiers (`KVKK`/`GDPR` minimization).
  - `lending-dashboard`: Exposes strictly read-only portfolio/telemetry read-models (`WalletSnapshot`, `LoanSnapshot`, `OperationalMetricsSnapshot`) and idempotent `HitlCreditOffer` approval state backed by deterministic dry-run fixtures (`dryRun=true`, `externalPublishingEnabled=false`) with zero PII leakage and zero browser storage secret persistence.
- **Target vision:** PostgreSQL relational ledger + persistent 24h `Idempotency-Key` tables and outbox relay with schema-governed CloudEvents evolution and automated data retention.
- **Gaps:** Flyway DDL migrations and persistent JPA/PostgreSQL adapters (`bnpl_idempotency_keys`, `bnpl_outbox_messages`, marketplace sessions/outbox, dashboard projections) remain open for the production-adapter follow-up wave (legacy root `src/` still holds older uncompiled schema drafts).

### 4.3 Application (owner: application-architect)

- **Current state:** Clean Hexagonal Gradle subprojects `loan-marketplace`, `merchant-bnpl`, and `lending-dashboard` enforcing ArchUnit boundaries (`domain` isolated from `application`/`infrastructure`/Spring; `application` isolated from `infrastructure`). All three enforce typed `@Valid` controller records (zero `Map<String, Object>`), fail-closed cryptographic OAuth2 `DPoP` + `@PreAuthorize` scopes, UUID `X-FAPI-Interaction-ID` + non-zero W3C `traceparent`, RFC 9457 `ProblemDetail` errors, and `Idempotency-Key` 24h replay/`409` conflict semantics. The responsive UI (`ui/`) consumes a typed client generated directly from [`api/openapi/lending-dashboard-v1.yaml`](api/openapi/lending-dashboard-v1.yaml) via `openapi-typescript` with zero private endpoints and Playwright + `@axe-core/playwright` WCAG 2.2 AA verification (`docs/evidence/elms-40/`).
- **Target vision:** Full migration of legacy root `src/` services into modular Gradle subprojects with unified OpenAPI 3.1 / AsyncAPI 3.0 contract gates.
- **Gaps:** Legacy root `src/` contains pre-existing uncompiled files outside the modular subprojects; adapters use in-memory/seeded stores pending live persistence and Kafka cluster wiring.

### 4.4 Technology (owner: technology-architect; cicd-devsecops for the pipeline)

- **Current state:** Java 21 toolchain, Gradle `8.14.2`, Spring Boot `3.4.3`, Spring Security `6`, ArchUnit `1.4.1`, JaCoCo `0.8.12` enforcing `>= 85%` line coverage on `loan-marketplace`, `merchant-bnpl`, and `lending-dashboard`, compiler flags `-parameters -Xlint:unchecked -Xlint:deprecation` globally (`-Werror` enforced on all modular subprojects), plus `@redocly/cli` OpenAPI 3.1 lint, TypeScript `5.9` strict check, and Playwright + `axe` WCAG 2.2 AA verification. Secrets are strictly environment/vault-driven (in-memory only in UI).
- **Target vision:** Clean root multi-module build, patched pinned base container images, and automated GitHub Actions Required Gates across all modules.
- **Gaps:** Pre-existing root `Dockerfile*` / `docker-compose*.yml` CVE findings and legacy root `src/` compilation errors remain separate remediation work outside `ELMS-31`/`ELMS-32`/`ELMS-40`.

## 5. Domain position, rules, KPIs and compliance

- **Domain position:** `LEND` / `Core Banking Loan Marketplace, Merchant BNPL & Business Dashboard` (`svc-ln-loan-marketplace` / `svc-ln-merchant-bnpl` / `svc-ln-lending-dashboard`), operating strictly inside `LEND` with zero Open Finance runtime dependency.
- **Key business rules:**
  - `LN-05` / `LN-06` (`ELMS-31`): Consent-gated scatter-gather partner-bank quotes with Turkish BSMV/KKDF/APR breakdown, 15-day expiry, HITL approval (`422`), family-local wallet credit, and automatic return-to-lender compensation on wallet credit failure.
  - `LN-08` / `LN-J3` (`ELMS-32`): Checkout BNPL purchases across `2..12` instalments (`maxInstalments <= 12`), deterministic integer minor-unit remainder distribution, backoff-gated due-date auto-collection (`nextRetryAtUtc <= now`), and immediate limit utilization release upon collection.
  - `LN-J1..J4` (`ELMS-40`): Mandatory human credit-offer acceptance requiring explicit KFS/APR acknowledgement and confirmation phrase (`ACCEPT OFFER` / `REJECT OFFER` -> `422 HUMAN_CONFIRMATION_REQUIRED` when bypassed), `100%` OpenAPI 3.1 contract purity, `DRY-RUN` / `PUBLISHING OFF` indicator, and WCAG 2.2 AA (`0` critical/serious `axe` violations across `360px–1440px` light/dark).
  - Security & Resilience: Fail-closed FAPI 2.0 `Authorization` + `DPoP` (`401`), RBAC `@PreAuthorize` scopes (`403`), UUID `X-FAPI-Interaction-ID` + non-zero W3C `traceparent` (`400`), 24h `Idempotency-Key` replay/`409`, and `X-Agent-Mandate-ID` spend-cap/revocation checks (`403`).
- **KPIs:** `LEND-KPI-01..05` (Wallet top-up/refund ratio `< 5%`, loan approval & `100%` KFS disclosure, `100%` human offer acceptance / `0` autonomous bindings, on-time `>= 95%` & `PAR30 <= 3.0%`, BNPL utilisation `40%–75%`), operational health (`availability >= 99.9%`, `p95 <= 250ms`, `5xx < 0.2%`, `DLQ == 0`), and `>= 85%` JaCoCo LINE coverage across `loan-marketplace`, `merchant-bnpl`, and `lending-dashboard`.
- **Regulatory notes:** Built for `KVKK`/`GDPR` data minimization, Turkish/UAE consumer-credit KFS disclosures (`BSMV`/`KKDF`/`APR`), `FAPI 2.0` + `DPoP` sender-constrained tokens, WCAG 2.2 AA accessibility, and `RFC 9457` problem responses; formal compliance sign-off remains subject to regulatory gate.
- **Requirements:** Kaneo `ELMS-31` (`LN-05`, `LN-06`), `ELMS-32` (`LN-08`, `LN-J3`), and `ELMS-40` (`LN-DASH-UI`, `LN-J1..J4`) under parent epic `ELMS-36`.
- **Business-depth rating:** `4 / 5` (preliminary self-assessment) — BDAT + UX/UI review active (`2026-12-05`).

## UI Evidence (`ELMS-40`)

- Desktop `1280×800` Light: [`docs/evidence/elms-40/elms-40-desktop-1280-light.png`](docs/evidence/elms-40/elms-40-desktop-1280-light.png)
- Desktop `1280×800` Dark: [`docs/evidence/elms-40/elms-40-desktop-1280-dark.png`](docs/evidence/elms-40/elms-40-desktop-1280-dark.png)
- Desktop `1280×800` HITL Offer Drawer: [`docs/evidence/elms-40/elms-40-desktop-1280-hitl-drawer.png`](docs/evidence/elms-40/elms-40-desktop-1280-hitl-drawer.png)
- Mobile `360×800` Light: [`docs/evidence/elms-40/elms-40-mobile-360-light.png`](docs/evidence/elms-40/elms-40-mobile-360-light.png)
- Mobile `360×800` Dark: [`docs/evidence/elms-40/elms-40-mobile-360-dark.png`](docs/evidence/elms-40/elms-40-mobile-360-dark.png)
- Mobile `360×800` HITL Offer Drawer: [`docs/evidence/elms-40/elms-40-mobile-360-hitl-drawer.png`](docs/evidence/elms-40/elms-40-mobile-360-hitl-drawer.png)

## Reference & Local Setup

- [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md)
- [API Documentation](docs/API_DOCUMENTATION.md)
- [Deployment Guide](docs/DEPLOYMENT_GUIDE.md)
- [Developer Guide](docs/DEVELOPER_GUIDE.md)
- [License](LICENSE)
