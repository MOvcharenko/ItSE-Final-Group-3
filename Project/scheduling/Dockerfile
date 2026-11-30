FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S scheduling && adduser -S -G scheduling scheduling
COPY --from=build /build/target/scheduling-*.jar /app/scheduling.jar
USER scheduling
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/scheduling.jar"]
