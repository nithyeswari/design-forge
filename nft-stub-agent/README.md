# nft-stub-agent

Drafts WireMock stub rules from a component's code, for a person to approve.

Approved rules go to the cluster, and to a pull request when GitHub is set up.

```sh
# From the repository root
docker build -f nft-stub-agent/Dockerfile -t nft-stub-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
