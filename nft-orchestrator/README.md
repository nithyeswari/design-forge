# nft-orchestrator

Coordinates load-test planning, environment, analysis and release decisions in a chat.

It calls `nft-test-design-agent` (`DESIGN_URL`) and `nft-compare-agent` (`COMPARE_URL`).

```sh
# From the repository root
docker build -f nft-orchestrator/Dockerfile -t nft-orchestrator .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
