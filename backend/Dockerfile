# syntax=docker/dockerfile:1
#
# Stage 1 - build: Maven + JDK 17 compiles the sources and repackages the
# executable "fat jar" (spring-boot-maven-plugin). Tests are skipped here:
# unit/integration tests need Testcontainers (Docker) and run in CI (Phase 11).
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# Copy pom.xml first so the dependency layer is cached until the POM changes.
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q -Dmaven.test.skip=true package

# Stage 2 - runtime: JRE-only Alpine image running as a non-root user.
FROM eclipse-temurin:17-jre-alpine AS runtime

# Unprivileged account (fixed uid) - the container needs no root permissions.
RUN addgroup -S app && adduser -S -G app -u 10001 -H app
WORKDIR /app

# --chown: the app user only needs read access to its own jar.
COPY --from=build --chown=app:app /build/target/ai-chatbot-backend-0.0.1-SNAPSHOT.jar /app/app.jar

USER app
EXPOSE 8080

# MaxRAMPercentage instead of a fixed -Xmx: the JVM sizes its heap from the
# container memory limit (docker --memory / ECS task memory).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
