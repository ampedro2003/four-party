# The API for Compose (M1). Build context: this directory. Tests run in CI, not here.
FROM eclipse-temurin:25-jdk-alpine AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp -q dependency:go-offline
COPY src src
RUN ./mvnw -B -ntp -q package -DskipTests -Dspotless.check.skip=true \
    && cp target/*-api-*.jar app.jar

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=build /src/app.jar app.jar
USER 1000
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "/app/app.jar"]
