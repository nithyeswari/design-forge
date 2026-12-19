# nft-compare-agent

Explains the difference between two load-test runs.

It keeps answers in memory, so asking again is free until it restarts.

```sh
# From the repository root
docker build -f nft-compare-agent/Dockerfile -t nft-compare-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
