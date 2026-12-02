# Distributed Rate Limiter & API Gateway

A Spring Boot API gateway that authenticates requests, rate-limits them across several nodes using Redis,
and proxies them to downstream services.

## Summary

- **Authentication:** RS256 JWT or API key.
- **Rate limiting:** per user, API key or IP, with rules per endpoint and tier.
- **Algorithms:** token bucket, sliding window log, leaky bucket (queue).
- **Modes:** `STRICT` (exact across nodes, Redis + Lua) or `LOCAL_SYNC` (token bucket only; nodes borrow tokens
  in batches, so far fewer Redis calls, but not exact).
- **Live configuration:** rules and API keys are managed through an admin API and reach running gateways
  without a restart.
- **Resilience:** a circuit breaker, and a per-rule choice of what happens when Redis fails (allow, refuse, or
  limit locally).
- **Observability:** Prometheus metrics and a Grafana dashboard.

Built with Java 21, Spring Boot, Redis, PostgreSQL, nginx, Prometheus, Grafana and Docker Compose.

**Status:** the main features are built. Load tests are not done yet, so the design's load and latency targets
are not verified. The Compose setup is for one machine and development only, not production.

## Architecture

```mermaid
flowchart LR
    client([Client]) -->|":8080"| nginx["nginx<br/>load balancer"]
    nginx --> gateway["Gateway × 3<br/>auth, rate limit, proxy"]
    gateway --> mocks["Mock services<br/>image × 2, text × 1"]

    gateway <-->|"limits, rules, API keys"| redis[("Redis")]

    admin([Admin]) -->|":8090"| policy["Policy service<br/>admin API"]
    policy --> postgres[("PostgreSQL")]
    policy -->|publishes rules and keys| redis

    prometheus["Prometheus<br/>:9090"] -->|scrapes metrics| gateway
    grafana["Grafana<br/>:3001"] --> prometheus
```

Each request passes through the gateway in this order:

```mermaid
flowchart LR
    a["Request checks"] --> b["Rate limit<br/>by IP"] --> c["Authenticate"] --> d["Rate limit<br/>by user / key"] --> e["Proxy"]
```

| Module | Purpose |
|---|---|
| `gateway` | Authentication, rate limiting, proxy |
| `policy-service` | Admin API for rules and API keys, backed by PostgreSQL |
| `rules-core` | Rule model, validation and matching, shared by the two above |
| `mock-service` | Stand-in for downstream services |

## How to run

You need Docker, and a JDK (11 or newer) to create the development login key. The commands are for a bash shell
(Git Bash on Windows).

**1. Set up and start**

```bash
cp .env.example .env              # then fill in the three secrets
java tools/DevToken.java keys     # once: creates the development key for login tokens
docker compose up --build --detach --wait
```

**2. Create an API key and call the API**

```bash
curl -H "X-Admin-Token: <POLICY_ADMIN_TOKEN from .env>" -H 'Content-Type: application/json' \
  http://localhost:8090/admin/api-keys -d '{"userId":"demo","tier":"free"}'

curl -i -H 'X-API-Key: <the key it printed>' http://localhost:8080/api/images/cat.png
```

Or call it with a login token (JWT):

```bash
TOKEN=$(java tools/DevToken.java token --user alice --tier pro)
curl -i -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/images/cat.png
```

**3. Stop**

```bash
docker compose down               # add -v to delete the database too
```

| Address | What |
|---|---|
| `http://localhost:8080` | API, through the load balancer |
| `http://localhost:8090` | Admin API |
| `http://localhost:9090` | Prometheus |
| `http://localhost:3001` | Grafana (user `admin`, password from `.env`) |

**Build and test** (Docker must be running):

```bash
./gradlew build
```

## More documentation

- [Details](docs/DETAILS.md): running without Compose or without a JDK, admin API, configuration, metrics,
  design decisions, measurements and known limitations.
- [Design document](Distributed%20Rate%20Limiter%20%26%20API%20Gateway%20Design%20Document.docx)
