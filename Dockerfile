# Multi-stage Dockerfile for any QuotaFlow microservice module.
# Builds the React + TypeScript console first, then packages the target Java module.
# Build example:
#   docker build --build-arg MODULE=quotaflow-gateway -t quotaflow-gateway:local .
FROM node:22-alpine AS frontend-builder
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9.11-eclipse-temurin-21 AS builder
ARG MODULE
WORKDIR /workspace

COPY pom.xml .
COPY quotaflow-common/pom.xml quotaflow-common/pom.xml
COPY quotaflow-tenant-service/pom.xml quotaflow-tenant-service/pom.xml
COPY quotaflow-billing-service/pom.xml quotaflow-billing-service/pom.xml
COPY quotaflow-ledger-service/pom.xml quotaflow-ledger-service/pom.xml
COPY quotaflow-gateway/pom.xml quotaflow-gateway/pom.xml
COPY quotaflow-common/src quotaflow-common/src
COPY quotaflow-tenant-service/src quotaflow-tenant-service/src
COPY quotaflow-billing-service/src quotaflow-billing-service/src
COPY quotaflow-ledger-service/src quotaflow-ledger-service/src
COPY quotaflow-gateway/src quotaflow-gateway/src
COPY --from=frontend-builder /workspace/quotaflow-gateway/src/main/resources/static quotaflow-gateway/src/main/resources/static

RUN mvn -B -DskipTests -pl "${MODULE}" -am package && \
    cp "${MODULE}"/target/"${MODULE}"-*.jar /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S quotaflow && adduser -S quotaflow -G quotaflow
COPY --from=builder /workspace/app.jar /app/app.jar
USER quotaflow
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
