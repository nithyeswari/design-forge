# nft-change-agent

Works out how tests and stubs must change for a new version, and opens a pull request.

Regression tests go through `nft-runner` (`RUNNER_URL`), after a person approves the pull request. Set `CHANGE_AGENT_ENABLED=false` to switch it off.

```sh
# From the repository root
docker build -f nft-change-agent/Dockerfile -t nft-change-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
