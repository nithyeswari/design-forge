# nft-runner

Runs the k6 load tests, opens bookings and keeps evidence of each run. It makes no AI calls.

It is the only service that starts k6 Jobs. Never run two copies, or alongside the old `nft-agent`, on one database.

```sh
# From the repository root
docker build -f nft-runner/Dockerfile -t nft-runner .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
