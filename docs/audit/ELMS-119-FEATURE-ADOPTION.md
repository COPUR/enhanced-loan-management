# ELMS-119 — RULE-GATE-04 Feature-Adoption Gate & Release-Notes Diff

- **Card**: `ELMS-119` (Dispatch 12, ELMS-105 — Enhanced Loan Management Java 25 LTS & Spring Boot 4.2.1 Modernization)
- **Repository**: `COPUR/enhanced-loan-management` | **Java**: 25 LTS
- **UseCaseId**: `UC-ELMS-02` | **FeatureSetId**: `ELMS-FS-DEP-01` | **FeatureId**: `ELMS-F-DEP-06`
- **Gherkin**: `docs/features/lend/adm/18_enhanced_loan_dependency_upgrades.feature`
- **Locked Test**: `src/test/java/com/loanmanagement/governance/Elms119DepUpgradesLockedTest.java` (`chmod 444`, SHA-256 `75435e84d56335acec4e38b99e71f9fd48e4d2551853245fac9af51ea149d2bd`)

## Version Changes, Release-Notes Diff & Adoption Decision (`RULE-GATE-04`)

| Library / Runtime | From | To | Key Release-Notes Diff | Adoption / No-Adoption Record |
| --- | --- | --- | --- | --- |
| `Java Runtime / Toolchain` | `21` | `25 LTS` | Java 25 LTS (`sourceCompatibility`/`targetCompatibility`, digest-pinned `eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:...` runtime across all 5 Dockerfiles). | **Adopted**: Updated `build.gradle` and all 5 Dockerfiles (`owner` to update `.github/workflows/required-gates.yml` `java-version: '25'` — GitHub App lacks `workflows` scope). |
| `org.springframework.boot` | `3.4.3` | `4.2.1` | Spring Framework 7, Jackson 3, Jakarta EE 11, Java 25 LTS support. | **Adopted**: Upgraded `build.gradle` plugin to `4.2.1`. |
| `org.springframework.cloud:spring-cloud-starter-openfeign` | `4.1.4` | `5.1.0` | Spring Boot 4.2 / Spring Cloud 2025.1 compatibility. | **No-adoption**: Existing OpenFeign clients preserved. |
| `Gradle Wrapper` | `8.14.2` | `9.9.4` | Java 25 LTS build runtime support. | **Adopted**: Updated `gradle/wrapper/gradle-wrapper.properties` to `gradle-9.9.4`. |
| `org.testcontainers:*` | `1.20.5` | `2.0.5` | Java 25 / Docker API compatibility. | **No-adoption**: Existing Testcontainers usage preserved. |
| `io.cucumber:*` | `7.20.1` | `8.1.0` | JUnit Platform 6 / Java 25 alignment. | **No-adoption**: Existing Cucumber suites preserved. |
| `org.springdoc:springdoc-openapi-*` | `2.6.0` | `3.3.1` | Spring Boot 4 / OpenAPI 3.1 alignment. | **No-adoption**: Existing OpenAPI annotations preserved. |
| `io.github.resilience4j:*` | `2.2.0` | `2.4.0` | Java 25 / Spring Boot 4 compatibility. | **No-adoption**: Existing Resilience4j config preserved. |
| `org.springframework.ai:spring-ai-starter-model-openai` | `1.0.0-M5` (`-openai-spring-boot-starter`, `-core`, `-spring-boot-autoconfigure`) | `1.0.0` (Maven Central GA) | Replaced 404 milestone artifacts with Maven Central GA `org.springframework.ai:spring-ai-starter-model-openai:1.0.0` (verified via `./gradlew :dependencies --configuration compileClasspath`) and removed `repo.spring.io/milestone`. | **Adopted**: Eliminated pre-release milestone dependency. |
| `JaCoCo` | `0.8.12` | `0.8.14` | Java 25 (class file major version 69) bytecode instrumentation support. | **Adopted**: Upgraded `jacoco.toolVersion` across root and all 5 testable modules. |

## Workflow Note (`.github/workflows/required-gates.yml`)

GitHub App credentials do not hold the `workflows` permission to push edits to `.github/workflows/required-gates.yml`. `owner` should apply the 4-line Java 25 LTS update at lines `30`, `100`, `394`, and `469` (`java-version: '21'` -> `java-version: '25'`).
