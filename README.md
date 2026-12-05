# Enhanced Loan Management System (`svc-ln-merchant-bnpl`)

Enterprise Core Banking Merchant BNPL Limit and Instalment Collection service (`LN-08` / `LN-J3`) for the FinTechBankX `LEND` domain family, delivering Hexagonal DDD authority, deterministic minor-unit amortisation up to 12 instalments, due-date auto-collection over in-family saved card or family-local wallet rails, fail-closed FAPI 2.0 (`DPoP` + RBAC `@PreAuthorize`), and contract-first OpenAPI 3.1 / AsyncAPI 3.0 specifications.

## 1. Point of View and value pitch

- **Point of view:** This repository hosts the Lending & Payments (`LEND`, `elms-lending`) Merchant BNPL (`LN-08`) bounded context. It operates strictly inside Family 3 (`LEND`) with zero runtime or event dependency on external bounded contexts such as Open Finance.
- **Business value:** Enables checkout shoppers and mandate-governed digital assistants (`LN-J3`) to receive merchant-scoped BNPL credit limits, split checkout purchases cleanly over `2..12` monthly instalments with integer minor-unit precision, auto-collect on due date from saved card or family-local wallet rails, and release collected principal back to available credit immediately.
- **Product value:** Partner merchants and checkout platforms integrate via idempotent, FAPI 2.0 sender-constrained (`DPoP` + RBAC) REST endpoints with RFC 9457 `ProblemDetail` errors and CloudEvents `1.0` outbox auditability.

## 2. Exposed services and contracts

The table below reflects [`api-manifest.yaml`](api-manifest.yaml) (`svc-ln-merchant-bnpl`).

| Service | Interface (REST / event / MCP) | Version | Exposure (public / partner / internal) | Spec (Swagger / OpenAPI / AsyncAPI / MCP) | ASP catalog |
|---|---|---|---|---|---|
| `enterprise-banking-api` | REST (`OpenAPI 3.0.3`) | `2.1.0` | `internal` | [`src/main/resources/openapi/enterprise-banking-api.yaml`](src/main/resources/openapi/enterprise-banking-api.yaml) | `lend-enterprise-banking` (ASP sync pending `PLT-76`) |
| `merchant-bnpl` | REST (`OpenAPI 3.1`) | `1.0.0` | `internal` | [`api/openapi/merchant-bnpl-v1.yaml`](api/openapi/merchant-bnpl-v1.yaml) | `lend-merchant-bnpl` (ASP sync pending `PLT-76`) |
| `merchant-bnpl-events` | Event (`AsyncAPI 3.0`) | `1.0.0` | `internal` | [`api/asyncapi/merchant-bnpl-v1.yaml`](api/asyncapi/merchant-bnpl-v1.yaml) | `lend-merchant-bnpl-events` (ASP sync pending `PLT-76`) |

## 3. ASP registration (Api-Souq-Plus)

- **Manifest:** [`api-manifest.yaml`](api-manifest.yaml) (canonical in-repo service manifest).
- **Last registered:** Pending centralized `PLT-76` GitHub App rollout — OpenAPI 3.1, AsyncAPI 3.0, and `api-manifest.yaml` are staged in-repo; no push to `COPUR/Api-Souq-Plus` is performed from this PR.
- **How it stays current:** Once `PLT-76` automation is active for `LEND`, pushes to `main` and release tags synchronize `api-manifest.yaml` and OpenAPI/AsyncAPI specs idempotently into `COPUR/Api-Souq-Plus`.

## 4. Architecture Vision (BDAT)

- **Vision last reviewed:** `2026-12-05 Europe/Istanbul` — Business: `business-architect` (requested); Data: `data-architect` (requested); Application: `application-architect`; Technology: `technology-architect` (requested); Pipeline: `cicd-devsecops` (requested). Next review due `2027-03-05`.
- **ADRs and diagrams:** Detailed architecture documents live in [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md).

```mermaid
flowchart LR
    Checkout["Checkout / Agent Channel (DPoP + FAPI2 + RBAC)"] -->|"REST + Idempotency-Key + traceparent"| Filter["Fapi2DpopAuthenticationFilter + @PreAuthorize"]
    Filter -->|"Validated Scope & Headers"| Ctrl["BnplController"]
    Ctrl -->|"Orchestrates"| Svc["MerchantBnplService"]
    Svc -->|"Limit, Schedule (<=12), Utilization"| Dom["MerchantBnplLimit & BnplPurchase"]
    Svc -->|"Due-Date Auto-Collect (SAVED_CARD / FAMILY_WALLET)"| Fund["BnplFundingCollectionPort"]
    Svc -->|"Transactional CloudEvents 1.0 Outbox"| Outbox["KafkaBnplOutboxAdapter"]
    Outbox -->|"ce_id, ce_type, ce_specversion, traceparent, mandateid"| Kafka["Kafka Topics: evt.bnpl.*"]
```

### 4.1 Business (owner: business-architect)

- **Current state:** Supports `LN-08` merchant BNPL credit-limit assignment with explicit consent (`403 CONSENT_REQUIRED`), checkout purchase splitting across `2..12` monthly instalments (deterministic integer remainder allocation), due-date auto-collection via in-family `SAVED_CARD` or `FAMILY_WALLET`, available limit replenishment upon collection, and retry/failure tracking (`RETRY_PENDING` -> `FAILED`).
- **Target vision:** Full `LEND` embedded-finance BNPL lifecycle (`LN-08`, `LN-J3`) tied seamlessly with `LN-15` cashback/rewards and persistent ledger storage inside one cohesive `LEND` domain family.
- **Gaps:** Persistent PostgreSQL/Flyway repositories, scheduled due-date collection batch job, and live card-vault/wallet HTTP clients remain open for the production-adapter follow-up wave.

### 4.2 Data (owner: data-architect)

- **Current state:** Owns `MerchantBnplLimit`, `BnplPurchase`, and `BnplInstalment` schedules using integer minor-unit `long` amounts and ISO 4217 currency (zero floating-point arithmetic). Publishes schema-validated AsyncAPI 3.0 CloudEvents (`evt.bnpl.limit.assigned.v1`, `evt.bnpl.purchase.created.v1`, `evt.bnpl.instalment.collected.v1`, `evt.bnpl.instalment.failed.v1`) with pseudonymous identifiers (`KVKK`/`GDPR` minimization).
- **Target vision:** PostgreSQL relational ledger + outbox table with schema-registry-governed CloudEvents evolution and automated data retention.
- **Gaps:** Flyway DDL migrations, persistent JPA adapters (`bnpl_idempotency_keys` 24h TTL store and post-commit `bnpl_outbox_messages` relay) for `merchant-bnpl` remain open for the production-adapter follow-up wave (legacy root `src/` still contains older uncompiled drafts).

### 4.3 Application (owner: application-architect)

- **Current state:** Clean Hexagonal Gradle module `merchant-bnpl` enforcing ArchUnit boundaries (`domain` isolated from `application`/`infrastructure`/Spring; `application` isolated from `infrastructure`). Enforces fail-closed `Fapi2DpopAuthenticationFilter` (`Authorization` + `DPoP` -> `401`, `X-FAPI-Interaction-ID` + `traceparent` -> `400`), Spring Security `@EnableMethodSecurity` + `@PreAuthorize` scope checks (`403`), typed controller records (zero `Map<String, Object>`), RFC 9457 `ProblemDetail` (`BnplProblemAdvice`), and strict AsyncAPI JSON schema conformance tests.
- **Target vision:** Full migration of legacy root `src/` services into modular Gradle subprojects with unified OpenAPI 3.1 / AsyncAPI 3.0 contract gates.
- **Gaps:** Legacy root `src/` contains pre-existing uncompiled files outside `merchant-bnpl`; `merchant-bnpl` uses simulated in-memory/in-family adapters pending live persistence and broker integration.

### 4.4 Technology (owner: technology-architect; cicd-devsecops for the pipeline)

- **Current state:** Java 21 toolchain, Gradle `8.14.2`, Spring Boot `3.4.3`, Spring Security `6`, ArchUnit `1.4.1`, JaCoCo `0.8.12` enforcing `>= 85%` line coverage on `merchant-bnpl`, compiler flags `-parameters -Xlint:unchecked -Xlint:deprecation` globally (`-Werror` enforced on `merchant-bnpl`). Secrets are strictly environment/vault-driven (never hardcoded in `merchant-bnpl`).
- **Target vision:** Clean root multi-module build, patched pinned container images, and automated GitHub Actions Required Gates across all modules.
- **Gaps:** Pre-existing root `Dockerfile*` / `docker-compose*.yml` CVE findings and legacy root `src/` compilation errors remain separate remediation work outside `ELMS-32`.

## 5. Domain position, rules, KPIs and compliance

- **Domain position:** `LEND` / `Core Banking Merchant BNPL` / `svc-ln-merchant-bnpl`. Collects due instalments strictly via internal `BnplFundingCollectionPort` (`SAVED_CARD`, `FAMILY_WALLET`); zero Open Finance runtime dependency.
- **Key business rules:**
  - `LN-08`: Checkout BNPL purchases support `2..12` instalments (`maxInstalments <= 12` configurable cap), deterministic minor-unit remainder distribution, due-date auto-collection, and limit utilization release on collection.
  - `LN-J3`: Explicit consent (`403`), FAPI 2.0 `Authorization` + `DPoP` (`401`), RBAC `@PreAuthorize` scopes (`403`), `X-FAPI-Interaction-ID` + `traceparent` (`400`), `Idempotency-Key` 24h replay/`409`, and `X-Agent-Mandate-ID` spend-cap/revocation enforcement (`403`).
- **KPIs:** `100%` integer minor-unit schedule reconciliation (`sum == principal`), `100%` fail-closed FAPI2/RBAC/consent enforcement, `100%` AsyncAPI outbox schema conformance, `>= 85%` JaCoCo line coverage on `merchant-bnpl`.
- **Regulatory notes:** Built for `KVKK`/`GDPR` data minimization, `FAPI 2.0` + `DPoP` sender-constrained tokens, and `RFC 9457` problem responses; formal compliance sign-off remains subject to regulatory gate.
- **Requirements:** Kaneo `ELMS-32` (`LN-08`, parent epic `ELMS-36`).
- **Business-depth rating:** `3 / 5` (preliminary self-assessment) — awaiting `business-architect` & BDAT layer owner review on `2026-12-05`.

## Reference & Local Setup

- [Architecture Overview](docs/ARCHITECTURE_OVERVIEW.md)
- [API Documentation](docs/API_DOCUMENTATION.md)
- [Deployment Guide](docs/DEPLOYMENT_GUIDE.md)
- [Developer Guide](docs/DEVELOPER_GUIDE.md)
- [License](LICENSE)
