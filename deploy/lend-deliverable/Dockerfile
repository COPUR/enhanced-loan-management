# syntax=docker/dockerfile:1
FROM eclipse-temurin:21-jdk-alpine@sha256:c07bb82e004a166b5d3d63b84ad70e2e822f228505e2e0c0b8dfdc2890d22f13 AS builder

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

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70 AS runtime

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
