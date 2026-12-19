# topology-agent

Shows the real state of a system and injects faults in it. It works with any system, and this folder builds on its own.

```sh
docker build -t topology-agent topology-agent
```

It runs inside Kubernetes with Chaos Mesh, and needs `ANTHROPIC_API_KEY` and the workloads it may act on: `BACKSTAGE_SYSTEM` to read them from the Backstage catalog, or `CATALOG_FILE`. **It changes live workloads: use it in test environments only.**

`template/` is the Backstage template that sets it up for another team.
`template/skeleton/README.md` explains every setting, and `template/skeleton/openapi.yaml` every endpoint.
