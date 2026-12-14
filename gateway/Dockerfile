# Arbiter gateway image. Build from the repository root (the build packages
# ../ledger/migrations for Flyway):
#   docker build -f gateway/Dockerfile -t arbiter-gateway .

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY gateway/pom.xml gateway/pom.xml
RUN mvn -f gateway/pom.xml -B -q dependency:go-offline
COPY gateway/src gateway/src
COPY ledger/migrations ledger/migrations
RUN mvn -f gateway/pom.xml -B -q package -DskipTests \
    && cp gateway/target/gateway-*.jar /src/app.jar

FROM eclipse-temurin:21-jre
RUN groupadd --system arbiter && useradd --system --gid arbiter --home-dir /app arbiter \
    && apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/app.jar /app/app.jar
USER arbiter
EXPOSE 8080 9090
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
    CMD curl -fsS http://127.0.0.1:9090/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
