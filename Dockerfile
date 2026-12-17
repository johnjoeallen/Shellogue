# Build stage: compile and package the Spring Boot jar
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

# Runtime stage. Ignition deploys on 8080 (also passed as $PORT, which application.properties reads).
FROM eclipse-temurin:25-jre
WORKDIR /app
# The version Ignition gives the build as a build arg: a release's tag without the v (1.2.3), main-<sha> for a dev deploy, pr-<n> for a
# preview.
ARG VERSION=
ENV APP_VERSION=$VERSION
# The commit, so a preview (whose version is always pr-<n>) still changes with every push.
ARG GIT_SHA=
ENV APP_GIT_SHA=$GIT_SHA
COPY --from=build /build/target/app.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
