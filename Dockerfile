# syntax=docker/dockerfile:1

FROM node:22-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
# 依赖层：只复制 POM 并预先下载依赖。POM 不变时该层命中 GHA 缓存，
# 源码变更不会触发全量依赖下载，避免 Maven Central 限流导致构建失败。
COPY pom.xml ./
COPY prism-db-migrations/pom.xml ./prism-db-migrations/
COPY prism-test-support/pom.xml ./prism-test-support/
COPY prism-shared/pom.xml ./prism-shared/
COPY prism-protocol/pom.xml ./prism-protocol/
COPY prism-channel/pom.xml ./prism-channel/
COPY prism-routing/pom.xml ./prism-routing/
COPY prism-resilience/pom.xml ./prism-resilience/
COPY prism-subscription-oauth/pom.xml ./prism-subscription-oauth/
COPY prism-quota/pom.xml ./prism-quota/
COPY prism-pricing/pom.xml ./prism-pricing/
COPY prism-request-log/pom.xml ./prism-request-log/
COPY prism-admin/pom.xml ./prism-admin/
COPY prism-app/pom.xml ./prism-app/
RUN mvn -B -DskipTests -pl prism-app -am dependency:go-offline

# 源码层：只有源码变更时才重新编译。
COPY prism-db-migrations ./prism-db-migrations
COPY prism-test-support ./prism-test-support
COPY prism-shared ./prism-shared
COPY prism-protocol ./prism-protocol
COPY prism-channel ./prism-channel
COPY prism-routing ./prism-routing
COPY prism-resilience ./prism-resilience
COPY prism-subscription-oauth ./prism-subscription-oauth
COPY prism-quota ./prism-quota
COPY prism-pricing ./prism-pricing
COPY prism-request-log ./prism-request-log
COPY prism-admin ./prism-admin
COPY prism-app ./prism-app
RUN mvn -B -DskipTests -pl prism-app -am package

FROM eclipse-temurin:21-jre-noble
WORKDIR /app
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /app/prism-app/target/prism-llm-0.1.0-SNAPSHOT.jar app.jar
COPY --from=web /web/dist /app/web/dist
COPY scripts/antigravity_agy_admin.py scripts/antigravity_acp_pilot.py scripts/antigravity-acp-release.json /app/scripts/
RUN install -d -m 0700 /app/data/antigravity-agy
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
