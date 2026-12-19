# Build from the repository root, because it needs nft-common: docker build -f nft-test-design-agent/Dockerfile -t nft-test-design-agent .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl nft-test-design-agent -am package dependency:copy-dependencies \
    -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/nft-test-design-agent/target/lib lib
COPY --from=build /src/nft-test-design-agent/target/nft-test-design-agent.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "com.example.nftagent.design.Main"]
