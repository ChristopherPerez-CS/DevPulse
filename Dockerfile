# syntax=docker/dockerfile:1

# Build stage: compile and package the Spring Boot jar (tests run in CI, not here).
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests

# Runtime stage: a JRE only, running as a non-root user.
FROM eclipse-temurin:17-jre
RUN useradd --system --no-create-home app
USER app
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
