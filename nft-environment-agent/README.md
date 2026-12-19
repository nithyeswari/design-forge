# nft-environment-agent

Answers questions about the test environment and proposes bookings.

It takes bookings; `nft-runner` opens them and starts booked tests.

```sh
# From the repository root
docker build -f nft-environment-agent/Dockerfile -t nft-environment-agent .
```

`openapi.yaml` lists its endpoints, and `k8s/agent.yaml` has its settings and permissions.
It is written for the dt-payments system: see the main README.
