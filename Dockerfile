FROM maven:3.9.11-eclipse-temurin-21 AS build
ARG MODULE
WORKDIR /src
COPY pom.xml ./
COPY common ./common
COPY api-service ./api-service
COPY worker-service ./worker-service
RUN mvn -B -ntp -pl "${MODULE}" -am package -DskipTests \
    && cp "${MODULE}/target/${MODULE}-0.1.0-SNAPSHOT.jar" /app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app.jar /app/app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
