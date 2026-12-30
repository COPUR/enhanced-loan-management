# ELMS-117 — Enhanced Loan Management Golden Principles v4.0 Audit Scorecard

- **Card**: `ELMS-117` (Dispatch 10 — Read-Only Audit)
- **Repository**: `COPUR/enhanced-loan-management` | **Baseline `main` SHA**: `d8f511d`
- **UseCaseId**: `UC-ELMS-05` | **FeatureSetId**: `ELMS-FS-GP-01` | **FeatureId**: `ELMS-F-GP-09`
- **Gherkin**: `docs/features/lend/adm/16_enhanced_loan_gp_audit.feature`
- **WorkflowIdPattern**: `/lend/enhanced-loan-gp/golden-principles-conformance/mvp-1/enh-loan-gp-audit/v01/audit-scorecard`
- **Scope Guard**: Read-only audit; zero production or test code modified.
- **Gate Status**: **RED** (open `BLOCKER` findings present).

## 1. Executive Summary & Severity Counts

| Severity | Count | Summary |
| --- | ---: | --- |
| **BLOCKER** | 3 | `GP-01` Java 21 across build/CI/Dockerfiles (Dispatch 12); `RULE-DB-09` `ddl-auto: update/create-drop`; `RULE-DB-12` missing `@Version` & outbox |
| **CRITICAL** | 4 | `GP-12` unpinned mutable Docker tags; `RULE-DB-13` missing `open-in-view: false`; `GP-11` cleartext `localhost` OIDC fallback; `RULE-BIAN-01` missing transactional outbox boundary |
| **STANDARD** | 2 | `GP-18` stray 0-byte `riterRepository.java` & legacy root folders; `GP-22` Java 21 perf properties naming / client resilience wiring |
| **TOTAL** | **9** | Grouped into Fix Areas 1..3 + Dispatch 12 |

## 2. Detailed Findings Scorecard (`[SEVERITY][RULE-ID] file:line`)

### Dispatch 12 (Separated) — Java 25 LTS & Dependency Modernization
- `[BLOCKER][GP-01]` `build.gradle:16-17,198-199`, `.github/workflows/required-gates.yml:30,100,394,469`, `Dockerfile:8,42,234`, `Dockerfile.customer-service:7,46`, `Dockerfile.loan-service:7,47`, `Dockerfile.party-service:7,46`, `Dockerfile.payment-service:7,46` — Targets Java 21 (`JavaVersion.VERSION_21`, `java-version: '21'`, `eclipse-temurin:21-jre-alpine`) instead of Java 25 LTS.

### Fix Area 1 — Database Schema Safety, Locking, OSIV & BIAN Outbox
- `[BLOCKER][RULE-DB-09]` `src/main/resources/application-enterprise-minimal.yml:22` (`ddl-auto: update`), `src/main/resources/application-docker.yml:23` (`ddl-auto: create-drop`), `src/main/resources/application-simple.yml:22` (`ddl-auto: create-drop`) — Unsafe schema auto-mutation in runtime profiles.
- `[BLOCKER][RULE-DB-12]` `src/main/java` — Zero `@Version` optimistic locking annotations and zero `FOR UPDATE SKIP LOCKED` queries found across aggregates.
- `[CRITICAL][RULE-DB-13]` `src/main/resources/application*.yml` — `spring.jpa.open-in-view: false` is not explicitly configured.
- `[CRITICAL][RULE-BIAN-01]` `src/main/java` — No transactional outbox relay found for cross-domain BIAN event publication.

### Fix Area 2 — OIDC Fail-Closed Config & Container Digest Pinning
- `[CRITICAL][GP-12]` `Dockerfile:8,42,234`, `Dockerfile.customer-service:7,46`, `Dockerfile.loan-service:7,47`, `Dockerfile.party-service:7,46`, `Dockerfile.payment-service:7,46` — Mutable base image tags without `@sha256:` digests (coordinate with Dispatch 12 Java 25 LTS JRE digest).
- `[CRITICAL][GP-11]` `src/main/resources/application-enterprise-minimal.yml:48-49,63` — Cleartext `http://localhost:8091` fallback for OIDC `issuer-uri` and `jwk-set-uri` instead of fail-closed externalized configuration.

### Fix Area 3 — Repository Hygiene & HTTP Resilience Naming
- `[STANDARD][GP-18]` `riterRepository.java:1` (0-byte stray file), `build-simple.gradle:1`, `simple-test`, `standalone-test`, `tdd-test`, `temp-src`, `archive`, `bankwide` — Legacy/stray root artifacts.
- `[STANDARD][GP-22]` `src/main/resources/application-java21-performance.properties:87-159` — Externalized timeouts exist in YAML/properties, but profile naming references Java 21 and outbound client circuit-breaker wiring needs verification.

## 3. Positive Controls Verified on `d8f511d`
- **Non-Root Containers**: All 5 Dockerfiles already run as non-root `USER banking`.
- **UAT & FAPI2-DPoP Schema Validation**: `application-uat.yml:25` and `application-fapi2-dpop.yml:37` enforce `ddl-auto: validate`.
- **Secret Hygiene**: Embedded Istio root CA key & Kibana credentials removed (`3450988`); `.gitignore` hardened (`02ffac8`).
- **Monetary Types**: No `double`/`float` monetary fields found in core domain entities.
