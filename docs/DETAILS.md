# Distributed Rate Limiter & API Gateway: details

[Back to the README](../README.md). File paths and commands here are relative to the repository's root.

A Spring Boot API gateway that authenticates requests (RS256 JWT or API key), rate-limits them per
user / API key / IP with per-endpoint, per-tier rules, and proxies them to downstream services. Limits
can be exact across several gateway nodes (STRICT mode, Redis + Lua) or local to a node. Rules and API
keys are managed through a policy service and reach running gateways without a restart.

The full design is in `Distributed Rate Limiter & API Gateway Design Document.docx`. This file
records what is built, how to run it, and where the implementation departs from or adds to the design.

## Status

| Phase | Scope | State |
|---|---|---|
| **1 Foundation** | Gateway skeleton, mock services, RS256 + API-key auth, routing, in-memory token bucket behind `RateLimiter`, rule matching, 429 contract | **Done** |
| **2 STRICT mode** | Lettuce, Lua scripts for all three algorithms, exact limits across nodes, router, atomicity proof | **Done** (335 tests; live 3-node run passed) |
| **3 Rules** | Shared `rules-core`, PostgreSQL schema, admin API, publishing to Redis, gateways loading and following rules and API keys | **Done** (455 tests; live 3-gateway proof with an outage passed) |
| **4 LOCAL_SYNC** | Token leasing, gateway count, refills and expiry; bound and skew tests | **Done**, without `LOCAL_SYNC` for the leaky bucket, which was skipped (545 tests; live 3-gateway proof, results below) |
| **5 Resilience** | Circuit breaker, local fallback limits, `failure_mode` | **Done** (594 tests; live 3-gateway proof, results below). Then tuned: Redis command timeout raised from 15 to 200 ms (see "Tuning") |
| **6 Observability** | Micrometer, `/metrics`, Prometheus, Grafana | **Done**: all the design's metrics on a port of their own, Docker Compose, the Grafana dashboard; without the design's optional alerts (628 tests, the 3 skipped being opt-in benchmarks; live proof and overhead results below) |
| 7 Hardening | Load tests, tuning, docs | Only step 1 done: a development token issuer, so that JWT login works in the Compose setup. **No load tests yet**, so the design's load and latency targets are not verified |

## Layout

| Module | Port | Purpose |
|---|---|---|
| `rules-core` | library | Rule model, parameter validation and precedence matching (`com.ratelimit.rules`), shared so the policy service validates exactly what the gateway applies |
| `gateway` | 8080, metrics 9464 | Filters, auth, rate limiting, proxy |
| `mock-service` | 8081… | Downstream stand-in with configurable latency / error rate |
| `policy-service` | 8090 | Admin API for rules and API keys, backed by PostgreSQL (Flyway); publishes the configuration to Redis |

Gateway request pipeline (servlet filters, in order):
`RequestIdFilter` → `RequestGuardFilter` → `ClientIpFilter` → `PreAuthRateLimitFilter` (by IP) →
`AuthFilter` → `PostAuthRateLimitFilter` (by user / key) → `ProxyController`.
(`RequestGuardFilter` runs right after the request id and before rate limiting, so unsafe paths cost no tokens.)

Rate limiting inside the gateway: `RateLimiterRouter` picks a limiter per rule.

| | `STRICT` (`StrictRedisLimiter`) | `LOCAL_SYNC` (`LocalSyncLimiter`) | In memory (`InMemoryRateLimiter`) |
|---|---|---|---|
| Used for | `mode: STRICT` rules (the default) with `gateway.redis.url` set | `mode: LOCAL_SYNC` rules with it set | everything without it |
| Algorithms | token bucket, sliding window log, leaky bucket (queue) | token bucket | token bucket |
| Across nodes | exact: one atomic Lua script per decision, time from Redis `TIME` | one shared bucket, lent to nodes in batches; most requests need no Redis call | each node counts alone: N nodes admit up to N × the limit |

## Build and test

Gradle 9.9 (wrapper included), Java 21 via a Gradle toolchain (downloaded on first build; the machine's own JDK is only used to run Gradle).
**Docker must be running**: tests start `redis:7-alpine` and `postgres:17-alpine` containers through Testcontainers.

```
./gradlew build            # compile + all tests (needs Docker)
./gradlew :gateway:test
```

Benchmarks are opt-in, and write their results to `gateway/build/benchmarks/`:

```
RUN_BENCHMARKS=1 ./gradlew :gateway:test --tests '*LimiterLatencyBenchmark'
RUN_BENCHMARKS=1 ./gradlew :gateway:test --tests '*MetricsOverheadBenchmark'
```

## Run everything with Docker Compose

```
cp .env.example .env              # then fill in the three secrets; .env is ignored by git
java tools/DevToken.java keys     # once: the development key for login tokens (see "Login tokens")
docker compose up --build --detach --wait
docker compose down               # stops it; add -v to delete the database too
```

Without the key the gateways do not start: their log says `Cannot read public key`. Create it and run `up` again.

This starts the design's deployment on one machine: nginx as the load balancer, 3 gateways, the policy service, 3 mock
services (two "image", one "text"), PostgreSQL, Redis, Prometheus and Grafana. The images are built inside Docker, so
the build needs the internet but no local Java or Gradle (for the key without Java, see below). Only these ports are
published, **to this machine only**:

| Address | What |
|---|---|
| `http://localhost:8080` | The API, through the load balancer |
| `http://localhost:8090` | Admin API (`X-Admin-Token`) |
| `http://localhost:9090` | Prometheus; it reads each gateway's metrics every 5 s |
| `http://localhost:3001` | Grafana (user `admin`); it opens on the dashboard described below |

Ports can be changed in `.env`. The database starts with the seeded rules and **no API keys**, so create one, then use it:

```
curl -H "X-Admin-Token: $POLICY_ADMIN_TOKEN" -H 'Content-Type: application/json' \
  http://localhost:8090/admin/api-keys -d '{"userId":"demo","tier":"free"}'     # the token set in .env
curl -i -H 'X-API-Key: <the key it printed>' http://localhost:8080/api/images/cat.png
```

- The gateways' settings for this setup are in `infra/gateway/application.yml` (routes), the rest in `compose.yaml`.
- The load balancer **replaces** any `X-Forwarded-For` a client sends, and the gateways trust only its address, so a
  client cannot choose the address it is limited by.
- The load balancer and the gateways have fixed addresses on the Compose network (`172.28.0.0/16`; change it if it
  clashes with one of yours). nginx looks the gateways up only at startup. When a recreated gateway had a new address,
  it was sent nothing. nginx's `resolve` option cured that, but removing a stopped gateway from its list failed a
  request that was waiting for it (502), so fixed addresses replaced it.
- Metrics listen on all interfaces inside each gateway container, so that Prometheus can reach them; the port is not
  published.
- `POSTGRES_PASSWORD` takes effect when the database is first created. Changing it later needs the password changed
  in PostgreSQL too, or `down -v`, which deletes the rules and keys.

### Login tokens (JWT)

`tools/DevToken.java` is the design's development token issuer: it makes a key pair and signs RS256 tokens. It is one
file that needs only a JDK (11 or newer). Run it from the repository's root.

```
java tools/DevToken.java keys                               # once; writes dev-keys/, which git ignores
TOKEN=$(java tools/DevToken.java token --user alice --tier pro)
curl -i -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/images/cat.png
```

In PowerShell: `$token = java tools/DevToken.java token --user alice --tier pro`, then
`curl.exe -i -H "Authorization: Bearer $token" http://localhost:8080/api/images/cat.png`. No JDK? Put
`docker run --rm -v "${PWD}:/work" -w /work eclipse-temurin:21-jdk` before `java ...` (tried in PowerShell).

- `--tier` picks the rules (`free`, `pro`, `enterprise`); `--ttl` is how long the token lasts (`90s`, `15m`, `1h` by
  default, `7d`). A negative time makes an expired token, to show that it is refused: `--ttl -5m` (the gateway allows
  30 s of clock difference).
- Gateways read the key when they start. After replacing it (`keys --force`), restart them:
  `docker compose restart gateway-1 gateway-2 gateway-3`. Older tokens are then refused.
- **For development only.** Whoever can read `dev-keys/private.pem` can log in as anyone, in any tier, to a gateway
  that trusts this key. The gateways are given only the folder `dev-keys/public/`, read-only. A real deployment would
  remove this key from `infra/gateway/application.yml` and trust its own issuer's.

Checked on the Compose setup:

| Check | Result |
|---|---|
| `pro` and `free` tokens | 200, limited by `pro-images` and `free-images`; the mock got `X-User-Id` and `X-Tier` |
| 30 requests with one token | all 200, 10 through each gateway |
| Expired; signed with another key; tier edited after signing | all 401, counted as `expired` (1) and `bad_signature` (2) |
| API key, beside tokens | still 200 |
| What a gateway container holds | only `dev.pem`, the public key; no private key |
| After replacing the key and restarting the gateways | old token 401, new token 200, on 3 requests each |

### The dashboard

**Rate limiter** (`infra/grafana/dashboards/rate-limiter.json`) is loaded when Grafana starts. It has every panel the
design lists, a row of headline numbers, and two additions: `LOCAL_SYNC` borrowing with sync lag, and refused logins.
The file is the source, and Grafana's UI cannot save over it: to change the dashboard, edit it in Grafana, export the
JSON and commit that. (Grafana picked up a changed file without a restart.)

Reading it:

- **Rules versions in use** above 1 for more than a few seconds means a gateway is stale; **Rules version, by
  gateway** shows which one.
- The decision panels count **limit decisions, not requests**: most requests are decided twice (IP, then user).
- **Gateway latency includes the downstream service and any leaky-bucket wait.** With more than 1% of requests queued,
  its p99 is a queue wait. No metric holds the gateway's overhead alone, so the design's 3 ms and 10 ms goals cannot be
  read off the dashboard; **limiter decision latency** (also a headline number) is the closest.
- Latency charts use a log scale, so that a warm-up spike or a queue wait does not flatten everything else.
  Percentiles are estimates from histogram buckets.

## Run locally

```
./gradlew :gateway:bootJar :mock-service:bootJar
# three mock instances: two "image", one "text" (ports match gateway.proxy.routes in application.yml)
java -jar mock-service/build/libs/mock-service-0.1.0-SNAPSHOT.jar --server.port=8081
java -jar mock-service/build/libs/mock-service-0.1.0-SNAPSHOT.jar --server.port=8082
java -jar mock-service/build/libs/mock-service-0.1.0-SNAPSHOT.jar --server.port=8083
# optional: Redis, so STRICT rules are exact across several gateways (no persistence, as in the design)
docker run -d --name rl-redis -p 6379:6379 redis:7-alpine redis-server --save "" --appendonly no --maxmemory-policy volatile-ttl
# gateway with one API key (config holds only the SHA-256 of the key)
KEY_HASH=$(printf 'my-secret-key' | sha256sum | cut -d' ' -f1)
java -jar gateway/build/libs/gateway-0.1.0-SNAPSHOT.jar \
  --gateway.redis.url=redis://localhost:6379 \
  --gateway.auth.api-keys[0].key-hash=$KEY_HASH \
  --gateway.auth.api-keys[0].user-id=demo --gateway.auth.api-keys[0].tier=free
curl -i -H 'X-API-Key: my-secret-key' http://localhost:8080/api/images/cat.png
```

Leave out `--gateway.redis.url` to run everything in memory. To run several gateways against the same
Redis, give each its own `--server.port` and `--management.server.port` (the metrics port; a second gateway on the
same one does not start), and, if they share a working directory, its own `--gateway.ratelimit.snapshot-file`.
Metrics are at `http://localhost:9464/metrics`.

**With the policy service running** (below), its published configuration replaces the rules *and the API keys*
in a gateway's own configuration, so the `my-secret-key` above stops working. Create keys through the admin
API instead:

```
curl -H "X-Admin-Token: $POLICY_ADMIN_TOKEN" -H 'Content-Type: application/json' \
  http://localhost:8090/admin/api-keys -d '{"userId":"demo","tier":"free"}'     # the key is shown once
```

Mock-service knobs (environment variables): `MOCK_LATENCY_MS`, `MOCK_LATENCY_JITTER_MS`, `MOCK_ERROR_RATE`, `MOCK_ERROR_STATUS`, `MOCK_INSTANCE_ID`.

JWT auth needs a public key in `gateway.auth.jwt.public-keys.<kid>` plus `issuer` and `audience`. To accept the
tokens of the development issuer (see "Login tokens"), create its key and add to the gateway's command:

```
--gateway.auth.jwt.issuer=rate-limiter-dev --gateway.auth.jwt.audience=gateway
--gateway.auth.jwt.public-keys.dev=file:dev-keys/public/dev.pem
```

### Policy service and its database

The policy service needs PostgreSQL. Flyway creates the schema and seeds it at startup (three tiers, the
two per-stage default rules and the three sample rules). It publishes to Redis, and a gateway with
`gateway.redis.url` set loads the published rules when it starts and follows later changes (see below).

```
docker run -d --name rl-postgres -p 5432:5432 -e POSTGRES_DB=ratelimit -e POSTGRES_USER=ratelimit \
  -e POSTGRES_PASSWORD=local-dev-only postgres:17-alpine
./gradlew :policy-service:bootJar
export POLICY_DB_PASSWORD=local-dev-only
export POLICY_ADMIN_TOKEN=$(openssl rand -hex 24)    # required, 16+ characters
java -jar policy-service/build/libs/policy-service-0.1.0-SNAPSHOT.jar
```

Settings: `POLICY_DB_URL` (default `jdbc:postgresql://localhost:5432/ratelimit`), `POLICY_DB_USER` (default
`ratelimit`), `POLICY_DB_PASSWORD` and `POLICY_ADMIN_TOKEN` (no defaults; the service will not start without a token),
`POLICY_REDIS_URL` (default `redis://localhost:6379`; empty turns publishing off).

#### Admin API

Every request needs `X-Admin-Token: <token>`, whatever the path. There is no TLS yet, so keep port 8090 off
untrusted networks.

| Request | Effect |
|---|---|
| `GET /admin/rules`, `GET /admin/rules/{id}` | All rules, including deactivated ones |
| `POST /admin/rules` | Create (201). Body: `name`, `limitBy`, `endpointPattern`, `algorithm`, `params`; optional `matchTier`, `matchSubject`, `httpMethod`, `mode`, `failureMode`, `priority`, `active` |
| `PUT /admin/rules/{id}` | **Replace** the whole rule: omitted optional fields return to their defaults |
| `DELETE /admin/rules/{id}` | Deactivate (rules are never deleted) |
| `POST /admin/api-keys` | Body `userId`, `tier`. The key is generated and shown **once**; only its SHA-256 is stored |
| `GET /admin/api-keys`, `DELETE /admin/api-keys/{keyHash}` | List (hashes only), revoke |
| `GET /admin/version` | `version` (every change that saves anything raises it by one) and `publishedVersion` (what Redis holds; null if it cannot be reached) |

```
curl -H "X-Admin-Token: $POLICY_ADMIN_TOKEN" -H 'Content-Type: application/json' http://localhost:8090/admin/rules \
  -d '{"name":"search","limitBy":"USER","endpointPattern":"/api/search/**","algorithm":"TOKEN_BUCKET","params":{"capacity":7,"refill_per_sec":0.5}}'
```

A change is applied in one transaction: it locks the configuration, writes the row, builds the complete active
rule set with the same code a gateway uses, and only then raises the version. Errors: 400 invalid (with the
reason; unknown fields and parameters are rejected), 404 unknown id, 409 another active rule has the same scope.
`LOCAL_SYNC` is accepted only for the token bucket.

#### Publishing to Redis

Gateways load the configuration from Redis, never from PostgreSQL.

- **Where:** the hash `rl:rules` holds `version` and `snapshot`; each publish sends the version on `rl:rules:updates`.
  The design had two keys; one hash means a version can never be read next to the wrong snapshot. It has no TTL.
- **What:** one JSON document with all active rules and all active API keys (hashes only). Its format is defined
  in `rules-core` (`SnapshotCodec`), which also decodes it: any invalid rule rejects the whole snapshot.
- **When:** right after a change commits, and every 5 s the service compares Redis with the database by content
  and rewrites it if they differ. That covers a failed publish, Redis restarting empty, a damaged or hand-edited
  value, and a restored database.
- **Safety:** the database is read at one instant (`REPEATABLE READ`). The write is one Lua script that refuses to
  replace a newer version with an older one. The admin API works while Redis is down.
- **Threading:** publishing runs on its own thread. Done on the request thread just after commit, each request
  would hold one database connection while waiting for a second; more simultaneous changes than the pool size
  deadlocked until timeout (found by a test with concurrent changes).
- **Measured** (one laptop): a change reached Redis within 0.2 s; after a Redis restart the copy was back in 3.3 s;
  after a Redis outage the pending change was published 5.7 s after Redis started.
- **Limitation:** if a stored rule is made invalid by editing the database directly, nothing new is published
  (including key revocations) until it is fixed or deactivated. The service logs an error and
  `publishedVersion` falls behind. The admin API itself cannot create such a rule.

## Configuration (`gateway/src/main/resources/application.yml`)

- `gateway.trusted-proxies`: IPs / CIDRs whose `X-Forwarded-For` is believed. **Empty by default = trust nobody.**
- `gateway.auth.*`: JWT keys (by `kid`), issuer, audience, leeway; static API keys (used only while no published
  configuration is in force, see below); `public-paths` that skip auth.
- `gateway.redis.*`: `url` (empty = no Redis), `command-timeout` (200 ms; the design says 15 ms, see "Decisions"), `connect-timeout` (1 s).
- `gateway.redis.breaker.*`: `window` (20), `failure-rate-threshold` (50 %), `open-for` (5 s), `probes` (3); see
  "Circuit breaker" under "Decisions".
- `gateway.cluster.*` (with Redis): each node reports itself to the sorted set `rl:nodes` every `heartbeat-interval`
  (1 s); those heard from within `node-timeout` (3 s, at least two intervals) are counted, which sets each node's share
  of a `LOCAL_SYNC` bucket. A normal shutdown removes the node at once. While reports fail, the last count is kept.
  Just after Redis restarts or an outage the count can be low for up to a heartbeat, which only affects fairness.
  Give every node the same values; gateways sharing a Redis count each other.
- `gateway.ratelimit.subscribe-to-updates` (default true) and `update-poll-interval` (default 10 s): how a running
  gateway learns of changes (with Redis).
- `gateway.ratelimit.snapshot-file` (default `data/rules-snapshot.json`, blank = off): where the last applied
  published rules are saved. Gateways on one machine need different files.
- `gateway.ratelimit.rules`: static rules in the shape of the `ratelimit_rules` table (see below). Built-in defaults
  (`default-ip`, `default-user`, negative ids) guarantee nothing is unlimited.
- `gateway.lease.*` (with Redis), for `LOCAL_SYNC`: `min-batch` (1), `horizon` (1 s: a batch is the tokens expected
  over it, and may be spent for twice as long), `refill-below` (0.3: fetch the next batch in the background below this
  fraction of the last; 0 = off). A longer horizon means fewer Redis calls and more tokens held by one node.
- `gateway.ratelimit.max-keys` (in-memory buckets and borrowed-token states held, default 100,000) and `max-waiting` (leaky-bucket requests one
  node may hold waiting at once, default 10,000).
- `gateway.proxy.*`: routes (path pattern → service → instances), timeouts, ejection threshold and cooldown.
- `management.server.port` (9464) and `management.server.address` (127.0.0.1): where `/metrics` is served; see
  "Metrics".

### Metrics

Prometheus text format at `/metrics` on the metrics port. No other management endpoint is exposed. So far:

| Metric | Type | Labels |
|---|---|---|
| `gateway_request_seconds` | histogram | `route`, `status_class` (`2xx` … `5xx`, or `aborted`) |
| `gateway_upstream_seconds` | histogram | `service`, `outcome` (`ok`, `server_error`, `timeout`, `unreachable`, `failed`) |
| `gateway_auth_failures_total` | counter | `reason` (the fixed list of authentication failures) |
| `ratelimit_rules_version` | gauge | none |
| `ratelimit_requests_total` | counter | `rule`, `decision` (`allowed`, `queued`, `rejected`), `mode`, `reason` |
| `ratelimit_decision_seconds` | histogram | `rule`, `mode` |
| `ratelimit_fallback_total` | counter | `rule`, `failure_mode` |
| `ratelimit_redis_call_seconds` | histogram | `script`, `outcome` (`ok`, `timeout`, `error`) |
| `ratelimit_circuit_breaker_state` | gauge | `name` (0 closed, 1 open, 2 half open) |
| `ratelimit_circuit_breaker_openings_total` | counter | `name` |
| `ratelimit_queue_wait_seconds` | histogram | `rule` |
| `ratelimit_queue_depth` | gauge | `rule` |
| `ratelimit_lease_requests_total` | counter | `rule`, `outcome` (`granted`, `nothing`, `failed`, `skipped`) |
| `ratelimit_sync_lag_seconds` | gauge | `rule` |
| `ratelimit_active_keys` | gauge | `rule` |
| `ratelimit_active_tokens` | gauge | `rule` |

Spring Boot's own JVM, process and Tomcat metrics are published too. Histogram buckets run from 1 ms to 10 s, with
bounds at 3 ms and 10 ms (the design's latency goals).

- **A port of its own** (the design fixes only the path; agreed): the metrics name rules and services and show
  traffic volumes, and on the API port they would have to skip authentication and rate limiting. By default only
  the same machine can reach it; in a container network set `MANAGEMENT_SERVER_ADDRESS=0.0.0.0` and do not publish
  the port.
- **Labels never come from clients**: routes are the configured patterns (`unmatched` otherwise), never paths; no user
  id, API key or address. Spring's `http.server.requests` is turned off because its labels go beyond the design's list.
- `gateway_request_seconds` covers every request the gateway's filters see, including refused ones (401, 429, 503,
  400). Requests the web server rejects before any filter, such as a path with an encoded slash, are **not counted**.
  A request ending in an exception (a service breaking off mid-body, a client going away) is `aborted`.
- `gateway_upstream_seconds` is per attempt (a retried request counts twice), from sending until the response headers
  arrive; streaming the body is left out, as it also depends on how fast the client reads.
- `ratelimit_requests_total` counts **decisions, not requests**: each request is decided at the IP stage and, if it
  gets that far, at the user stage, so summing every rule counts most requests twice. `queued` is admitted after
  waiting in a leaky bucket's queue; a `FAIL_CLOSED` refusal is `rejected` with reason `failed_closed`.
- `ratelimit_decision_seconds` leaves out a leaky bucket's planned wait. A sleep that overruns it (by up to about
  15 ms on Windows) is still counted.
- `ratelimit_fallback_total` counts decisions made by a rule's `failure_mode`. During an outage, requests spent from
  `LOCAL_SYNC` tokens already borrowed, or refused because the bucket was last seen empty, are not among them.
- `ratelimit_redis_call_seconds` holds only calls actually made; those the breaker skipped never reached Redis, and
  their near-zero times would hide how slow it is. `error` includes "not connected".
- `ratelimit_circuit_breaker_openings_total` is **beyond the design**: it counts openings from closed (one per
  outage, however many rounds of trial calls fail). A breaker open for a few seconds can fall between two scrapes of
  the state gauge, but not go uncounted. Neither exists without Redis.
- `ratelimit_queue_wait_seconds` is the wait each request admitted by a leaky bucket was **told** (0 included), from
  the Redis queue or the local one; a request that failed open was never queued. `ratelimit_queue_depth` is how many
  are waiting on this node right now.
- `ratelimit_lease_requests_total` counts attempts to borrow, background refills included. `nothing` means the shared
  bucket answered but lent nothing; `skipped` means the breaker was open, so nothing was sent.
- `ratelimit_sync_lag_seconds` (the design does not define it; agreed): how long borrowing has been failing for a
  rule, from the first failed or skipped attempt after one that worked; 0 while it works. It returns to 0 after 30 s
  **without any attempt**: otherwise traffic stopping during an outage would leave it growing for ever, even after
  Redis recovered.
- `ratelimit_active_keys` and `ratelimit_active_tokens` count **only state in the node's memory**: tokens borrowed for
  `LOCAL_SYNC` (expired ones count as 0), local fallback limits, and everything on a gateway without Redis (agreed:
  `STRICT` state is in Redis, and finding it would mean scanning Redis). So `active_tokens` mixes borrowed tokens
  with fallback balances, and during an outage a `LOCAL_SYNC` key can count twice. Sliding windows and leaky queues
  have keys but no tokens. They are counted every 5 s, so can be that far behind, and counting them does not count
  as using them, so it keeps no idle key alive.
- Apart from the login failures, a counter's series appears at its first event, so `rate()` and `increase()` in
  Prometheus miss that very first one.
- `ratelimit_rules_version` is **0** while no published rules have been applied and the gateway's own configuration is
  in force, so such a node cannot look up to date.

### Where a gateway's rules come from

Without `gateway.redis.url`, from `application.yml` and the built-in defaults. With it, at startup and before
accepting requests, the gateway uses the first of these that gives usable rules:

1. the snapshot published in Redis (it **replaces** the YAML rules, it is not merged with them);
2. its own saved copy of the last snapshot it applied;
3. `application.yml` and the built-in defaults.

- A new set is decoded, validated and built completely, then swapped in with one reference write. A request
  always sees one whole set. A snapshot that is invalid, or has a rule this gateway cannot enforce, is refused as
  a whole and the rules in force stay.
- A swap does not touch limiter state: changing a limit applies to what a user has already used.
- The YAML rules must still be valid, even when published rules replace them.
- **A gateway starts even if Redis is down.** It connects in the background; until then limiter calls fail at
  once (and each rule's `failure_mode` applies). After any outage it reconnects within about a second: the client library's
  default back-off, which grows to 30 s, is replaced. While disconnected, commands are rejected rather than
  queued, so they cannot spend tokens later for requests that have already been decided.

#### API keys

API keys travel in the same snapshot as the rules and are swapped with them in one step, so creating,
revoking or re-tiering a key takes effect without a restart.

- **Published keys replace the ones in `gateway.auth.api-keys`; the two are never merged.** Otherwise a key
  revoked through the admin API would keep working for as long as a gateway's YAML listed it. The YAML keys
  apply only while no published configuration is in force: without Redis, or when Redis has nothing usable and
  there is no saved copy. Once keys come from the policy service, create them there.
- **Measured** with the real services: a new key was accepted 0.7 s after the admin API created it, and a revoked
  key was refused within 0.05 s of the admin API's response.
- **What this trades for availability.** A gateway that cannot reach Redis keeps the keys it has, so a key revoked
  during the outage keeps working until Redis is back; a gateway that *restarts* during an outage accepts the
  keys in its saved copy, or, with no copy, the YAML ones. A snapshot is applied whole or not at all, so one a
  gateway refuses (for example from a newer policy service) also holds back the revocations in it.

#### Following changes while running

- **Announcements:** the gateway subscribes to `rl:rules:updates` and reloads on each message. Subscribing, including
  again after a lost connection, also reloads, to catch what it could not hear.
- **Polling:** pub/sub delivers nothing to a subscriber that is away, so the published snapshot is also re-read every
  10 s. The whole snapshot is compared, not only the version (a change from the design): the policy service can
  repair a damaged copy without changing the version. The cost is one small read per gateway per interval.
- All reloads run on one thread, never on the Redis client's network thread. A burst of messages collapses into
  few reloads. A refused snapshot is logged once, not at every poll. An emptied Redis leaves the rules in force.
- **Tested:** an announced change reaches 3 gateways within 2 s; with announcements off it applies within 15 s at
  the default interval; announcements are heard again after a Redis restart; a gateway that started without Redis
  catches up as soon as Redis appears.
- **Limiter state is kept** across a change, so a new limit applies to what was already used, also when a rule moves
  between `STRICT` and `LOCAL_SYNC`. When a `LOCAL_SYNC` rule's parameters change, each node **throws away** the tokens
  it borrowed under the old ones, including those of calls still in progress, and asks again at once. They are not
  given back: the shared bucket is clamped to a lowered capacity once, but nodes return at different moments, and
  every return would fill it up to the new capacity again. In a test where three gateways each held about 49 tokens
  and the limit was lowered to 5, giving them back admitted 9; throwing them away admits 5.

### Rule parameters per algorithm

| Algorithm | `params` | Notes |
|---|---|---|
| `TOKEN_BUCKET` | `capacity`, `refill_per_sec`, `cost` (default 1) | `STRICT` or `LOCAL_SYNC` |
| `SLIDING_WINDOW_LOG` | `limit` (≤ 100,000), `window_ms` (≤ 24 h) | `STRICT` only; Redis keeps one entry per request, so memory is O(limit) |
| `LEAKY_BUCKET_QUEUE` | `drain_per_sec`, `queue_capacity` | Max wait is derived (`queue_capacity / drain_per_sec`, ≤ 60 s). An instant burst of N admits N+1: one at once, N queued |

Keys may be written `refill_per_sec` or `refill-per-sec`; unknown keys are rejected. At startup the gateway
checks every rule against what it can serve and refuses to start on a mismatch, listing all of them, for example a
sliding-window or leaky-bucket rule with no `gateway.redis.url`, or `LOCAL_SYNC` on a leaky bucket.

Redis keys look like `rl:{ruleId:subject}:tb|sw|lb`, with the hash tag shared per rule and subject (braces in a
subject are escaped), and every key has a TTL.

## Decisions and additions beyond the design document

- **JWT:** `kid` is required (no default key). RS256 is pinned before any key lookup; `none`, HS256 and
  other algorithms are rejected. Clients get one generic 401 body; the precise reason is only logged.
- **The development token issuer is a command**, not a service (the design asks for "a small dev-only token
  issuer"): nothing extra runs, and no running part holds the private key. The Compose gateways trust its key, which
  suits a setup meant for one machine only.
- **Credentials are not forwarded.** `Authorization` and `X-API-Key` are stripped; downstream sees only
  `X-User-Id`, `X-Tier`, `X-Request-Id`, `X-Forwarded-For`, which the gateway always sets itself.
- **Rule precedence:** subject > tier > path specificity (Spring `PathPattern` ordering) > method > priority >
  lowest rule id. API-key callers match both `USER` and `API_KEY` rules; JWT callers match `USER` rules only.
  Candidate lists are cached by (stage, tier, method, path, available subject kinds), not by user, so
  many users or spoofed IPs cannot grow the cache.
- **Token bucket (in memory):** exact integer micro-token math with the sub-token remainder carried (no rounding drift).
  The clock is read inside the bucket's lock and a bucket never moves its timestamp backwards. This fixed a real
  over-admission bug that only the real-clock concurrency test exposed; frozen-clock tests could not.
- **Token bucket (Redis):** tokens are stored as a fractional number so no refill is rounded away; the stored timestamp
  never moves backwards (the same double-credit guard); a 1e-9 tolerance stops floating-point rounding from refusing a
  request at the exact moment `Retry-After` promised; key lifetime is computed in Java and capped at 30 days.
- **Sliding window:** an entry counts for exactly `window_ms` (dropped once `score <= now - window`); entries use short
  random member ids so requests in the same millisecond never collapse; rejected requests are not recorded.
- **Leaky bucket:** virtual scheduling, no real queue. Redis stores only the time the next request may be released;
  each request reserves a slot and the gateway sleeps the returned wait on its virtual thread. A refused request reserves
  nothing. The waiter cap is taken before asking Redis, so an overloaded node does not reserve slots it would never use.
- **Token borrowing (`LOCAL_SYNC`)** uses the same Redis bucket as `STRICT`. Two changes from the design's script:
  the caller also says how many tokens a waiting request is short of (`need`), which may be granted above the fair
  share (otherwise, with capacity 10, 3 nodes and a cost of 5, a full bucket's share of 4 refuses the first request),
  and when the bucket cannot cover it nothing is taken; and the share is `ceil(whole tokens / nodes)`, so a refill
  fraction cannot raise it.
- **When a `LOCAL_SYNC` node lacks the tokens, the request waits for a lease call** (the design blocks only a key's first
  request, and would refuse others while more are fetched in the background, so a burst larger than the batch, or a user
  coming back, could be refused although the shared bucket has tokens). One call per (rule, key) is in progress at a
  time; requests arriving meanwhile share it, and the next call asks for enough for those still unserved. When a reply
  says the shared bucket cannot cover another request, such requests are refused from memory until the expected time,
  or for one lease horizon if sooner (other nodes may give tokens back); a node holding expired tokens asks at once,
  since the call gives them back. If a call fails, its waiters use the per-node fallback limiter. Each (rule, key) is
  guarded by its own lock, never held during a call (the design suggests a CAS counter), and tokens are whole numbers
  because a node never refills by itself.
- **Batches, refills and expiry (`LOCAL_SYNC`):** a batch is the tokens expected over one lease horizon (each request
  adds its cost to a total that fades with that time constant), at least the minimum batch. Below the refill fraction
  (design: 30%) the next batch is fetched in the background, but only if more than the current request is expected;
  otherwise a rarely used key would cost two calls per request and hold tokens it never spends. Unspent tokens may be
  spent for two horizons after the latest grant, and are given back with the key's next call from that node (as
  designed: if there is none, they are lost until the bucket refills). A late reply cannot renew expired tokens.
- **A returned token is counted once, even if the call runs twice.** The Redis client library sends a call again if the
  connection breaks before the reply and returns while the call is still pending. With the default 200 ms command
  timeout the call gives up first (it reconnects after 1 s), but with a 5 s timeout a test saw it run twice and credit
  5 returned tokens as 10, which would let the cluster exceed the limit. The script therefore marks each return with an
  id unique to the call (a key that lives 60 s). Borrowing twice needs no guard: the first grant is simply lost.
- **The `LOCAL_SYNC` limit guarantee is kept as designed, and is narrower than it sounds** (agreed before Phase 4).
  Counted from when the shared bucket was full, the cluster never admits more than `capacity + refill × time`. In a
  *later* window a burst can reach `capacity + tokens currently borrowed and unspent`, because the shared bucket can
  refill while nodes still hold tokens. Rules that need an exact limit should use `STRICT`.
- **If Redis is unreachable, a `LOCAL_SYNC` node** spends what it has borrowed while that is still valid, whatever the
  rule's `failure_mode`; after that the mode applies.
- **`LOCAL_SYNC` for the leaky bucket (design 6.3) is not built**, by choice. The design's version, each node releasing
  at 1/N of the rate, is only approximate. The policy service and the gateway refuse such a rule; use `STRICT`.
- **Redis command timeout 200 ms** (the design says 15 ms). With 15 ms, the circuit breaker opened in ordinary bursts
  and at startup although Redis was healthy, and each rule's `failure_mode` then applied (`FAIL_CLOSED`: 503). In
  load tests, only a longer timeout made a large difference (see "Tuning"). The healthy path is unaffected; the price
  is longer waits while Redis is frozen or slow.
- **Circuit breaker** (Resilience4j, design's settings): one per gateway, around limit checks, token borrowing and
  heartbeats, which fail together. When at least half of the latest 20 calls failed it opens, and calls are skipped at
  once, with no waiting for a timeout and no load on Redis; after 5 s, 3 trial calls decide. Loading rules is not behind it, so
  rules are re-read regardless. Nothing runs on a timer: a trial happens at the first call after the wait, and the
  heartbeat's call each second lets a gateway with no traffic recover. While it is open no heartbeats are sent, so a
  node whose breaker stays open past the node timeout drops out of the others' count. A skipped call certainly never
  reached Redis, so tokens it would have returned are kept for the next one (after any other failure they are dropped).
- **`failure_mode`** (`FailureModeLimiter`, one for both modes) decides every request whose Redis call failed, timed
  out or was skipped by the breaker:
  - `FAIL_OPEN`: allowed, unchecked (`X-RateLimit-Remaining` equals the limit). A leaky bucket does not queue it.
  - `FAIL_CLOSED`: **503** with `Retry-After` and a JSON body (`error: rate_limiter_unavailable`, `retry_after_seconds`,
    `policy`). It quotes the breaker's `open-for` while the breaker is not closed, else 1 s. The `X-RateLimit-*`
    headers name the refusing rule, with 0 remaining.
  - `LOCAL_FALLBACK` (default): the node's local share, below.
  It applies to the IP stage as well. The built-in `default-ip` and `default-user` rules are `LOCAL_FALLBACK`, so
  without Redis each node holds an IP to 1/N of 100 tokens, refilling at 50/s. With the logger
  `com.ratelimit.gateway.ratelimit.FailureModeLimiter` at `DEBUG`, every such decision is logged.
- **Local fallback limits** (`LocalShareLimiter`, for `LOCAL_FALLBACK`): with N
  nodes, as last counted, each enforces from its own memory a token bucket of capacity / N refilling at rate / N, a
  sliding window of limit / N over the same window, or a leaky bucket draining at rate / N. The design only describes
  the first; the other two are real local versions, so a window stays a window and a queue still queues. Agreed:
  - A share is never less than one request, so with a limit smaller than N the nodes together can allow N.
  - The leaky bucket's **longest wait stays the rule's** (proxy timeouts are set with it in mind), so its queue holds
    about 1/N as many; dividing the queue length and rounding up would make some requests wait longer than the rule
    allows (queue 2, 3 nodes: 1.5 times as long).
  - Local state is **kept when Redis recovers** (the design discards it): it refills like any limit, so a Redis that
    keeps failing does not hand out a new allowance each time.
  - The `X-RateLimit-*` headers describe the node's share, which is what it enforces.
- **Request guard:** non-canonical paths (`..`, `//`, `%2e`, `%2f`, `;` …) get 400 so the path rules match is
  the path that is forwarded. TRACE / CONNECT get 405.
- **Passive health:** connection errors, timeouts and 502/503/504 count against an instance; a plain 500 does not.
  Bodyless requests are retried once on another instance after a connection failure; requests with a body are never retried.
- **Rate-limit headers** come from the last limiter stage a request passes; upstream cannot override
  `X-RateLimit-*` or `X-Request-Id`.

## What was measured

All on one Windows laptop with Redis in Docker Desktop's VM, so the numbers are indicative, not a production benchmark.
Everything here was measured with the design's 15 ms Redis command timeout, the default until after Phase 5, except
where "Tuning" gives another.

- **Exactness across nodes (automated):** 3 limiter instances (own Redis connections) × 200 threads, one key: the token
  bucket admits exactly its capacity, the sliding window exactly its limit, 20 keys each exactly their own limit, and
  leaky-bucket requests from all three nodes are released on one shared schedule.
- **Live, 3 gateway processes sharing one Redis, 450 requests per path:** a `STRICT` rule of capacity 100 admitted exactly
  **100** across the cluster. The same rule as `LOCAL_SYNC`, then still counted per node, admitted **300** (100 per node), which is why Phase 4's
  leasing exists.
- **Whole-gateway overhead, sequential requests (ms):** direct to the mock p50 0.31 / p99 1.19; gateway with in-memory
  limits p50 1.05 / p99 2.92; gateway with STRICT limits p50 2.94 / p99 4.95. So STRICT adds about 3.8 ms at p99 at low load
  (target: under 10 ms), and a request makes two Redis calls of about 1 ms each (IP stage and user stage).
- **Limiter call under offered load (token bucket):** one thread p50 0.76 / p99 1.2 ms. At 4,000 calls/s p50 1.2 / p99 9.8 ms;
  at 10,000 calls/s p50 1.4 / p99 9.3 ms. At saturation (32 threads back to back, ~12,000 calls/s) p99 reaches 16–20 ms.
  Two such calls per request mean the 10 ms p99 target is **not yet proven under sustained 2k–5k req/s**: that needs a load
  tool (Phase 7). If it fails, the cheap fixes are making the IP stage `LOCAL_SYNC` (halving Redis calls) or a small
  connection pool.
- **Rule changes under load (Phase 3), 3 gateway processes, 300 requests/s between them, two runs:** each limit change
  made through the admin API was in use on all three gateways 53–217 ms after the admin request was sent
  (target: 2 s). No gateway served the old limit after switching, and no request failed.
- **Redis and PostgreSQL stopped for about 12 s under that load:** no request failed in either run. In the second,
  all 3,171 requests sent while both were fully down succeeded under the last published rules, but unchecked
  (fail-open), with p99 5.7 ms (21.8 ms in the first run). Limits were enforced again about 1.5 s after Redis was told
  to start. A limit lowered to 100 afterwards admitted exactly **100** across the cluster, in both runs.
- **Warm gateways under that load:** p50 5.6 ms / p99 10.0 ms end to end (including the mock service), and 0 of 5,704
  requests unchecked.
- **Cold gateways are not exact** (see the limitation below).

#### `LOCAL_SYNC` against `STRICT` (Phase 4)

3 gateway processes with default settings, each request sent to one chosen at random, 300 requests/s unless stated,
after 40 s of warm-up. Each request passes an IP rule and a user rule, both in the mode being measured. Redis calls
are Redis's own `EVALSHA` count, less the gateways' heartbeats. Latency is end to end, including the mock service.

**Generous limits** (nothing refused), 6,000 requests per cell, two runs with the modes in opposite order:

| Users sharing the traffic | `STRICT` calls per request | `LOCAL_SYNC` calls per request | p50 ms `STRICT` / `LOCAL_SYNC` | p99 ms `STRICT` / `LOCAL_SYNC` |
|---|---|---|---|---|
| 1 | 2.00 | **0.028** | 3.4–4.6 / 1.6–1.8 | 5.7–9.2 / 2.5–2.8 |
| 10 (30 requests/s each) | 2.00 | **0.13** | 3.6–3.8 / 1.5–1.7 | 5.6–6.2 / 2.8–3.0 |
| 300 (1 request/s each) | 2.00 | **0.97** | 3.3–3.7 / 2.5–3.6 | 5.6–5.8 / 3.9–12.0 |

With 300 rarely seen users the user rule saves almost nothing (about one call per request); the saving left is the
IP rule, whose one key is busy. `LOCAL_SYNC` pays off for keys that are busy on each node.

**One user asking for 300/s for 20 s** (far over the limit); allowance = capacity + refill × time:

| Capacity, refill | Mode, gateways used | Admitted / allowance | Redis calls (6,000 requests) |
|---|---|---|---|
| 100, 50/s | `STRICT`, 3 | 1,099 / 1,100 | 12,000 |
| 100, 50/s | `LOCAL_SYNC`, 3 | 1,099 / 1,100 | 2,685 |
| 100, 50/s | `LOCAL_SYNC`, only 1 of the 3 | 1,099 / 1,100 | 1,028 |
| 1,000, 200/s | `STRICT`, 3 | 4,999 / 5,000 | 11,999 |
| 1,000, 200/s | `LOCAL_SYNC`, 3 | 4,999 / 5,000 | 2,649 |
| 1,000, 200/s | `LOCAL_SYNC`, only 1 of the 3 | 4,998 / 4,999 | 2,099 |

- Under steady demand the limit held and about one request's worth of allowance went unused, also with all traffic on
  one node. Allowance stranded when a key's traffic stops or moves was not measured.
- Over the limit, `LOCAL_SYNC` still made far fewer calls than `STRICT`, but with the small bucket on 3 nodes it made
  **2.4 calls per admitted request**: each node asks again as soon as one token could be there.
- **Practically no refill, capacity 600, 3,000 requests:** exactly **600** admitted in all 12 runs (`STRICT`,
  `LOCAL_SYNC` over 3 gateways and over 1).
- **Bursts** (capacity 200, refill 200/s: 150 requests/s for 5 s, 1 s of quiet, 800 requests at once; two runs of four
  bursts per mode). In the 6 `LOCAL_SYNC` bursts with no failed lease call in the logs, 239–290 were admitted, 14–52
  above capacity plus refill during the burst, as expected from tokens nodes were already holding. In the other 2, lease calls
  failed, affected nodes fell back to a full bucket of their own, and 383 and 431 were admitted (128 and 157 above).
  `STRICT` was worse, see the first limitation below.
- **Redis stopped, 3 gateways, capacity 100, practically no refill:** with `LOCAL_SYNC`, 324 of 1,500 requests were
  admitted during the outage (a fallback bucket of 100 on each node, plus 24, which fits tokens borrowed before it);
  with `STRICT`, all 1,500. After Redis came back empty, each mode admitted exactly 100 again.
- The design asks for `LOCAL_SYNC` gateway overhead under 3 ms at p99. These runs were at 300 requests/s, so that is
  **not shown for the design's 2k–5k requests/s** (Phase 7).
- Measurement note: on Windows a sleeping thread wakes on a ~15 ms timer tick, so a load generator that sleeps between
  calls inflates latency by that much. The benchmark spins instead.

#### Redis failures (Phase 5)

3 gateway processes with default settings, each request sent to one at random. The laptop had 2.3–4 GB of memory free
for 7 Java processes and Docker.

**Redis unavailable for 15 s under load**, once stopped and once frozen (`docker pause`). Six rules ran at once (both
modes × the three failure modes), capacity 100 with practically no refill, 50 requests/s each, and each rule's 100
were already used up when Redis went away. About 750 requests per rule arrived during each outage:

| `failure_mode` | Admitted during the outage, `STRICT` / `LOCAL_SYNC` | The rest |
|---|---|---|
| `FAIL_OPEN` | 734–744 / 697–698 | 429, from before Redis was fully gone (and, for `LOCAL_SYNC`, "no tokens" still believed) |
| `FAIL_CLOSED` | 0 / 0 | 503 (690–743), and such 429s |
| `LOCAL_FALLBACK` | **99 / 99** (33 per node) | 429. The cluster admitted 199 for a limit of 100 |

- None of the 10,500 requests in either run failed or got any other status.
- Latency p99, end to end: 5.1–6.5 ms with Redis healthy; in the first 2 s after it went, 8.3 ms (stopped) and 49 ms
  (frozen, where calls wait out the timeout until the breakers open); after that 3.2–3.5 ms, since nothing waits for
  Redis.
- Redis was deciding `STRICT` requests again on all three gateways 5.5 s after the restart command, and 0.3–0.5 s
  after the unfreeze command. The difference is mostly where the breaker's 5 s wait stood at that moment.
- After the restart Redis comes back empty, and the `FAIL_CLOSED` and `LOCAL_FALLBACK` rules then admitted exactly 100
  again (a `FAIL_OPEN` rule's count also includes what passed unchecked before Redis was deciding, so it does not show
  this). After the unfreeze the used-up buckets were still used up.

**Bursts on warm gateways, Redis healthy** (capacity 200, refill 200/s: 150 requests/s for 5 s, 1 s of quiet, 800
requests at once, then 150/s for 6 s; four bursts each):

| Mode, `failure_mode` | Admitted in the burst (capacity + refill: 228–290) | Decided without Redis, of the 800 | Without Redis in the next 6 s, of 900 |
|---|---|---|---|
| `STRICT`, `LOCAL_FALLBACK` | 250–433 | 556–770 | 719–735 |
| `STRICT`, `FAIL_OPEN` | 264–781 | 2–554 | 0–725 |
| `STRICT`, `FAIL_CLOSED` | 99–200 | 544–701, all **503** | 708–729, all **503** |
| `LOCAL_SYNC`, `LOCAL_FALLBACK` | 314–382 | 0 | 0 |

- **A breaker opened on at least one gateway in 11 of the 12 `STRICT` bursts** (on all three in the 8
  `LOCAL_FALLBACK` and `FAIL_CLOSED` ones), and in none of the `LOCAL_SYNC` ones. The "next 6 s" column is its effect.
- With `LOCAL_FALLBACK` a burst admitted much less than before failure modes, when `STRICT` failed open and admitted
  516–749 (Phase 4 conditions, so only roughly comparable).
- `LOCAL_SYNC` was 86–145 above capacity plus refill with nothing decided without Redis, which is within what nodes
  can be holding. In Phase 4's runs that excess was 14–52; why it differs was not investigated.

**Just-started gateways**, 300 requests/s from the first request, 6,000 requests, three runs each. Every setup was
very slow in its first seconds (median up to several seconds, and with `FAIL_OPEN` some 502/504 from the proxy),
with and without a breaker, probably the laptop's low free memory (not verified). So these cannot be compared with
Phase 3's cold starts.

| Mode | Not decided by Redis | of those in seconds 10–20 |
|---|---|---|
| `STRICT`, breaker on | 2,339–3,251 | 158–270 |
| `STRICT`, breaker effectively off (alternating runs, same build) | 610–1,626 | 0 |
| `LOCAL_SYNC`, breaker on (run later, with more memory free) | 1,146–1,738, here **503** (`FAIL_CLOSED`) | 0 |

So at startup the breaker leaves **more** requests undecided, and for longer. In seconds 5–10 median latency was lower
with it (about 5–7 ms against 140–470 ms). (`STRICT` runs used `FAIL_OPEN` and `LOCAL_SYNC` runs `FAIL_CLOSED`, so that
an undecided request can be told apart.)

#### Tuning the breaker and timeout (after Phase 5)

Same laptop and setup. Every variant is a gateway startup setting, so no code changed. The bursts are the same as above,
all `STRICT` with `FAIL_CLOSED`, so that each request Redis did not decide is a 503; six per variant (two runs, order
rotated). Two sessions, each with the current settings as a control. In the frozen-Redis column, latency is for the
first 2 s after the freeze, before the breakers have opened.

| Session | Variant | Bursts that opened a breaker | Undecided in bursts, of 4,800 | In the next 6 s, of 5,400 | Frozen: p99 |
|---|---|---|---|---|---|
| 1 | 15 ms, the default then (20 calls; open 5 s) | 6 of 6 | 2,735 | 3,285 | 45–54 ms |
| 1 | timeout 50 ms | 5 of 6 | 1,786 | 2,433 | 126–129 ms |
| 1 | window of 100 calls | 5 of 6 | 2,326 | 2,822 | 63–65 ms |
| 1 | open for 1 s | 6 of 6 | 3,979 | 574 | 52–58 ms |
| 2 | 15 ms | 6 of 6 | 3,315 | 3,747 | 55–59 ms |
| 2 | timeout 100 ms | 1 of 6 | 246 | 240 | 220–225 ms |
| 2 | timeout 200 ms | **0 of 6** | **0** | **0** | 417–419 ms |

- Individual bursts vary a lot (40–714 undecided with the current settings in session 1), so small differences between
  the session 1 variants mean little.
- Opening for only 1 s shortens the damage after a burst but fixes nothing: it opened more often during warm-up (12
  times a run against 3 in session 1), and while Redis stayed frozen p99 was about 28 ms instead of 4 ms, because each
  round of trial calls waits out the timeout.
- With Redis healthy (the seconds before each freeze), p99 was no worse with longer timeouts (5.0–5.5 ms at 200 ms).
- A frozen Redis costs about **twice the timeout** until the breakers open, since a request makes two calls.

**Just-started gateways** (`STRICT`, `FAIL_CLOSED`, 300 requests/s, 6,000 requests, three runs each, order rotated;
results vary widely between runs):

| Timeout | Not decided by Redis, of 6,000 | Breaker openings, all three runs | 504 from the proxy, per run |
|---|---|---|---|
| 15 ms | 1,096–2,656 | 10 | 0 |
| 100 ms | 1–1,210 | 4 | 14–99 |
| 200 ms | 3–615 | 2 | 0–127 |

(A 503 never reaches the mock service; with longer timeouts more requests did, while it was still cold.)

**Outage test repeated with 200 ms**, Redis stopped and then frozen: `LOCAL_FALLBACK` admitted 99 as before, and none
of the 10,500 requests in either run got an unexpected status. In the first 2 s, p99 was 22 ms when stopped and 421 ms
(max 439) when frozen; after that about 3 ms. Redis decided `STRICT` again 5.4 s after the restart command and
0.9–1.0 s after the unfreeze command.

Not established: **why** calls take so long in a burst. The p99 of whole requests in a burst was 0.24–0.58 s on this laptop,
which runs everything on 12 threads, so delay inside the gateways rather than in Redis is a likely cause, but it was not measured;
other hardware may need a different timeout. Also not tested: larger bursts, combined settings, and a Redis that is
slow but answers within the timeout (the breaker would stay closed while each `STRICT` request waited up to about twice
the timeout).

**Outcome: the default command timeout is now 200 ms.** Checked with the rebuilt gateways and no timeout option: no
request of three more bursts, or of the 6 s after each, was left undecided; p99 was 5.4 ms with Redis healthy and
420 ms in the first 2 s of a freeze. Each node's breaker opened once in the first seconds of the warm-up, on
just-started gateways, and again for the freeze.

#### Docker Compose (Phase 6, step 4)

Checked on one laptop (Docker VM with 12 CPUs and about 7 GB), from an empty database. A functional check, not a load test.

| Check | Result |
|---|---|
| Start, images already built | all 12 containers up, health checks passing (about 50 s) |
| Prometheus | all 3 gateways `up`; a query through Grafana's data source returned them |
| Load balancer, 30 requests | 10 to each gateway, also after one gateway was recreated |
| One limit across 3 gateways (10, then 1 per second) | 13 of 60 requests admitted over 4.0 s |
| Both image mocks used | 7 and 6 of those 13 |
| Rule changed to 25 through the admin API | Prometheus showed the new version on all 3 after 4.3 s (it reads every 5 s); a new user got 27 of 40 over 2.9 s |
| Each gateway stopped in turn, 20 s of requests each (sent without a key, so 401 is expected) | all 249 got 401, no 502; the slowest took 2.07 s (nginx's 2 s connect timeout) |
| Gateway stopped, then started again | Prometheus showed it down, then up, with the current rules version |
| Client address | the mock saw the caller's real address; a made-up `X-Forwarded-For` was ignored, through nginx and straight to a gateway |
| Metrics from outside | port 9464 not reachable from the host; `/metrics` through the load balancer got 401 |
| Memory | about 1.45 GB for all containers, shortly after start, under almost no load |

Not checked: a gateway killed abruptly or stopped while holding long requests, a run longer than a few minutes, and
load.

#### The dashboard under load, a rule change and a Redis outage (Phase 6, step 5)

The Compose stack took about 114 requests/s for 6.5 minutes: admitted and over-limit users, a `LOCAL_SYNC` rule, a
leaky bucket, a `FAIL_CLOSED` rule and a bad API key. The per-IP rule was made very generous, as all requests came from
one address. Every panel's query, run against Prometheus over the whole period, returned data (and again after the
panels were adjusted), and the dashboard was checked in headless-browser screenshots. The laptop was short of memory
(0.4 GB free after the start).

| Event | What the dashboard showed |
|---|---|
| `free-images` changed from 10 (1/s) to 100 (20/s) | its drop ratio fell from 83% to 0; rejected decisions from 21/s to 1/s; all 3 gateways went from rules version 18 to 19 |
| Redis stopped for 60 s | all 3 breakers closed → open (one showed a half-open trial); Redis errors appeared as successful calls fell to 0; decisions without Redis appeared for every rule, about 14,000 in all |
| the same | about 4.7 responses/s with 5xx, the `FAIL_CLOSED` rule's 503s; sync lag rose to about a minute; fallback keys and tokens appeared in gateway memory |
| Redis started again | the breakers closed; decisions without Redis and sync lag went back to 0 |

In the first seconds, on just-started services, it also showed limiter p99 near 250 ms and downstream p95 above 1 s.
The gateway logs had 42 `ERROR` lines, all during the outage, each saying Redis was not connected or the breaker had
skipped the call. Not shown by this run: a stale gateway (all three applied the change) or a gateway going down.

#### What the metrics cost (Phase 6, step 5)

**Direct measurement** (`MetricsOverheadBenchmark`, two runs): the recording that one admitted, proxied request with
two `STRICT` checks causes.

| What | Result |
|---|---|
| Time, 1 thread | about 2.9–3.3 µs per request (single rounds 2.2–3.8) |
| Time, 12 threads doing nothing but record (worst contention) | about 6.0–7.4 µs per request on each thread |
| Memory allocated | about 2.6 KB per request |
| Building one scrape of the gateway's own metrics, 10 rules | about 1–1.4 ms (22 KB) |

**Whole gateway, with and without.** "Without" is a throwaway copy in which the gateway's own metrics record nothing
(JVM and web-server metrics stay in both). One gateway, Redis in Docker, one mock; 500 requests/s, each admitted after
two `STRICT` checks; 30 s warm-up, then 60 s measured; scraped every 5 s; 6 runs of each in two mirrored orders. Every
measured request got 200, and no breaker opened while measuring. Median of the 6 runs (lowest–highest):

| | With metrics | Without |
|---|---|---|
| p50, ms | 4.68 (4.48–4.87) | 4.61 (4.45–4.91) |
| p95, ms | 5.97 (5.56–6.32) | 6.03 (5.44–7.38) |
| p99, ms | 10.8 (7.2–17.5) | 10.4 (8.6–13.5) |
| Gateway CPU per request, µs | 2,178 (2,045–2,298) | 2,192 (2,068–2,216) |

**No difference is visible:** runs of the same kind differ by far more than the two medians do. By the direct
measurement, 3 µs is about 0.15% of the CPU time a request used. This comparison could not show a difference of a few
tenths of a millisecond at p50, or of a few ms at p99: after the first 3 runs of each, p99 looked worse with metrics
(median 15.1 against 9.4 ms), and the next 3 removed the gap. Not measured: higher rates, such as the design's
2,000–5,000 requests/s, `LOCAL_SYNC`, queued or rejected requests.

In the Linux containers, Prometheus's scrapes took about 16–18 ms (shortly after start, almost no traffic). On
Windows they took about 100–170 ms, also on an idle gateway and in the copy without metrics, so the gateway's own
metrics are not the reason; the cause was not investigated.

## Known limitations

- **The Compose setup is for one machine, not for production.** There is no TLS, Redis has no password, and Redis,
  PostgreSQL and nginx are single copies. No volume is set up to keep Prometheus's or Grafana's data across
  `docker compose down`. With Docker Desktop, requests from the host reach the load balancer from the Docker network's own address
  (`172.28.0.1`), so all of them share one per-IP limit.
- **The breaker can still open although Redis is healthy.** With the 200 ms timeout it did not in six bursts of 800,
  but just-started gateways still left 3–615 of 6,000 requests undecided (three runs); larger bursts and other
  hardware were not tested. While a node's breaker is open (at least 5 s), `LOCAL_FALLBACK` rules are held to its
  share (even if it gets most of the traffic), `FAIL_OPEN` requests pass, and `FAIL_CLOSED` ones get **503**.
  `LOCAL_SYNC` rules are affected once borrowed tokens run out.
- **The 200 ms timeout makes a frozen or slow Redis cost more.** Until the breakers open, a request can wait about
  0.4 s (two calls), and a request that is a later trial call about 0.2 s. A Redis that is slow but answers within
  200 ms would not open the breaker at all, so every `STRICT` request could keep waiting (not tested). The design's
  goal of under 10 ms p99 cannot hold while Redis calls are that slow.
- **`LOCAL_FALLBACK` is approximate.** A node's share starts unused whatever was already spent in Redis, so during an
  outage or a burst of timeouts the cluster can admit about one extra limit on top of what Redis admitted, plus
  refill; with a limit smaller than N, up to N. Uneven traffic is held to 1/N on the busy node. A node that has never
  reached Redis counts only itself and applies the **full** limit. In a `STRICT` leaky bucket, a few timed-out calls
  go to the local queue, which starts empty, so requests are briefly released faster than the rule's rate.
- **Limits resume later after an outage than before the breaker:** it may be nearly 5 s into its wait when Redis
  returns. In a test with one gateway, restarting Redis at 7 different points of that cycle, checks resumed 1.1–5.7 s
  after Redis was started (about 1.5 s before the breaker); 3 gateways took 5.5 s once.
- **`STRICT` is exact only while every Redis call answers within the command timeout**, which can fail with Redis
  healthy: on a freshly started gateway, and in a sudden burst on a warm one. Such a request is decided by its
  rule's `failure_mode`. Warming a node before it takes traffic would reduce this.
- While gateways are switching to a new rule (a few milliseconds apart in the measured runs), one may still apply
  the old parameters to the same Redis bucket another is already treating with the new ones.
- The admin API has no TLS and one shared token, so changes cannot be attributed to a person. Keep it off
  untrusted networks.
- During a Redis outage a revoked API key keeps working, and a rule made invalid by editing the database directly
  blocks all publishing, revocations included (details under "API keys" and "Publishing to Redis").
- **`LOCAL_SYNC` is not exact.** A burst can reach the capacity plus the tokens nodes hold (see "Decisions"), and it can
  refuse while another node holds unspent tokens. Tokens a node borrowed for a key it never hears from again are lost
  until the shared bucket refills; so are those held by a node that shuts down. With a small limit a node's share is a
  few tokens, so it saves few Redis calls; the same goes for keys each node rarely sees (measured above). It is meant
  for busy keys with high limits.
- A key held far over a limit that refills quickly makes each node ask Redis up to about once per refilled token.
  A minimum wait before asking again would cut those calls, at the price of admitting refilled tokens later; to be
  decided with load tests (Phase 7).
- Sliding-window and leaky-bucket rules need Redis (checked at startup). Their `cost` must be 1.
- A request held by a leaky bucket is lost if its node crashes. The proxy read timeout (10 s by default) and any load
  balancer timeout must exceed the longest wait of any leaky rule (up to 60 s).
- The Lua scripts take time from Redis, so their tests use short real waits and assert bounds; they are timing-based.
- A failed Redis call is handled by `failure_mode`; an error from anywhere else in the limiter gives the request a 500.
- Nothing alerts anyone: the design's optional alerts were left out. Prometheus collects the metrics only in the
  Compose setup.
- No test checks the dashboard against the metric names, so renaming a metric would leave a panel empty without a
  failure. Grafana picks series colours from rule names, so two rules can get similar colours.
- The proxy read timeout covers waiting for response headers, not a stall mid-body. `Location` headers are not rewritten.
- The path where a client's upload fails mid-request (400, not counted against the upstream) is implemented but untested.
- Real Tomcat answers TRACE with an empty 405 before the guard filter sees it; the guard's JSON 405 is covered by MockMvc tests only.

## Next: Phase 7 (hardening)

The development token issuer is done. Not done: load tests, tuning, a final check against the design's test list, and
tidying the documentation. The load tests should check the 200 ms command timeout again, ideally on hardware like the
deployment's, and need a way to measure the gateway's overhead alone for the design's latency goals.
