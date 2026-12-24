# Multi-target Dockerfile for QuotaFlow microservices.
# Backend services (no frontend build overhead):
#   docker build --target backend --build-arg MODULE=quotaflow-billing-service -t quotaflow-billing-service:local .
# Gateway (includes compiled React + TypeScript console):
#   docker build --target gateway -t quotaflow-gateway:local .
FROM node:22-alpine AS frontend-builder
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-21 AS maven-base
WORKDIR /workspace

COPY pom.xml .
COPY quotaflow-common/pom.xml quotaflow-common/pom.xml
COPY quotaflow-tenant-service/pom.xml quotaflow-tenant-service/pom.xml
COPY quotaflow-billing-service/pom.xml quotaflow-billing-service/pom.xml
COPY quotaflow-ledger-service/pom.xml quotaflow-ledger-service/pom.xml
COPY quotaflow-gateway/pom.xml quotaflow-gateway/pom.xml
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline || true

COPY quotaflow-common/src quotaflow-common/src
COPY quotaflow-tenant-service/src quotaflow-tenant-service/src
COPY quotaflow-billing-service/src quotaflow-billing-service/src
COPY quotaflow-ledger-service/src quotaflow-ledger-service/src
COPY quotaflow-gateway/src quotaflow-gateway/src

FROM maven-base AS backend-builder
ARG MODULE
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests -pl "${MODULE}" -am package && \
    cp "${MODULE}"/target/"${MODULE}"-*.jar /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS backend
WORKDIR /app
RUN addgroup -S quotaflow && adduser -S quotaflow -G quotaflow
COPY --from=backend-builder /workspace/app.jar /app/app.jar
USER quotaflow
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]

FROM maven-base AS gateway-builder
RUN rm -rf quotaflow-gateway/src/main/resources/static
COPY --from=frontend-builder /workspace/quotaflow-gateway/src/main/resources/static quotaflow-gateway/src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests -pl quotaflow-gateway -am package && \
    cp quotaflow-gateway/target/quotaflow-gateway-*.jar /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS gateway
WORKDIR /app
RUN addgroup -S quotaflow && adduser -S quotaflow -G quotaflow
COPY --from=gateway-builder /workspace/app.jar /app/app.jar
USER quotaflow
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
