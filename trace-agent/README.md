# trace-agent

Finds the root cause of a failed request from its Dynatrace trace ID. It works with any system, and this folder builds on its own.

```sh
docker build -t trace-agent trace-agent
```

It needs `BACKSTAGE_URL`, `BACKSTAGE_TOKEN` and `ANTHROPIC_API_KEY`. It reads Dynatrace and GitHub through Backstage, or directly with `DT_APPS_URL` and `DT_QUERY_TOKEN`, and `GITHUB_TOKEN`. `SYSTEM_DESCRIPTION`, `GITHUB_REPO`, `SOURCE_COMMIT` and `SOURCE_PATH` are optional.

`template/` is the Backstage template that sets it up for another team.
`template/skeleton/README.md` explains every setting, and `template/skeleton/openapi.yaml` every endpoint.
