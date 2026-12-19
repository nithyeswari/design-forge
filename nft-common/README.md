# nft-common

The code the NFT services share: the database stores, the k6 runner, Kubernetes, Dynatrace and GitHub
clients, guardrails, and the AI usage ledger. It is a library, not a service.

`Services` builds these pieces from environment variables. `AgentClient` is how one service calls another.
