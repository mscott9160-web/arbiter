# Arbiter

Arbiter is an inference routing and cost attribution gateway. It classifies requests, selects a model tier, checks cacheability, measures inference resources, and writes an auditable ledger event.

## Quickstart (self-hosted, about 5 minutes)

Requirements: Docker with Compose v2.

```bash
git clone https://github.com/mscott9160-web/arbiter && cd arbiter
cp .env.example .env                       # set ARBITER_API_KEYS and ARBITER_POSTGRES_PASSWORD
cp config/arbiter.example.yml arbiter.yml  # choose providers and tiers
docker compose up -d --build --wait
```

Then call it with any OpenAI SDK, using a key from `ARBITER_API_KEYS`:

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $ARBITER_KEY" -H "Content-Type: application/json" \
  -d '{"model":"auto","messages":[{"role":"user","content":"hello"}]}' -i
curl -H "Authorization: Bearer $ARBITER_KEY" http://localhost:8080/v1/usage
```

**No API keys yet?** Run [Ollama](https://ollama.com) on the host, `ollama pull` a small model, and point a provider at it in `arbiter.yml`:

```yaml
  providers:
    - name: ollama
      type: openai-compatible
      base-url: http://host.docker.internal:11434/v1
  tiers:
    small: [ollama/<model>]
    medium: [ollama/<model>]
    large: [ollama/<model>]
```

Local models have no verified API price, so their requests are recorded as unpriced.

The stack runs the gateway, the classifier sidecar, Postgres with pgvector (ledger and semantic cache), and Redis (exact cache). Only the gateway port is published, bound to `127.0.0.1` by default. Put a TLS reverse proxy in front before exposing it (`ARBITER_BIND=0.0.0.0`).

## Operations

- **Health:** `GET /health` on the public port for a basic check. Liveness and readiness probes are on the management port (9090, internal only): `/actuator/health/liveness` and `/actuator/health/readiness`. Readiness goes `DOWN` when Postgres or Redis is unreachable, while liveness stays `UP`, so an orchestrator stops routing traffic without restarting the gateway.
- **Metrics:** Prometheus format at `:9090/actuator/prometheus`. Arbiter-specific series: `arbiter_requests_total{tier,provider,target,cache,stream}`, `arbiter_fallbacks_total`, `arbiter_request_duration_seconds`, `arbiter_cost_usd_total`, `arbiter_baseline_usd_total`, `arbiter_savings_usd_total`, `arbiter_unpriced_requests_total`, `arbiter_ledger_pending`, and `arbiter_ledger_dropped_total`. Prompts and tenant ids are never used as labels.
- **Upgrades:** pull new images (`docker compose pull && docker compose up -d`). Flyway migrates the ledger schema on startup.
- **Backups:** the ledger lives in the `postgres-data` volume. Back it up with `docker compose exec postgres pg_dump -U arbiter arbiter > arbiter.sql`. Redis holds only cache data and is not persisted.
- **Shutdown:** graceful. In-flight requests finish and pending ledger events are flushed.
- **Releases:** pushing a `vX.Y.Z` tag runs the full-stack smoke test, then publishes `ghcr.io/mscott9160-web/arbiter-gateway` and `arbiter-classifier` with version and `latest` tags.
- **Local development:** `make dev` starts only the dependencies with ports exposed on localhost (`compose.dev.yaml`); then run the gateway from Maven with `make gateway-pgvector`.

## Sprint 0 status

The repository currently contains the first contract slice:

- OpenAI-compatible request contract in `contracts/openapi.yaml`
- Ledger event contract in `schemas/ledger-event.schema.json`
- Executable contract checks in `scripts/contract_check.py`
- Java 21 Spring Boot gateway skeleton in `gateway/`
- Deterministic fake provider plus real OpenAI-compatible and Anthropic adapters
- SSE token streaming with TTFT and total-latency metrics
- Typed token cost calculator with fail-closed unknown-model behavior
- Asynchronous batched ledger writer with retry and store-owned idempotency
- Python FastAPI classifier sidecar with a small learned complexity model (no ML runtime) and a heuristic fallback
- Exact SHA-256 cache semantics with tenant namespaces and cache directives
- Semantic-cache deny-list with auditable reasons
- Opt-in cosine semantic-cache adapter with deterministic demo embeddings
- Cache-poisoning threshold evaluation generated at `bench/cache_precision.json`
- Offline smoke check in `scripts/smoke.py`
- Config-driven small/medium/large routing with provider fallback, and per-tenant API key auth
- Docker Compose self-hosting with health probes, Prometheus metrics, and a GHCR release workflow
- Postgres request ledger (Flyway-managed) with verified-only pricing, savings vs. a premium baseline, and `GET /v1/usage`
- Pricing values intentionally omitted until human-reviewed source evidence is supplied

## Providers, routing, and auth

The gateway speaks the OpenAI Chat Completions API, so existing OpenAI SDK clients work by changing `base_url` and `api_key`.

**Providers.** Configure them in `arbiter.yml` (copy `config/arbiter.example.yml`, or set `ARBITER_CONFIG_FILE`). Supported types:

- `openai-compatible`: OpenAI and anything that implements its API (Ollama, vLLM, Groq, OpenRouter, Together, Gemini's compatible endpoint)
- `anthropic`: the Anthropic Messages API, translated from OpenAI-style requests
- `fake`: deterministic offline responses (the default when no providers are configured, with a startup warning)

**Routing.** Clients choose with the `model` field:

| `model` | Behavior |
| --- | --- |
| `auto` | Classifier complexity picks `small`, `medium`, or `large`; `route_up` bumps one tier; `x_arbiter.min_quality_tier` (`standard`, `high`, `critical`) sets a floor |
| `small` / `medium` / `large` | That tier directly |
| `provider/model` | Pinned to one target, no routing or fallback |

**OpenAI API coverage.** Requests pass through close to verbatim: content-part arrays (text and `image_url`), `tools`/`tool_choice`/`parallel_tool_calls`, tool calls and tool results, `response_format`, `stop`, `top_p`, `seed`, `user`, and `max_completion_tokens`. Responses and streams return `tool_calls` (streamed as OpenAI-style deltas) and the real `finish_reason`. The Anthropic adapter translates tools, tool turns, images (base64 data URLs and https URLs), `stop` and `top_p`; requests using features Anthropic has no equivalent for (`response_format`, `logprobs`, `logit_bias`, audio, legacy `functions`) skip Anthropic targets, and the gateway returns `422` if no target in the tier can serve them. `n` must be 1.

Each tier is an ordered list of targets. The gateway falls back to the next target only on retryable failures (timeouts, connection errors, 408, 409, 429, 5xx). Client errors such as an oversized prompt return `400` without trying other targets. Streams fall back only before the first token, so a response never mixes two models. Responses carry `x-arbiter-tier`, `x-arbiter-provider`, `x-arbiter-model`, and `x-arbiter-fallback-from` when a fallback happened; streams report the serving provider, model, and token usage in the final `arbiter_metrics` event.

**Auth.** Auth is on by default and the gateway refuses to start without keys. Set `ARBITER_API_KEYS=tenant:key[,tenant:key]` with keys of at least 24 characters (`openssl rand -hex 24`). Clients send `Authorization: Bearer <key>`. The tenant bound to the key scopes caching and attribution; any `x_arbiter.tenant_id` in the request body is ignored when auth is on. `/health` stays open. Use `ARBITER_AUTH_ENABLED=false` only for local development.

```python
from openai import OpenAI

client = OpenAI(base_url="http://localhost:8080/v1", api_key="<your arbiter key>")
reply = client.chat.completions.create(model="auto", messages=[{"role": "user", "content": "hi"}])
```

## Budgets and limits

- **Per-request budget:** `x_arbiter.max_cost_usd` is a hard ceiling checked before any provider is called. For each target, the gateway prices a deliberately high estimate of the prompt (about bytes / 3, plus a fixed allowance per image) plus the output cap at that target's verified rate. Targets that could exceed the budget, or that have no verified price, are skipped. If the request sets no `max_tokens`, the gateway sets the largest value that fits (at most 4096). If no target fits, the response is `402` and nothing is spent. Cache hits are free and always allowed.
- **Rate limit:** `arbiter.limits.requests-per-minute` per tenant, with optional per-tenant overrides; `429` with `Retry-After`. Each gateway replica enforces its own bucket.
- **Daily spend cap:** `arbiter.limits.daily-spend-usd` per tenant (UTC day, priced cost from the ledger); `402` once reached. It reads the ledger every `spend-check-interval` (default 15s), so it can overshoot by what is spent within that window.

```yaml
arbiter:
  limits:
    requests-per-minute: 120
    daily-spend-usd: 25.00
    tenants:
      batch-jobs: {requests-per-minute: 600, daily-spend-usd: 200.00}
```

Errors use the OpenAI shape, `{"error":{"message","type","code"}}`, so SDKs show the reason (for example `insufficient_quota` / `budget_exceeded` for 402 and `rate_limit_error` for 429).

## Cost ledger and usage reporting

Every served request (including cache hits and streams) is written to the `request_events` ledger in Postgres. Writes are batched off the request path through a bounded queue, so a database outage never slows or fails client requests; if the queue fills, events are dropped and logged. Flyway applies `ledger/migrations` at startup, so the gateway fails fast if Postgres (with pgvector) is unreachable. Set `ARBITER_LEDGER_ENABLED=false` to run without a database.

**Pricing.** Costs come only from a human-reviewed pricing file (`ARBITER_PRICING_FILE`, template in `config/pricing/pricing.example.yml`). Only rates marked `status: verified`, with an https `source_url` and a `retrieved` date, are used. Prices are quoted decimal strings. Requests on a model without a verified rate are recorded as `unpriced` instead of guessed.

**Savings.** Each event stores the actual cost, a baseline estimate of the same tokens on the large tier's primary model ("send everything to the premium model"), and the difference. Cache hits cost nothing. Token counts differ between model tokenizers, so the baseline is an estimate.

**Report.** `GET /v1/usage` returns totals for the caller's tenant (from the API key):

```bash
curl -H "Authorization: Bearer $ARBITER_KEY" \
  "http://localhost:8080/v1/usage?from=2026-12-01&to=2026-12-15&group_by=model"
```

`group_by` is `none`, `model`, `tier`, `provider`, or `day`; the window defaults to the last 30 days (max 366, `to` exclusive). Each row reports requests, cache hits, fallbacks, prompt and completion tokens, `cost_usd`, `baseline_usd`, `savings_usd`, `savings_pct`, and `unpriced_requests`.

## Local validation

Requirements: Python 3.11+ and GNU Make, or run the underlying command directly on Windows:

```powershell
python scripts/smoke.py
```

With Make available:

```text
make smoke
```

The gateway test requires Java 21 and Maven:

```powershell
mvn -f gateway/pom.xml test -B
```

It starts the WebFlux application on a random port and verifies `GET /health`.

The current gateway slice verifies local requests through the fake provider. Streaming emits OpenAI-compatible `data:` chunks, a final `arbiter_metrics` event with `ttft_ms` and `total_ms`, and `data: [DONE]`. Cost is computed only from the verified pricing file; requests on models without a verified rate are recorded as `unpriced` rather than zero (see Cost ledger and usage reporting).

The cost calculator accepts versioned pricing rates at runtime, accounts for cached prompt tokens separately, and rejects unknown models. Its test fixture uses synthetic rates only; no synthetic rates are committed as production pricing.

The classifier sidecar is in `classifier-svc/`. Run its tests with `python -m pytest -q classifier-svc/tests`. By default it scores prompts with a small learned model (ridge regression over words, phrases and structural signals, shipped as a 16 KB JSON file and scored in plain Python), and flags scores just below a tier threshold as `route_up` so the gateway pays for the next tier when it is unsure. On the held-out routing eval set it ranks a hard prompt above an easy one 99% of the time (the old heuristic: 66%) and sends no hard prompt to the small tier. See `classifier-svc/README.md` for how it is trained and its limits; `ARBITER_CLASSIFIER_MODE=heuristic` restores the old scorer.

The gateway calls the classifier at `ARBITER_CLASSIFIER_URL` (default `http://localhost:8001`). Classification metadata is copied into response headers. If the sidecar is unavailable, the gateway returns `503` rather than inventing a complexity score.

The exact cache uses an in-memory adapter by default for deterministic offline tests. To activate the shared Redis adapter, set `SPRING_PROFILES_ACTIVE=redis` (the Compose stack does this); the gateway then uses `ARBITER_REDIS_URL` and `ARBITER_CACHE_TTL_SECONDS` (default `3600`). Redis stores a tenant index so explicit tenant invalidation removes the associated entries.

Semantic-cache eligibility is evaluated before any future vector lookup. The gateway denies temperature above `0.3`, current/date-sensitive prompts, tool calls, `code_execution`, and `math`, and exposes the reason in `x-arbiter-semantic-cache`. Exact caching remains independent of this safety gate.

The in-memory semantic adapter is enabled with `SPRING_PROFILES_ACTIVE=semantic`. The database-backed adapter is enabled with `SPRING_PROFILES_ACTIVE=pgvector` and uses the classifier sidecar's `/embed` endpoint plus the `semantic_cache_entries` pgvector table. Both remain reference paths until measured embeddings and cache-poisoning evaluation support production use.

With Docker Postgres and the classifier running, start the database-backed gateway with `make gateway-pgvector`. The profile defaults to Docker Postgres at `127.0.0.1:15432`; override `ARBITER_POSTGRES_*` only when using a different database.

The cache-poisoning harness runs with `make cache-eval` and regenerates the checked-in benchmark artifact. The shipped demo threshold has zero false hits on the held-out near-miss set; this result applies only to the demo embedding version named in the artifact.

The ledger writer batches events, retries transient store failures, and requires the durable store to deduplicate by `request_id`. The current slice tests the writer against an in-memory store; Postgres persistence and restart-safe delivery are still pending.

The Postgres Compose service applies `ledger/migrations/V1__create_request_events.sql` on first initialization. The migration creates a UUID primary key on `request_id` and stores the complete event as JSONB.

Compose publishes Postgres on host port `15432` to avoid colliding with an existing local PostgreSQL service on `5432`. Use `127.0.0.1:15432` for gateway connections.

The smoke check is deterministic and does not call a paid provider, AWS, or a local model.

## Locked architecture

- Gateway: Java 21 and Spring Boot WebFlux
- ML sidecar: Python 3.12 and FastAPI
- Ledger: Postgres 16 with TimescaleDB
- Cache: Redis 7 and pgvector
- Serving: vLLM with a documented GPU attribution model
- Telemetry: OpenTelemetry, Prometheus, and DCGM exporter
- Deployment: Terraform, Helm, and EKS

Pricing and savings claims must be generated from the request ledger. No unverified number belongs in the pricing configuration or README.
