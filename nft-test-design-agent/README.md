# nft-test-design-agent

Designs load-test plans and workload models from real traffic.

Running a design goes through `nft-runner` (`RUNNER_URL`).

```sh
# From the repository root
docker build -f nft-test-design-agent/Dockerfile -t nft-test-design-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
