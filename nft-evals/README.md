# nft-evals

Checks the guardrails and grades the Change and Test Design agents on fixed scenarios.

It uses the code of the Change and Test Design agents directly, so it grades what is in this repository.

```sh
# From the repository root
docker build -f nft-evals/Dockerfile -t nft-evals .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
