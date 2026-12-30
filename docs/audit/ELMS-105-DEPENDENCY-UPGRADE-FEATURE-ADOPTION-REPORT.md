# ELMS-105 — Release-Notes Diff Report, Feature-Adoption Gate & Independent Audit Record

## 1. Metadata & Traceability
- **Card**: `ELMS-105` (`TaskId: p8op5rcfxwzevd3eevept20z`)
- **Family**: `ELMS` / `LEND`
- **Repository**: `COPUR/enhanced-loan-management`
- **Branch**: `feat/elms_105-backlog` (base: `main` `98292aa4432cd9d67be06dd3550bdb4da95adf0f`)
- **UseCaseId**: `UC-ELMS-BACKLOG` (`UC-ELMS-03` — Dependency Upgrade, Java 25 LTS & Feature-Adoption Assessment for `enhanced-loan-management`)
- **FeatureSetId**: `ELMS-FS-BACKLOG` (`ELMS-FS-DEP-01` — ELMS Dependency Modernization & Feature-Adoption Gate)
- **FeatureId**: `ELMS-F-105` (`ELMS-F-DEP-02` — `enhanced-loan-management` Java 25 LTS, Dependency Upgrades, Release-Notes Diff Report & Adoption Evaluation)
- **Gherkin**: `src/test/resources/features/lend/adm/05_enhanced_loan_management_dependency_upgrades.feature` and `features/backlog/elms_105.feature`
- **COSMIC / ISO 19761 Size**: `8 CFP` (`FP1 Card intake and specification = 3 CFP`, `FP2 Change implementation and verification = 5 CFP`) | **Story Points (grooming/velocity-only)**: `3 SP`
- **Audience / Attribution**: `owner` and delivery roles only (strict anonymity; zero personal identifiers, zero secrets, zero local host paths).

---

## 2. Version-Bump Matrix & Staged Major Upgrade Path Decisions

| Component / Coordinate | Baseline (`main`) | Applied Target | Staged Major / Next Line Decision |
|---|---|---|---|
| **Java Runtime & Toolchain** | `Java 21` (`VERSION_21`, `java-version: '21'`, `--enable-preview`) | **`Java 25 LTS`** (`JavaLanguageVersion.of(25)`, `VERSION_25`, `java-version: '25'`) | Strictly Java 25 LTS enforced across all Gradle files, CI jobs, and Dockerfiles; Java 26 explicitly rejected (`JAVA_26_FORBIDDEN`). |
| **Spring Boot (`org.springframework.boot`)** | `3.4.3` (root `build.gradle`); `3.2.0` (`build-simple.gradle`, `gradle/builds/build-simple.gradle`); `3.3.6` (`gradle/builds/temp-build.gradle`, `gradle/builds/build-native.gradle`) | **`3.5.16`** (supersedes `3.4.13` within Spring Boot 3.x and delivers native Java 25 LTS bytecode/Spring 6.2.19 support across all build files) | **Spring Boot `4.2.1` (Spring Framework 7 / Jakarta EE 11 / Jackson 3 / Spring Cloud `2025.1.6`)** isolated and deferred to a dedicated major-migration backlog card per card breakdown rule ("keep major line jumps isolated if deferred"). |
| **Gradle Wrapper** | `8.14.2` (`gradle-wrapper.properties`); `8.11.1` (`gradle/builds/build-native.gradle`) | **`9.9.4`** (`gradle-9.9.4-bin.zip`) | Selected `9.9.4` over `8.14.9` because Gradle 9.x provides native Java 25 LTS launcher/daemon & toolchain support and matches official `gradle:9.9.4-jdk25-alpine` builder images (no official `gradle:8.14.9-jdk25-alpine` image exists on Docker Hub). Removed stale non-existent subproject includes (`bank-wide-services`, `loan-service`, `payment-service`) from `settings.gradle` that Gradle 9.0 rejects. |
| **Testcontainers (`org.testcontainers:*`)** | `1.20.5` (`lend-acceptance-tests/build.gradle`, `lending-runtime/build.gradle`) | **`1.21.4`** (`junit-jupiter`, `postgresql`, `kafka`) | **Testcontainers `2.0.5`** (`org.testcontainers:testcontainers-*` coordinate rename and removed 1.x deprecated container classes) isolated and deferred to a separate coordinate-migration card so existing `PostgreSQLContainer` / `ConfluentKafkaContainer` regression suites remain 100% intact without test edits. |
| **Spring Cloud OpenFeign** | `4.1.4` (`build.gradle`); `4.1.0` (`build-simple.gradle`) | **`4.3.3`** (Spring Cloud `2025.0.3` train matching Spring Boot `3.5.16`) | `spring-cloud-starter-openfeign` `5.x` (Spring Cloud `2025.1.6` / `2026.0.1`) deferred alongside Spring Boot `4.2.1`. |
| **Java 25 Bytecode Tooling (JaCoCo, Lombok, ArchUnit)** | JaCoCo `0.8.12` / `0.8.11`; Lombok `1.18.36` (Boot BOM) / `1.18.34`; ArchUnit `1.4.1` | **JaCoCo `0.8.15`**, **Lombok `1.18.48`**, **ArchUnit `1.5.1`** | Required for classfile major version `69` (Java 25 LTS) instrumentation, annotation processing, and hexagonal architecture scanning. |
| **Docker Runtime & Builder Images (18 Dockerfiles)** | `eclipse-temurin:21-*-alpine` (mostly unpinned), deprecated `openjdk:21-jdk-alpine` / `openjdk:21-jdk-slim` / `openjdk:21-jre-alpine`, `gradle:8.11.1-jdk21-alpine`, `gcr.io/distroless/java21-debian12:nonroot` | **`eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89`**, **`eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78`**, **`gradle:9.9.4-jdk25-alpine@sha256:bf1f517ebda2ef27d44bb3aeb3d052524a2a11a5ffc3cba532c8b088f889580e`**, **`gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca`** | All 18 Dockerfiles migrated off deprecated `openjdk:*` and Java 21 tags; 100% of external `FROM` stages pinned by multi-arch OCI `@sha256:` index digest. Note: Google Distroless publishes Java 25 LTS on `debian13` (`gcr.io/distroless/java25-debian13:nonroot`), replacing `java21-debian12:nonroot` in `docker/environments/Dockerfile.uat`. |

---

## 3. Release-Notes Diff Report (`old -> new`, Checked Against Repository Usage)

### 3.1 Java Runtime & Toolchain (`Java 21 -> Java 25 LTS`)
- **Breaking Changes and Changed Defaults**:
  - **JEP 486 (Permanently Disable the Security Manager)**: Passing `-Djava.security.manager=default` aborts JVM startup with a fatal error in Java 24/25. **Repository usage**: `used` in `gradle/java21-features.gradle` (lines 42, 119, 249, 280) -> **remediated** in `gradle/java21-features.gradle` by removing `-Djava.security.manager=default` while preserving crypto, JMX-disabled, and codebase-only security properties; `not used` in `lending-runtime`, `loan-marketplace`, `merchant-bnpl`, `lending-dashboard`, or `lend-acceptance-tests`.
  - **JEP 491 (Synchronize Virtual Threads without Pinning)** & removal of Java 21 `--enable-preview` requirement for finalized features: `--enable-preview` ties classfiles to minor preview bytecode (`69.65535`) and triggers `-Xlint:preview` errors under `-Werror`. **Repository usage**: `used` in `build.gradle`, `gradle/java21-features.gradle`, `docker/Dockerfile.minimal`, `docker/Dockerfile.java21`, and `docker/environments/Dockerfile.uat-standalone` -> **remediated** by compiling standard Java 25 LTS classfiles without `--enable-preview`.
  - **Classfile version `69` (Java 25)**: Older ASM/JaCoCo (`0.8.12`), Lombok (`1.18.36`), and ArchUnit (`1.4.1`) fail or warn on version `69` bytecode. **Repository usage**: `used` in `build.gradle`, `lending-runtime/build.gradle`, `loan-marketplace/build.gradle`, `merchant-bnpl/build.gradle`, `lending-dashboard/build.gradle`, and `lend-acceptance-tests/build.gradle` -> **remediated** via JaCoCo `0.8.15`, Lombok `1.18.48`, and ArchUnit `1.5.1`.
- **Deprecations**:
  - `javax.security.auth.Subject.getSubject(AccessControlContext)` and legacy `sun.misc.Unsafe` memory-access methods (JEP 498) deprecated for removal. **Repository usage**: `not used` across `loan-marketplace/src`, `merchant-bnpl/src`, `lending-dashboard/src`, `lending-runtime/src`, `lend-acceptance-tests/src`, and `src/main/java`.
- **Removed APIs**:
  - String Templates (`STR."..."` preview in JDK 21/22, withdrawn in JDK 23+), 32-bit x86 port (JEP 503), and `SecurityManager` activation. **Repository usage**: `not used` in any `.java` source file (`0` occurrences of `StringTemplate` or `System.setSecurityManager` in `src/`, `lending-runtime/`, `loan-marketplace/`, `merchant-bnpl/`, `lending-dashboard/`, `lend-acceptance-tests/`).
- **New Features**:
  - **JEP 491**: Virtual threads no longer pin carrier threads inside `synchronized` blocks (`used` passively via virtual thread executor/scheduler settings in `gradle/java21-features.gradle` and runtime concurrency locks in `lending-runtime`).
  - **JEP 506 (Scoped Values)**, **JEP 513 (Flexible Constructor Bodies)**, **JEP 511 (Module Import Declarations)**, **JEP 505 (Structured Concurrency preview)**, **JEP 519 (Compact Object Headers)**: **Repository usage**: `not used` directly in domain source yet (evaluated in Section 4).

### 3.2 Spring Boot (`3.4.3 / 3.3.6 / 3.2.0 -> 3.5.16`)
- **Breaking Changes and Changed Defaults**:
  - **Spring Security 6.5 (`Spring Boot 3.5.16`) `BearerTokenAuthenticationFilter.isDPoPBoundAccessToken` RFC 9449 rejection**: Spring Security `6.5.x` added native DPoP detection to `BearerTokenAuthenticationFilter`, automatically rejecting any JWT carrying a `cnf.jkt` confirmation claim with `401 Invalid bearer token` so Bearer authentication cannot accept DPoP-bound tokens. Because `loan-marketplace` previously delegated JWT decoding to `oauth2ResourceServer().jwt()` (`BearerTokenAuthenticationFilter`) before running `DpopProofValidationFilter`, DPoP-bound tokens (`DPoP <jwt>` and `Bearer <jwt>` + `DPoP` header) were rejected before reaching `DpopProofValidationFilter`. **Repository usage**: `used` in `loan-marketplace/src/main/java/com/loanmanagement/marketplace/infrastructure/adapter/in/web/security/{LoanMarketplaceSecurityConfig,DpopProofValidationFilter}.java` -> **remediated** by decoding JWTs and validating FAPI 2.0 DPoP proofs (`typ`, asymmetric `alg`, `htm`, `htu`, `iat`, `ath`, `cnf.jkt`, single-use `jti`) directly inside `DpopProofValidationFilter` (matching `merchant-bnpl` and `lending-dashboard`), with zero edits to any existing test.
  - Stricter boolean/configuration property binding (`spring.profiles.include` and actuator endpoint exposure validation), SSL bundle reload semantics, and OpenTelemetry/Micrometer tag normalization in Spring Boot 3.5 (`Spring Framework 6.2.19`). **Repository usage**: `not used` in a breaking manner; verified across `lending-runtime/src/main/resources/application.yml` and `lend-acceptance-tests/src/test/resources/application-acceptance.yml`.
  - Managed transitive upgrades to `Spring Framework 6.2.19`, `Spring Security 6.5.x`, `ByteBuddy 1.17.8`, and `Mockito 5.17+` (Java 25 compatible). **Repository usage**: `used` across all 5 active modules (`loan-marketplace`, `merchant-bnpl`, `lending-dashboard`, `lending-runtime`, `lend-acceptance-tests`).
- **Deprecations**:
  - `@MockBean` / `@SpyBean` in `org.springframework.boot.test.mock.mockito` deprecated in favor of `@MockitoBean` / `@MockitoSpyBean` (`org.springframework.test.context.bean.override.mockito`). **Repository usage**: `not used` in active 5-module suite (`loan-marketplace`, `merchant-bnpl`, `lending-dashboard`, `lending-runtime`, `lend-acceptance-tests` use constructor-injected fakes/stores and real Testcontainers).
- **Removed APIs**:
  - Legacy Spring Boot 3.2/3.3 deprecated actuator/metrics properties removed in 3.5. **Repository usage**: `not used` in `lending-runtime/src/main/resources/application.yml`.
- **New Features**:
  - Built-in **Structured Logging** (`logging.structured.format.console=ecs|logstash|gelf`), `@ServletComponentScan` / SSL bundle improvements for Redis/Kafka, and task-decorator virtual-thread auto-wiring. **Repository usage**: `not used` yet (evaluated in Section 4).

### 3.3 Gradle Wrapper (`8.14.2 / 8.11.1 -> 9.9.4`)
- **Breaking Changes and Changed Defaults**:
  - **Fail on missing `include` project directories**: Gradle 9.0 turns missing subproject directories in `settings.gradle` from a deprecation warning into a hard configuration error. **Repository usage**: `used` in `settings.gradle` (`bank-wide-services`, `loan-service`, `payment-service` had no directories in the repo) -> **remediated** in `settings.gradle` by keeping only existing project directories (`shared-kernel`, `loan-marketplace`, `merchant-bnpl`, `lending-dashboard`, `lending-runtime`, `lend-acceptance-tests`).
  - **Configuration cache & Groovy DSL assignment hygiene**: Space-assignment `url 'https://...'` in `repositories { maven { ... } }` deprecated for Gradle 10; `project.buildDir` deprecated in favor of `layout.buildDirectory`. **Repository usage**: `used` in `build.gradle` (lines 30, 188) and `gradle/java21-features.gradle` -> **remediated** using `url = uri(...)` and `tasks.register` with `layout.buildDirectory`.
- **Deprecations**:
  - Eager `task foo { ... }` registration syntax deprecated in favor of `tasks.register('foo')`. **Repository usage**: `used` in `gradle/java21-features.gradle` -> **remediated**.
- **Removed APIs**:
  - Legacy Gradle 7/8 deprecated `Convention` APIs and pre-Java-17 daemon execution removed in Gradle 9. **Repository usage**: `not used` in active module scripts.
- **New Features**:
  - Native Java 25 LTS launcher/daemon & toolchain auto-detection, faster configuration-cache serialization. **Repository usage**: `used` in `gradle/wrapper/gradle-wrapper.properties`, `build.gradle`, and `.github/workflows/required-gates.yml`.

### 3.4 Testcontainers (`1.20.5 -> 1.21.4`)
- **Breaking Changes and Changed Defaults**:
  - Docker API version negotiation updated for newer Docker Engine / Lima / BuildKit daemons (`1.44+`) and Ryuk `0.12.0+` container reaper hardening. **Repository usage**: `used` in `lend-acceptance-tests/build.gradle`, `lend-acceptance-tests/src/test/java/com/loanmanagement/acceptance/support/TestcontainersStack.java`, `lending-runtime/build.gradle`, and `lending-runtime/src/test/java/com/loanmanagement/runtime/regression/LendRegressionContainers.java`.
- **Deprecations**:
  - Legacy `org.testcontainers.containers.KafkaContainer` remains deprecated in favor of `org.testcontainers.kafka.ConfluentKafkaContainer` / `KafkaContainer` in `org.testcontainers:kafka`. **Repository usage**: `not used` (both `TestcontainersStack.java` and `LendRegressionContainers.java` already use `org.testcontainers.kafka.ConfluentKafkaContainer`).
- **Removed APIs**:
  - None between `1.20.5` and `1.21.4` (`not used`). (Coordinate rename `org.testcontainers:testcontainers-*` occurs in `2.0.x`, which is staged separately.)
- **New Features**:
  - Improved Docker Desktop / rootless / multi-arch container startup diagnostics and model-runner module support. **Repository usage**: `used` (container startup & Docker API compatibility in `lending-runtime` PostgreSQL 17 RLS & Redis suites and `lend-acceptance-tests`).

### 3.5 Spring Cloud OpenFeign (`4.1.4 / 4.1.0 -> 4.3.3`, Spring Cloud `2025.0.3` train)
- **Breaking Changes and Changed Defaults**:
  - Aligned with Spring Boot `3.5.x` / Spring Framework `6.2.x` `RequestMapping` parser and Jakarta EE 10 types. **Repository usage**: `used` as a declared dependency in `build.gradle` (lines 51, 232), `build-simple.gradle` (line 37), and `@EnableFeignClients` annotations in `src/main/java/com/loanmanagement/{Loan,Payment,Customer}ServiceApplication.java`; `not used` in `lending-runtime`, `loan-marketplace`, `merchant-bnpl`, `lending-dashboard`, or `lend-acceptance-tests` (which use domain ports and `HttpClient` / WireMock adapters).
- **Deprecations**:
  - Legacy Apache HttpClient 4 / OkHttp Feign clients deprecated in favor of `HttpClient5` / JDK `HttpClient`. **Repository usage**: `not used`.
- **Removed APIs**:
  - Spring Cloud `4.0` deprecated request options constructors removed. **Repository usage**: `not used` (`0` `@FeignClient` interfaces in active modules).
- **New Features**:
  - Micrometer Observation capability auto-configuration and Spring Boot 3.5 `ClientHttpRequestFactory` alignment. **Repository usage**: `not used` in active runtime modules (evaluated in Section 4).

### 3.6 Docker Base & Builder Images (18 Dockerfiles -> Java 25 LTS Digest-Pinned)
- **Breaking Changes and Changed Defaults**:
  - `openjdk:21-*` images are officially deprecated on Docker Hub and receive no Java 25 LTS builds; `eclipse-temurin:25-*-alpine` uses Alpine 3.23/musl and JDK 25 (`--enable-preview` and SecurityManager flags removed); `gcr.io/distroless/java25-debian13:nonroot` moves from Debian 12 (`bookworm`) to Debian 13 (`trixie`). **Repository usage**: `used` across all 18 Dockerfiles (`Dockerfile`, `Dockerfile.customer-service`, `Dockerfile.loan-service`, `Dockerfile.party-service`, `Dockerfile.payment-service`, `deploy/lend-deliverable/Dockerfile`, `docker/Dockerfile.java21`, `docker/Dockerfile.minimal`, `docker/environments/Dockerfile.uat`, `docker/environments/Dockerfile.uat-simple`, `docker/environments/Dockerfile.uat-standalone`, `docker/services/Dockerfile.{customer,loan,party,payment}-service`, `docker/testing/Dockerfile.test-simple`, `docker/variants/Dockerfile.enhanced`, `docker/variants/Dockerfile.enhanced-v2`). Debian `apt-get`/`groupadd` commands in former `openjdk:21-jdk-slim` Dockerfiles were converted to Alpine `apk add --no-cache` and `addgroup`/`adduser`.
- **Deprecations**:
  - Unpinned floating image tags (`:21-jre-alpine`, `:nonroot`) violate Golden Principles `GP-12` and Twelve-Factor II. **Repository usage**: `used` in 17 of 18 Dockerfiles -> **remediated** with `@sha256:` digests on every external `FROM`.
- **Removed APIs**:
  - `openjdk:21-*` tags and `gcr.io/distroless/java21-debian12:nonroot` retired from active Dockerfiles. **Repository usage**: `0` remaining occurrences verified by `DependencyUpgradeFeatureAdoptionLockedTest`.
- **New Features**:
  - Smaller Java 25 LTS Alpine JRE layers, JEP 491 unpinned virtual threads in container runtimes, and deterministic immutable `@sha256:` supply-chain provenance (`used` in all 18 Dockerfiles).

---

## 4. Adoption Follow-Ups and Justified No-Adoption Record

Every new feature introduced by the upgraded dependencies has been evaluated against `enhanced-loan-management` domain journeys and architecture:

### 4.1 Adopted Immediately in `ELMS-105`
1. **Java 25 LTS Standard Toolchain & JEP 491 Virtual-Thread Unpinning (`UC-ELMS-03` / `ELMS-FS-DEP-01` / `ELMS-F-DEP-02`)**: Adopted across all Gradle builds, GitHub Actions (`required-gates.yml`), and all 18 digest-pinned Dockerfiles, eliminating `--enable-preview` fragility and JEP 486 `SecurityManager` startup failures.
2. **Deterministic Workspace Upgrade & Feature-Adoption Gate (`DependencyUpgradeGateEvaluator`)**: Adopted in `lending-runtime` (`com.loanmanagement.runtime.governance.upgrades`) and wired to executable Cucumber acceptance scenarios (`05_enhanced_loan_management_dependency_upgrades.feature`) so any future regression to Java 21/26, deprecated `openjdk:*` images, unpinned Docker digests, or missing adoption records fails closed in CI.

### 4.2 Proposed Use-Case-Mapped Adoption Follow-Up Cards & Justified No-Adoption Record (Deferred / Not Adopted in `ELMS-105`)

| Feature / Upgrade Opportunity | Disposition | Rationale / Justified No-Adoption Record & Follow-Up Mapping |
|---|---|---|
| **Java 25 `ScopedValue` (JEP 506) for Tenant RLS Context (`LendTenantContext`)** | **Deferred — Follow-up Adoption Proposal** (`UC-ELMS-03` -> `ELMS-FS-DEP-01` -> `ELMS-F-DEP-03`, `lend/adm/06_java25_scoped_value_tenant_context.feature`) | `lending-runtime` currently propagates tenant context via `ThreadLocal` cleared in `Fapi2DpopDashboardFilter` `finally` blocks (locked by `GoldenPrinciplesAdditionsLockedTest`). Migrating `ThreadLocal` to `ScopedValue.where(...)` across servlet filter chains requires dedicated security review so `ELMS-132` fail-closed guarantees remain untouched during this dependency bump. |
| **Spring Boot 3.5 Native Structured Console Logging (`ecs` / `logstash` JSON)** | **No-Adoption Record (Justified Skip for `ELMS-105`)** | `lending-runtime` already emits twelve-factor stdout streams without file appenders, and audit events are persisted to SHA-256 hash-chained PostgreSQL 17 FORCE RLS tables + transactional outbox (`V182`..`V191`). Switching console format in a dependency upgrade PR risks breaking log-parsing expectations without functional gain. |
| **Spring Boot `4.2.1` + Spring Cloud `2025.1.6` Major Line Migration** | **Deferred — Staged Major Follow-Up Proposal** (`UC-ELMS-03` -> `ELMS-FS-DEP-01` -> `ELMS-F-DEP-04`, `lend/adm/07_spring_boot_4_2_major_migration.feature`) | Spring Boot 4.x upgrades to Spring Framework 7 / Jakarta EE 11 / Spring Security 7 and requires coordinated `springdoc-openapi` 3.x and Cucumber-Spring compatibility updates. Kept isolated from the 3.5.16 LTS baseline bump per `ELMS-105` card breakdown rule. |
| **Testcontainers `2.0.5` Coordinate Migration (`org.testcontainers:testcontainers-*`)** | **Deferred — Staged Major Follow-Up Proposal** (`UC-ELMS-03` -> `ELMS-FS-DEP-01` -> `ELMS-F-DEP-05`, `lend/adm/08_testcontainers_2_coordinate_migration.feature`) | Testcontainers `2.0.5` changes Maven coordinates and removes 1.x container shims across `TestcontainersStack.java` and 8 `*PostgresRlsAndEdgeTest` files. Kept isolated so `ELMS-105` modifies **zero** existing test files while bringing Testcontainers to latest 1.x (`1.21.4`). |
| **Spring Cloud OpenFeign `4.3.3` Micrometer Observation / Declarative `@HttpExchange` Migration** | **No-Adoption Record (Justified Skip for `ELMS-105`)** | Active runtime modules (`lending-runtime`, `loan-marketplace`, `merchant-bnpl`, `lending-dashboard`) do not use `@FeignClient` interfaces; outbound partner calls already run outside `@Transactional` boundaries through explicit domain gateway ports (`DisbursementDownstreamGateway`, `WireMockPartnerBankAdapter`). Version bumped in root `build.gradle` (`4.1.4 -> 4.3.3`) solely for dependency currency and CVE hygiene. |
| **Retiring Legacy Alternative Build Files (`build-simple.gradle`, `gradle/builds/*`)** | **Aligned in `ELMS-105`; Retirement Deferred** (`UC-ELMS-03` -> `ELMS-FS-DEP-01` -> `ELMS-F-DEP-06`, `lend/adm/09_retire_legacy_alternative_gradle_files.feature`) | All 4 alternative build files (`build-simple.gradle`, `gradle/builds/build-simple.gradle`, `gradle/builds/temp-build.gradle`, `gradle/builds/build-native.gradle`) were aligned to Java 25 LTS and Spring Boot `3.5.16` in `ELMS-105` (`ELMS-117` `GP-18` hygiene tracks full removal separately so no external doc reference breaks unexpectedly). |

---

## 5. Informational Limitations Recorded
- **Dependabot Alert Visibility (`HTTP 403`)**: The Linux VM GitHub App integration receives `HTTP 403 "Resource not accessible by integration"` when querying Dependabot alerts on `COPUR/enhanced-loan-management`. Per `ELMS-105` instructions, this visibility gap is recorded as an informational limitation and no GitHub repository settings or permissions were modified.

---

## 6. Red-First Locked TDD, JaCoCo >= 85% & Twelve-Factor Compliance
- **Locked RED Test**: `lending-runtime/src/test/java/com/loanmanagement/runtime/governance/upgrades/DependencyUpgradeFeatureAdoptionLockedTest.java` (`chmod 444`, SHA-256 `7827398e31bef67a87d5335b20fa7eb86a8283c7f7b9946208e6e112f9017c1c`, untouched since RED commit `8daa89497834bd66a84d5b78cc024f5e7adfc95a`).
- **RED Evidence**: `:lending-runtime:compileTestJava` failed RED at commit `8daa89497834bd66a84d5b78cc024f5e7adfc95a` with `24` compilation errors (exit code `1`).
- **Test Integrity**: `0` existing tests deleted, skipped, ignored, or weakened; all locked `.eval.sha256`, `mvp3.eval.sha256`, `mvp4.eval.sha256`, and prior `*LockedTest.java` files preserved byte-identical.

| Twelve-Factor Check | Status | Evidence |
|---|---|---|
| I. Codebase | PASS | Single repository `COPUR/enhanced-loan-management`, branch `feat/elms_105-backlog` from `main` |
| II. Dependencies | PASS | Explicit Gradle 9.9.4 wrapper, Spring Boot 3.5.16, Testcontainers 1.21.4, OpenFeign 4.3.3, and `@sha256:` digests across all 18 Dockerfiles |
| III. Config | PASS | Zero hardcoded hosts/ports/secrets introduced; `DependencyUpgradeGateEvaluator` is pure path-parameterized |
| IV. Backing services | PASS | PostgreSQL 17, Redis, Kafka, and WireMock backing services unchanged and externalized via env/properties |
| V. Build, release, run | PASS | Multi-stage Dockerfiles build immutable artifacts with Java 25 LTS and run on digest-pinned JRE/distroless images |
| VI. Processes | PASS | `DependencyUpgradeGateEvaluator` is stateless, side-effect-free, and deterministic |
| VII. Port binding | PASS | Runtime port binding (`PORT=8080`) in `deploy/lend-deliverable/Dockerfile` and `lending-runtime` preserved |
| VIII. Concurrency | PASS | Java 25 LTS JEP 491 unpinned virtual threads enabled without legacy SecurityManager flags |
| IX. Disposability | PASS | Fast startup and `dumb-init` / `exec java` signal forwarding preserved in runtime Dockerfiles |
| X. Dev/prod parity | PASS | Local VM, GitHub Actions (`required-gates.yml`), and all 18 Dockerfiles unified on Java 25 LTS |
| XI. Logs | PASS | No file log writers added in active modules; stdout/stderr streaming preserved |
| XII. Admin processes | PASS | Upgrade & adoption gate runs deterministically via JUnit 5 and Cucumber acceptance suites |
