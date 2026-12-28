ARG JAVA_BUILD_IMAGE=maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237
ARG JAVA_RUNTIME_IMAGE=eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

FROM ${JAVA_BUILD_IMAGE} AS build
WORKDIR /workspace
COPY contracts /workspace/contracts
COPY services/ontogate-api/pom.xml /workspace/services/ontogate-api/pom.xml
COPY services/ontogate-api/src /workspace/services/ontogate-api/src
WORKDIR /workspace/services/ontogate-api
RUN --mount=type=cache,target=/root/.m2 mvn --batch-mode --no-transfer-progress -DskipTests package \
  && mkdir -p /workspace/extracted \
  && cd /workspace/extracted \
  && jar -xf /workspace/services/ontogate-api/target/ontogate-api-1.0.1.jar

FROM ${JAVA_RUNTIME_IMAGE} AS runtime
RUN if command -v apk >/dev/null 2>&1; then \
      apk add --no-cache fontconfig ttf-dejavu \
      && addgroup -S -g 10001 ontogate \
      && adduser -S -u 10001 -G ontogate ontogate; \
    else \
      (groupadd -g 10001 ontogate 2>/dev/null || true) \
      && (useradd -u 10001 -g 10001 -m -s /usr/sbin/nologin ontogate 2>/dev/null || true); \
    fi \
  && mkdir -p /app/classes /app/lib /app/probe/io/ontogate/ontology/support /data/rdf /data/releases \
  && chown -R 10001:10001 /app /data \
  && chmod -R 750 /app /data

COPY --from=build --chown=10001:10001 /workspace/extracted/BOOT-INF/classes /app/classes
COPY --from=build --chown=10001:10001 /workspace/extracted/BOOT-INF/lib /app/lib
COPY --from=build --chown=10001:10001 /workspace/services/ontogate-api/target/classes/io/ontogate/ontology/support/HealthProbe.class /app/probe/io/ontogate/ontology/support/HealthProbe.class

WORKDIR /app
USER 10001:10001
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -Xms256m -Xmx1536m"
ENV JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=/tmp -Dfile.encoding=UTF-8"
EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=6 \
  CMD ["java", "-Xms16m", "-Xmx32m", "-cp", "/app/probe", "io.ontogate.ontology.support.HealthProbe", "http://127.0.0.1:8080/api/v1/health/ready"]

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -cp '/app/classes:/app/lib/*' io.ontogate.ontology.PlatformApiApplication"]
