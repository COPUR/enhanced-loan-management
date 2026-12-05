# Enhanced Loan Management System (`svc-ln-loan-marketplace`)

Enterprise Core Banking Loan Lifecycle and Multi-Lender Instant Cash Loan Marketplace (`LN-05` / `LN-06`) for the FinTechBankX `LEND` domain family, delivering Hexagonal DDD isolation, scatter-gather partner-bank offer aggregation, 15-day pre-limit expiry, HITL acceptance gates, family-local wallet disbursement + compensation saga, and contract-first OpenAPI 3.1 / AsyncAPI 3.0 interfaces.

## 1. Point of View and value pitch

- **Point of view:** This repository hosts the Lending & Payments (`LEND`, `elms-lending`) Core Banking loan origination, servicing, and multi-lender instant cash loan marketplace (`LN-05/06`) bounded context. It operates strictly inside Family 3 (`LEND`) with zero runtime or event dependency on external bounded contexts such as Open Finance.
- **Business value:** Enables verified retail borrowers and mandate-governed digital shopping assistants to fan out instant cash loan quotes across partner banks, compare transparent BSMV/KKDF/APR offers within a 15-day pre-limit window, confirm credit through an explicit Human-in-the-Loop (HITL) approval gate, and receive instant disbursement directly into their family-local e-money wallet (with automatic return-of-funds compensation if wallet credit fails).
- **Product value:** Partner channels and checkout journeys consume idempotent REST endpoints, deterministic Turkish tax breakdowns, ranked partner-bank offers, automatic 15-day expiry enforcement, and W3C `traceparent` + CloudEvents outbox traceability without cross-context database coupling.

## 2. Exposed services and contracts

The table below reflects [`api-manifest.yaml`](api-manifest.yaml) (`svc-ln-loan-marketplace`).

| Service | Interface (REST / event / MCP) | Version | Exposure (public / partner / internal) | Spec (Swagger / OpenAPI / AsyncAPI / MCP) | ASP catalog |
|---|---|---|---|---|---|
| `enterprise-banking-api` | REST (`OpenAPI 3.0.3`) | `2.1.0` | `internal` | [`src/main/resources/openapi/enterprise-banking-api.yaml`](src/main/resources/openapi/enterprise-banking-api.yaml) | `lend-enterprise-banking` (ASP sync pending `PLT-76`) |
| `loan-marketplace` | REST (`OpenAPI 3.1`) | `1.0.0` | `internal` | [`api/openapi/loan-marketplace-v1.yaml`](api/openapi/loan-marketplace-v1.yaml) | `lend-loan-marketplace` (ASP sync pending `PLT-76`) |
| `loan-marketplace-events` | Event (`AsyncAPI 3.0`) | `1.0.0` | `internal` | [`api/asyncapi/loan-marketplace-v1.yaml`](api/asyncapi/loan-marketplace-v1.yaml) | `lend-loan-marketplace-events` (ASP sync pending `PLT-76`) |

## 3. ASP registration (Api-Souq-Plus)

- **Manifest:** [`api-manifest.yaml`](api-manifest.yaml) (canonical in-repo service manifest).
- **Last registered:** Pending centralized `PLT-76` GitHub App rollout — OpenAPI 3.1, AsyncAPI 3.0, and `api-manifest.yaml` are staged in-repo; no bulk push to `COPUR/Api-Souq-Plus` is performed from this PR.
- **How it stays current:** Once `PLT-76` automation is active for `LEND`, pushes to `main` and release tags synchronize `api-manifest.yaml` and OpenAPI/AsyncAPI specs idempotently into `COPUR/Api-Souq-Plus`.

## 4. Architecture Vision (BDAT)

- **Vision last reviewed:** `2026-12-05 Europe/Istanbul` — Business: `business-architect` (requested); Data: `data-architect` (requested); Application: `application-architect`; Technology: `technology-architect` (requested); Pipeline: `cicd-devsecops` (requested). Next review due `2027-03-05`.
- **ADRs and diagrams:** Detailed architecture documents live in [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md).

```mermaid
flowchart LR
    Borrower["Borrower / Agent (DPoP + FAPI + Mandate)"] -->|"REST + Idempotency-Key + Consent"| Ctrl["LoanMarketplaceController"]
    Ctrl -->|"Orchestrates"| Svc["LoanMarketplaceService"]
    Svc -->|"Scatter-Gather Fan-Out (Timeout-Bounded)"| Banks["PartnerBankAdapterPort (Garanti / Yapi Kredi / Isbank)"]
    Svc -->|"15-Day Pre-Limit & HITL Invariants"| Dom["LoanOfferSession & TurkishTaxBreakdown"]
    Svc -->|"Credit Disbursed Loan"| Wallet["FamilyWalletCreditPort (LEND-Local)"]
    Wallet -.->|"WalletCreditException -> Compensate"| Comp["returnDisbursedFunds + wallet.credit.failed.v1"]
    Svc -->|"Transactional CloudEvents Outbox"| Outbox["KafkaMarketplaceOutboxAdapter"]
    Outbox -->|"ce_id, ce_type, ce_specversion, traceparent, mandateid"| Kafka["Kafka Topics: evt.ln.* / evt.wallet.* / wallet.credit.failed.v1"]
```

### 4.1 Business (owner: business-architect)

- **Current state:** Supports `LN-05` (instant cash loan from partner banks credited to family-local wallet) and `LN-06` (multi-lender scatter-gather offer marketplace with per-bank rates, Turkish BSMV/KKDF/APR breakdown, ranking, and 15-day pre-limit auto-expiry), governed by explicit customer consent (`403` fail-closed), HITL human confirmation (`422`), and automatic return-to-lender compensation on wallet credit failure.
- **Target vision:** Full `LEND` digital business choreography (`LN-01..20`, `LN-J2`) connecting partner-bank underwriting, consumer-credit compliance disclosures, wallet credit, and amortisation scheduling inside one cohesive `LEND` domain family.
- **Gaps:** Production partner-bank OAuth/mTLS connectors, RDBMS Flyway tables for marketplace sessions/outbox, and scheduled cron sweep worker remain open for the production-adapter follow-up wave.

### 4.2 Data (owner: data-architect)

- **Current state:** Owns `LoanOfferSession` aggregate, `PartnerBankOffer`, `TurkishTaxBreakdown` (BSMV `15%` / KKDF `15%` basis points + integer minor units), and `LoanDisbursement` records. Zero PII is logged or emitted on AsyncAPI 3.0 CloudEvents (`evt.ln.offer.received.v1`, `evt.ln.offer.expired.v1`, `evt.ln.loan.disbursed.v1`, `evt.wallet.credited.v1`, `wallet.credit.failed.v1`, `evt.ln.loan.disbursement-compensated.v1`).
- **Target vision:** PostgreSQL persistence for marketplace sessions, lender quotes, and transactional outbox with schema-governed CloudEvents evolution and KVKK retention controls.
- **Gaps:** Persistent JPA/PostgreSQL repositories & Flyway DDL scripts for `loan-marketplace`, persistent `Idempotency-Key` storage (`MarketplaceIdempotencyPort`), and a true DB transactional outbox relay (replacing synchronous `kafkaTemplate.send()` inside `@Transactional`); legacy root `src/` still holds older uncompiled schema drafts.

### 4.3 Application (owner: application-architect)

- **Current state:** Clean Hexagonal subproject `loan-marketplace` enforcing ArchUnit boundaries (`domain` isolated from `application`/`infrastructure`/Spring; `application` isolated from `infrastructure`). API-first REST (`LoanMarketplaceController` with strongly typed `@Valid` records, zero `Map<String, Object>`), fail-closed Spring Security OAuth2 `DPoP` + `@PreAuthorize` scopes (`lend.marketplace.read`, `lend.marketplace.write`), UUID-validated `X-FAPI-Interaction-ID`, RFC 9457 `application/problem+json` (`LoanMarketplaceProblemAdvice`), Jackson CloudEvents serialization, non-rollback compensation/expiry `@Transactional` semantics with `Idempotency-Key` replay (`409` conflict / `422` compensated replay), mandate spend-cap/revocation enforcement (`403`), and `CompletableFuture` scatter-gather fan-out.
- **Target vision:** All legacy `src/` modules migrated into clean compilable Gradle subprojects with unified OpenAPI 3.1 contracts and consumer-driven tests.
- **Gaps:** Legacy root `src/` contains pre-existing uncompiled files outside `loan-marketplace`; `loan-marketplace` uses simulated bank/wallet/repository adapters pending live Kafka/PostgreSQL integration.

### 4.4 Technology (owner: technology-architect; cicd-devsecops for the pipeline)

- **Current state:** Java 21 toolchain, Gradle `8.14.2`, Spring Boot `3.4.3`, ArchUnit `1.4.1`, JaCoCo `0.8.12` enforcing `>= 85%` line coverage on `loan-marketplace`, compiler flags `-parameters -Werror`. Secrets are strictly environment/vault-driven (never hardcoded in `loan-marketplace`).
- **Target vision:** Clean root multi-module build, pinned up-to-date base container images resolving pre-existing compose/Dockerfile CVEs, and GitHub Actions Required Gates enforced across all modules.
- **Gaps:** Pre-existing root `Dockerfile*` / `docker-compose*.yml` images and legacy root `src/` files require separate remediation outside `ELMS-31`.

## 5. Domain position, rules, KPIs and compliance

- **Domain position:** `LEND` / `Core Banking Loan Marketplace` / `svc-ln-loan-marketplace`. Consumes partner-bank quotes via internal ACL (`PartnerBankAdapterPort`) and credits family-local wallets via `FamilyWalletCreditPort`; zero Open Finance runtime dependency.
- **Key business rules:**
  - `LN-05`: Instant cash loan disbursement emits `evt.ln.loan.disbursed.v1`, credits family-local wallet (`evt.wallet.credited.v1`), and on credit failure emits `wallet.credit.failed.v1` + executes return-to-lender compensation (`evt.ln.loan.disbursement-compensated.v1`).
  - `LN-06`: Scatter-gather queries partner banks in parallel only when `consentGranted == true`, computes BSMV/KKDF/APR breakdown, ranks lowest APR first, and enforces configurable 15-day pre-limit expiry emitting `LoanOfferReceived` / `LoanOfferExpired`.
  - `HITL` & Agent Safety (`LN-J2`): `humanApproved == true` is mandatory for disbursement (`422` fail-closed otherwise); `Idempotency-Key` (`409`), `X-Agent-Mandate-ID` spend caps & revocation (`403`), W3C `traceparent` + CloudEvents `1.0` headers enforced end-to-end.
- **KPIs:** Scatter-gather `p95 < 1500 ms` bounded fan-out, `100%` HITL & consent fail-closed enforcement, `100%` compensation execution on wallet credit failure, `>= 85%` JaCoCo line coverage on `loan-marketplace`.
- **Regulatory notes:** Surfaces Turkish consumer-credit BSMV/KKDF/APR/total repayment disclosures (`LN-18` calculation fields), KVKK/GDPR pseudonymous refs in events, and FAPI `X-FAPI-Interaction-ID` + `DPoP` contract controls; formal compliance sign-off open for regulatory gate.
- **Requirements:** Kaneo `ELMS-31` (`LN-05`, `LN-06`, parent epic `ELMS-36`).
- **Business-depth rating:** `3 / 5` (preliminary self-assessment) — awaiting `business-architect` & BDAT layer owner review on `2026-12-05`.

## Reference & Local Setup

- [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md)
- [API Documentation](docs/API_DOCUMENTATION.md)
- [Deployment Guide](docs/DEPLOYMENT_GUIDE.md)
- [Developer Guide](docs/DEVELOPER_GUIDE.md)
- [License](LICENSE)
