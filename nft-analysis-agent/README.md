# nft-analysis-agent

Finds the bottleneck and root cause of a load-test run and explains the release decision.

It watches Postgres for runs that `nft-runner` has finished, so there is nothing to connect.

```sh
# From the repository root
docker build -f nft-analysis-agent/Dockerfile -t nft-analysis-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
