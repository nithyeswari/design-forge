# ${{ values.name }}

Finds the root cause of a failed request from its Dynatrace trace ID, using spans, logs and, if set, the source code.

## Before you start

- Your services send traces and logs to Dynatrace, with the trace ID on each log record (`trace_id`).
- Your platform team has added `backstage/app-config.agents.yaml` from design-forge to Backstage, and given you the agents' token.
- An Anthropic API key. Each question is a paid call.

## Deploy

1. Create the secret. Keys never go in this repository or in Backstage.

   ```sh
   kubectl -n ${{ values.namespace }} create secret generic ${{ values.name }}-secrets \
     --from-literal=ANTHROPIC_API_KEY="$ANTHROPIC_API_KEY" \
     --from-literal=BACKSTAGE_TOKEN="$BACKSTAGE_TOKEN"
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
curl -s localhost:8080/ask -H 'Content-Type: application/json' -d '{"question": "Why did trace <trace ID> fail?"}'
```

The agent has no sign-in of its own. Do not expose it outside the cluster without one.
`openapi.yaml` lists every endpoint.

## Optional settings

Add these to `env` in `k8s/agent.yaml`.

| Setting | Purpose | Default |
|---|---|---|
| `CLAUDE_MODEL` | The Claude model | `claude-opus-5-5` |
| `DT_APPS_URL`, `DT_QUERY_TOKEN` | Read Dynatrace directly, not through Backstage | Not set |
| `GITHUB_TOKEN` | Read GitHub directly, not through Backstage | Not set |
| `GITHUB_API_URL` | GitHub Enterprise Server, such as `https://github.example.com/api/v3` | `https://api.github.com` |
| `DT_LOOKBACK_HOURS` | How far back to look for a trace | `72` |
| `SOURCE_PATH` | Only read code under this path, such as `src/` | The whole repository |
