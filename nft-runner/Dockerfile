# Build from the repository root, because it needs nft-common: docker build -f nft-runner/Dockerfile -t nft-runner .
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl nft-runner -am package dependency:copy-dependencies \
    -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/nft-runner/target/lib lib
COPY --from=build /src/nft-runner/target/nft-runner.jar app.jar
USER 1000
EXPOSE 8080
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "com.example.nftagent.evidence.Main"]
