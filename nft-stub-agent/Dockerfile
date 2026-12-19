# Build from the repository root, because it needs nft-common: docker build -f nft-stub-agent/Dockerfile -t nft-stub-agent .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl nft-stub-agent -am package dependency:copy-dependencies \
    -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/nft-stub-agent/target/lib lib
COPY --from=build /src/nft-stub-agent/target/nft-stub-agent.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "com.example.nftagent.stubs.Main"]
