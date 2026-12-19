# design-forge

AI agents for root cause, failure testing, load testing and security testing. Each folder is one project with its own
image, API definition and Backstage entry.

| Project | What it does | Works with |
|---|---|---|
| [`trace-agent`](trace-agent) | Finds the root cause of a failed request from its Dynatrace trace ID | Any system |
| [`topology-agent`](topology-agent) | Shows the real state of a system and injects faults in it | Any system |
| [`pentest-agent`](pentest-agent) | Tests the web services you allow for security weaknesses, with harmless requests only | Any system |
| [`nft-runner`](nft-runner) | Runs the k6 load tests, opens bookings and keeps evidence of each run. It makes no AI calls | dt-payments |
| [`nft-analysis-agent`](nft-analysis-agent) | Finds the bottleneck and root cause of a load-test run and explains the release decision | dt-payments |
| [`nft-compare-agent`](nft-compare-agent) | Explains the difference between two load-test runs | dt-payments |
| [`nft-test-design-agent`](nft-test-design-agent) | Designs load-test plans and workload models from real traffic | dt-payments |
| [`nft-environment-agent`](nft-environment-agent) | Answers questions about the test environment and proposes bookings | dt-payments |
| [`nft-stub-agent`](nft-stub-agent) | Drafts WireMock stub rules from a component's code, for a person to approve | dt-payments |
| [`nft-change-agent`](nft-change-agent) | Works out how tests and stubs must change for a new version, and opens a pull request | dt-payments |
| [`nft-evals`](nft-evals) | Checks the guardrails and grades the Change and Test Design agents on fixed scenarios | dt-payments |
| [`nft-orchestrator`](nft-orchestrator) | Coordinates load-test planning, environment, analysis and release decisions in a chat | dt-payments |
| [`nft-gateway`](nft-gateway) | One address for the NFT services | dt-payments |
| [`nft-common`](nft-common) | Library the NFT services share | |

The NFT projects are separate services, but their prompts, checks, stubs and k6 script are still written
for the dt-payments system. They share its Postgres database.

```
client --> nft-gateway --> the NFT services --> Postgres (shared state)
                           nft-orchestrator --> nft-test-design-agent, nft-compare-agent
                           nft-test-design-agent, nft-change-agent --> nft-runner --> k6 Jobs
                           nft-runner --> Postgres --> nft-analysis-agent
```

## Pick what you want

You do not need every project. Each agent is its own image, and they find each other by address when
they run together. Every agent also needs an Anthropic API key; `nft-runner` does not.

| Project | Needs | Does more with |
|---|---|---|
| `trace-agent` | Traces and logs in Dynatrace | GitHub source |
| `topology-agent` | Kubernetes, Chaos Mesh | GitHub source |
| `pentest-agent` | A list of addresses you are authorized to test | The target's OpenAPI definition; a test account |
| `nft-runner` | Postgres, `topology-agent` | Dynatrace for logs; GitHub to save evidence |
| `nft-analysis-agent` | Postgres, `nft-runner` | Dynatrace, for slow operations and error logs |
| `nft-compare-agent` | Postgres, `nft-runner` | Dynatrace, for slow operations and error logs |
| `nft-test-design-agent` | Postgres | `nft-runner`, to run a design |
| `nft-environment-agent` | Postgres | `nft-runner`, to open bookings and start booked tests |
| `nft-stub-agent` | Postgres, `topology-agent`, GitHub source | Nothing more |
| `nft-change-agent` | Postgres, `topology-agent`, `nft-runner`, GitHub source and pull requests | Nothing more |
| `nft-evals` | Postgres, `topology-agent`, GitHub source | Nothing more |
| `nft-orchestrator` | Postgres, `topology-agent` | `nft-test-design-agent`, `nft-compare-agent`, `nft-runner`: without one, the chat says that part is not available |

Good starting sets:

- **Root cause only:** `trace-agent`
- **Failure testing only:** `topology-agent`
- **Security checks only:** `pentest-agent`
- **Load tests with a verdict:** `topology-agent`, `nft-runner`, `nft-analysis-agent`
- **Everything, in a chat:** all of them

For the NFT services, delete the lines you do not want in `kustomization.yaml`. The gateway answers 502
for a service that is not there, and the rest keep working.

## Build

You need Docker, or Java 21 and Maven.

```sh
mvn package                                            # everything, with tests
docker build -t trace-agent trace-agent                # trace, topology and pen test agents build on their own
docker build -f nft-runner/Dockerfile -t nft-runner .  # NFT services build from the root
```

## Where the agents get their data

They read through plugins Backstage already has, so each agent needs one address and one token.

| Data | Backstage plugin | Instead, directly |
|---|---|---|
| Traces and logs | Proxy, to Dynatrace Grail | `DT_APPS_URL`, `DT_QUERY_TOKEN` |
| Source code | Proxy, to GitHub | `GITHUB_TOKEN` |
| Components and what calls what | Catalog | `CATALOG_FILE` |
| Live pods, faults, test Jobs | None: the Kubernetes API, with a small Role for each agent | |
| Test runs, designs, bookings | None: the dt-payments Postgres | |

- Kubernetes stays direct on purpose. Going through the Kubernetes plugin would mean giving Backstage permission to change workloads.
- The Dynatrace plugins cannot run the agents' queries: the community one uses the classic API, and the official one
  documents only prepared queries. You can install either next to the agents to show Dynatrace data on catalog pages.
- Opening pull requests always needs `GITHUB_TOKEN`, because the proxy is read-only.

## Publish to Backstage

Merge `backstage/app-config.agents.yaml` into your Backstage configuration. It registers the agents and
templates, sets up the two proxy endpoints, and creates the agents' token.

- The owner is `payments-team`. Create that group in your catalog, or replace the name.
- The templates create a trace, topology or pen test agent for another system. They need the
  `@backstage/plugin-scaffolder-backend-module-github` module, and the three images in a registry those teams can reach.

## Deploy the NFT services

They need the dt-payments system, its Postgres, `topology-agent` and the `dt-payments-env` secret in the same namespace.

1. In `kustomization.yaml`, set the registry, `GITHUB_REPO` and `SOURCE_COMMIT`.
2. Remove the services you do not want from `kustomization.yaml`, then build and push the images of the rest.
3. Stop the old service first. Two runners on one database would both act on the same tests:

   ```sh
   kubectl -n dt-payments scale deployment nft-agent --replicas=0
   ```

4. Deploy, then point `payment-service` at the gateway:

   ```sh
   kubectl apply -k .
   kubectl -n dt-payments set env deployment/payment-service NFT_URL=http://nft-gateway:8080
   ```

To go back, delete the new services, scale `nft-agent` to 1 and remove `NFT_URL`.

None of these services has its own sign-in. Keep them inside the cluster.

## Licence

[Apache 2.0](LICENSE)
