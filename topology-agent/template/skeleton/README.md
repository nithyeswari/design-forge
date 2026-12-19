# ${{ values.name }}

Shows the real state of your workloads, and stops, slows or stresses them when asked.

**It changes live workloads. Use it in test environments only.**

## Before you start

- Chaos Mesh is installed and covers this namespace. The agent reads its experiments, so it does not work without it.
- Each workload has the pod label `app` set to its name, and a Service with the same name if its callers will be delayed.
- An Anthropic API key. Each plain-language instruction is a paid call; the other endpoints are not.{%- if values.githubRepo %}
- The agents' Backstage token from your platform team, to read ${{ values.githubRepo }} through Backstage.{%- endif %}

## Deploy

1. Create the secret. Keys never go in this repository or in Backstage.

   ```sh
   kubectl -n ${{ values.namespace }} create secret generic ${{ values.name }}-secrets \
     --from-literal=ANTHROPIC_API_KEY="$ANTHROPIC_API_KEY"{%- if values.githubRepo %} \
     --from-literal=BACKSTAGE_TOKEN="$BACKSTAGE_TOKEN"
{%- endif %}
   ```

2. Deploy.

   ```sh
   kubectl apply -f k8s/agent.yaml
   kubectl -n ${{ values.namespace }} rollout status deployment/${{ values.name }}
   ```

## Use

Only pods labelled `${{ values.name }}-client: "true"` can call the agent. To try it from your machine:

```sh
kubectl -n ${{ values.namespace }} port-forward svc/${{ values.name }} 8080
curl -s localhost:8080/topology
curl -s localhost:8080/instruct -H 'Content-Type: application/json' -d '{"instruction": "What is running?"}'
```

The agent has no sign-in of its own. Do not expose it outside the cluster without one.
`openapi.yaml` lists every endpoint.

## Optional settings

Add these to `env` in `k8s/agent.yaml`.

| Setting | Purpose | Default |
|---|---|---|
| `CLAUDE_MODEL` | The Claude model | `claude-opus-5-5` |
| `GITHUB_TOKEN` | Read GitHub directly, not through Backstage | Not set |
| `GITHUB_API_URL` | GitHub Enterprise Server, such as `https://github.example.com/api/v3` | `https://api.github.com` |
| `APP_LABEL` | The pod label that names a workload | `app` |

The workloads are in the `${{ values.name }}-catalog` ConfigMap. To add one, add it there and to the Role.
Stopping a workload scales it to 0. Restoring it scales it to `dt-payments/replicas`.

### Use the graph from the Backstage catalog

Set `BACKSTAGE_SYSTEM` to your catalog system's name, and the agent reads its components and `dependsOn`
links when it starts. It needs `BACKSTAGE_TOKEN` in the secret. Mark each workload it may change:

```yaml
metadata:
  annotations:
    dt-payments/failure-target: orders          # a short name for it
    dt-payments/workload: deployment/orders     # or statefulset/...
    dt-payments/replicas: "3"
```

The Role in `k8s/agent.yaml` still decides what it can really change, so a catalog edit alone cannot widen its reach.
