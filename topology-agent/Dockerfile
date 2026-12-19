FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN --mount=type=cache,target=/root/.m2 mvn -q -B package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/lib lib
COPY --from=build /src/target/topology-agent.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "com.example.topologyagent.Main"]
