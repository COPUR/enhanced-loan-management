# syntax=docker/dockerfile:1
FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS builder

WORKDIR /workspace
COPY gradlew gradlew.bat settings.gradle build.gradle ./
COPY gradle ./gradle
COPY shared-kernel/build.gradle ./shared-kernel/build.gradle
COPY lend-acceptance-tests/build.gradle ./lend-acceptance-tests/build.gradle
COPY loan-marketplace ./loan-marketplace
COPY merchant-bnpl ./merchant-bnpl
COPY lending-dashboard ./lending-dashboard
COPY ui/public ./ui/public
COPY lending-runtime ./lending-runtime

RUN chmod +x gradlew && ./gradlew --no-daemon :lending-runtime:bootJar

FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS runtime

RUN addgroup -S lend && adduser -S -G lend lend
WORKDIR /app
COPY --from=builder /workspace/lending-runtime/build/libs/*.jar /app/lend-runtime.jar
RUN chown -R lend:lend /app

USER lend:lend
ENV PORT=8080
EXPOSE 8080

HEALTHCHECK --interval=5s --timeout=3s --retries=20 \
  CMD wget -qO- "http://127.0.0.1:${PORT:-8080}/health" >/dev/null 2>&1 || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_TOOL_OPTIONS:-} -jar /app/lend-runtime.jar"]
