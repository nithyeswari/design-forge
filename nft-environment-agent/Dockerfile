# Build from the repository root, because it needs nft-common: docker build -f nft-environment-agent/Dockerfile -t nft-environment-agent .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl nft-environment-agent -am package dependency:copy-dependencies \
    -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/nft-environment-agent/target/lib lib
COPY --from=build /src/nft-environment-agent/target/nft-environment-agent.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "com.example.nftagent.environment.Main"]
