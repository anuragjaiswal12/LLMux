# LLMux

Self-hosted, OpenAI-compatible LLM gateway in Java 21 and Spring Boot.

Teams call LLMux exactly like the OpenAI API. LLMux forwards each request to an LLM provider and returns the answer in the OpenAI format, so any OpenAI SDK works by changing only `base_url`.

> **Status: in development.** Providers, models and routes live in PostgreSQL and are reloaded every 30 seconds, so routing changes need no restart. Every `/v1` request needs a virtual API key, and each key has its own requests-per-minute and tokens-per-minute limits and a spending budget that it cannot go over. An admin can change a key's limits through the API, and they apply to its next request. Responses can be streamed token by token, and every stream is billed for what it actually used, even when the client hangs up halfway.
> When a provider fails, the same model is answered by the next provider in its route list, and a circuit breaker stops LLMux from calling a provider that is down.
> Every request is recorded: a usage event goes through Kafka into PostgreSQL without slowing the response, so a key's spend survives a Redis restart.
> Coming next: response caching, encrypted provider secrets and more providers.

## Tech stack

- Java 21, Spring Boot 4, virtual threads (one per open stream)
- PostgreSQL with Flyway migrations, accessed through `JdbcClient`
- Redis for rate-limit counters and budgets, updated atomically by Lua scripts
- Kafka (single node, KRaft) to carry one usage event per request to PostgreSQL
- jtokkit to count streamed tokens when a provider doesn't report usage
- Resilience4j for retries and one circuit breaker per provider
- Ollama for free local models; WireMock as a provider that always fails, to show the fallback
- Docker Compose for local infrastructure; Testcontainers and WireMock for integration tests

## How routing works

```
Client ──► LLMux ──► ModelRegistry (in memory) ──► provider adapter ──► Ollama / OpenAI / ...
                          ▲
                          │ reloads every 30 s
                     PostgreSQL: providers, models, model_routes, pricing
```

- **Providers** hold connection settings as JSON (`base_url`, ...) and an auth scheme.
- **Models** are the names clients send, such as `llama3.2:1b`.
- **Routes** map a model to a provider, with a priority and the provider's own model name. A model can have several, tried in priority order (see [Provider fallback](#provider-fallback)).
- **Pricing** is versioned: a price change is a new row, and history is never overwritten. Prices are in micro-USD per million tokens (`2500000` = $2.50 per 1M). A route with no price is skipped, and a model with no priced route is refused, because its cost can't be budgeted.

Requests never query the database for routing; they read an in-memory snapshot.

## Provider fallback

LLMux tries a model's routes in priority order until one answers. The client doesn't notice, except for a header that says which provider it was:

```
x-llmux-provider: ollama
```

What happens next depends on the failure:

| Failure | Retried on the same provider | Next provider tried | Counts against the breaker |
|---|---|---|---|
| 5xx, 408, connection failure | Once, after 200 ms | Yes | Yes |
| Timeout | No, it has already cost too much time | Yes | Yes |
| 429, 401, 403, 404 | No | Yes | No, the provider is up |
| 400, 413, 422 | No | No: returned to the client | No |

**Circuit breaker.** Each provider has its own. Once at least 5 requests in 10 seconds have reached a provider and half or more of them failed, LLMux skips it for 30 seconds, then lets one trial request through. If that succeeds, the breaker closes; if it fails, the provider is skipped for another 30 seconds. A request that succeeds on its retry counts as one success.

**Budget.** The hold covers the most expensive route, because any of them may end up answering. The key pays the price of the provider that did.

**Streams** can switch provider only before the first chunk. After that the client already has part of an answer, and another provider would start a different one, so a failure ends the stream with an error event.

| Setting | Default | Meaning |
|---|---|---|
| `llmux.fallback-window` | `150s` | No new provider call starts after this |
| `llmux.retry.max-attempts` | `2` | The first call plus one retry |
| `llmux.retry.backoff` | `200ms` | Wait before the retry |
| `llmux.circuit-breaker.window` | `10s` | How far back failures count |
| `llmux.circuit-breaker.min-calls` | `5` | Fewer calls than this never open the breaker |
| `llmux.circuit-breaker.failure-rate` | `50` | Percent of failed calls that opens it |
| `llmux.circuit-breaker.open-for` | `30s` | How long the provider is skipped |

Limits to know: breakers are per LLMux instance, not shared between instances. A provider that times out may still bill you for an answer that never arrived. A provider that sends headers but no chunks isn't replaced: the stream ends with `504` at its deadline.

## Virtual keys

Clients never use a provider's real key. They send a **virtual key** (`sk-llmux-...`), which LLMux checks on every `/v1` request:

- Unknown, revoked or expired key → `401`
- Model not in the key's allowlist → `403` (a key with no allowlist may use every model)

Keys are random (256 bits) and shown **once**, when created. The database stores only the SHA-256 hash, plus a short display prefix such as `sk-llmux-Ab3x`.

Admin calls (`/api/**`) use a separate **admin key**:

| Setting | Env variable | Default |
|---|---|---|
| `llmux.admin-key` | `LLMUX_ADMIN_KEY` | none: if unset, every `/api` request is rejected. The `dev` profile uses `dev-admin-key`. |
| `llmux.key-prefix` | `LLMUX_KEY_PREFIX` | `llmux` |

### Branding the keys

Set `LLMUX_KEY_PREFIX` to your own name: `acme` gives keys that start with `sk-acme-`. Use 1-12 characters of letters, digits or `_`. Keys issued earlier keep working after a change, because the lookup hashes the whole key and never checks the prefix.

## Rate limits

Each key has two limits, set when the key is created: **requests per minute** (`rpmLimit`) and **tokens per minute** (`tpmLimit`).

Before a request goes to the provider, LLMux estimates how many tokens it can use: the prompt's size plus `max_tokens`. It then checks and counts both limits in Redis with a single Lua script. Redis runs the script as one atomic step, so parallel requests can't slip past the limit together. When the reply arrives, the estimate is replaced with the real token count from the provider's `usage`. The window is one minute, starting at the key's first request.

If a request doesn't set `max_tokens`, LLMux sets it to 1024 and sends that to the provider, so a reply can never be longer than what was counted and budgeted. `max_completion_tokens`, which newer OpenAI SDKs send, is accepted as the same setting.

Every response carries the key's current state, using OpenAI's header names:

```
x-ratelimit-limit-requests: 60
x-ratelimit-limit-tokens: 100000
x-ratelimit-remaining-requests: 57
x-ratelimit-remaining-tokens: 96880
```

- Over either limit → `429 rate_limit_exceeded`, with `Retry-After` set to the seconds until the window resets. The OpenAI SDKs retry 429s and honour this header.
- A single request whose estimate is bigger than the key's whole TPM limit → `429 request_too_large`, without `Retry-After`, because waiting won't help. Lower `max_tokens` or shorten the prompt.

Tip: the full `max_tokens` counts toward TPM until the reply arrives, so set it close to the answer length you expect. A key with a TPM of 10,000 that sends `max_tokens: 4000` can only have two requests in flight at once.

## Budgets

Each key has a spending limit (`budgetLimitMicros`, in micro-USD: `5000000` = $5). LLMux guarantees a key can't spend more than that, even with many requests in flight at once. It works in two steps around every provider call:

1. **Reserve.** Before the call, LLMux works out the most the request could cost: every prompt byte counted as a token (a token is always at least one byte) plus the full `max_tokens`, at the price of the model's most expensive route. A Lua script checks `spent + reserved + cost ≤ limit` and holds that amount, all in one atomic step. If it doesn't fit, the request gets `402 insufficient_quota` and never reaches the provider.
2. **Settle.** After the call, the hold is removed and the real cost, from the provider's `usage`, is added to `spent` at the answering provider's price. If every provider fails, the whole hold is given back. If a non-streaming response has no `usage`, the full hold is charged, because the real cost can't be known. Streams are billed by their own rules (see [Streaming](#streaming)).

If the gateway crashes between the two steps, the hold expires after `llmux.reservation-ttl` (5 minutes) and is released on the key's next request. Until then, that money can't be used.

Every response says how much of the budget is left, in micro-USD, counting other requests still in flight as used. A `402` carries it too:

```
x-llmux-budget-remaining: 4998766
```

On a stream, the headers go out before the real cost is known, so the value there is what's left with this request's worst case still held: the real figure afterwards is the same or higher.

The budget lives in Redis, in a hash per key:

```bash
docker compose exec redis redis-cli HGETALL "budget:{2}"   # use the key's id
# limit 5000000, spent 1234, reserved 0, ...
```

Things to know:

- **Reservations are worst case.** A request without `max_tokens` reserves for a 1024-token reply, even if the real reply is ten tokens. Near the end of a budget, that means `402` arrives while some money is left over: no request's worst case fits anymore. Setting `max_tokens` close to the reply you expect lets a key use more of its budget.
- **`402`, not `429`.** OpenAI itself returns `429 insufficient_quota` when credit runs out, and the OpenAI SDKs retry 429s automatically. Retrying can't help when the budget is gone, so LLMux uses `402` and keeps OpenAI's `type`.
- **Spend survives a Redis restart.** The usage pipeline adds every charge to PostgreSQL (see [Usage tracking](#usage-tracking)), and a key's budget is loaded from there on its first request after a restart. Charges that hadn't reached PostgreSQL by then are not counted.
- **A call that outlives the TTL can overshoot.** If a provider call takes longer than `llmux.reservation-ttl`, its hold is released and other requests may spend that money; the slow call is still charged when it finishes, because the provider bills it either way. The TTL is set well above the provider timeout (120 s), and no new provider call starts after `llmux.fallback-window`, so this only happens if the gateway stalls.

## Streaming

Send `"stream": true` and LLMux forwards the provider's tokens as server-sent events the moment they arrive, in OpenAI's chunk format. The OpenAI SDKs work unchanged (`stream=True`).

Every check (key, allowlist, model, price, rate limit, budget) runs before the first byte, and LLMux waits for the provider's first chunk before it sends any headers. A failure up to that point is a normal `4xx` or `5xx` response. Once the stream has started, the status is already `200`, so a later failure arrives as a final error event in OpenAI's error shape, which the OpenAI SDKs raise as `APIError`:

```
data: {"error":{"message":"The provider failed during the stream","type":"provider_error","code":"provider_error"}}
```

**Usage.** LLMux always asks the provider for token usage, because that's what the stream is billed from. The client sees the final usage chunk only if it asked for it with `"stream_options": {"include_usage": true}`; otherwise that chunk is dropped, since its empty `choices` breaks clients that read `chunk.choices[0]`.

**Billing.** Each stream is charged exactly once, however it ends:

| How the stream ends | What is charged |
|---|---|
| Finishes normally | The provider's reported usage |
| Finishes, but the provider sent no usage | A count of the prompt and the streamed text |
| The client hangs up, the provider fails, or the deadline passes | A count of what was streamed until then |
| Nothing was streamed yet | Nothing: the hold is released |

The count uses jtokkit's `o200k_base` tokenizer for every model, so for non-OpenAI models it's an estimate. It never exceeds the request's reservation, so the budget guarantee still holds.

**Deadline.** A stream can run for at most `llmux.stream-timeout` in total. After that it ends with a `timeout` error event, and what was streamed is charged. If no chunk has arrived by then, the response is a `504` and nothing is charged. The deadline must be shorter than `llmux.reservation-ttl`, or a long stream's hold could expire while it runs; LLMux refuses to start otherwise.

| Setting | Default |
|---|---|
| `llmux.stream-timeout` | `4m` |
| `llmux.reservation-ttl` | `5m` |

Limits to know: if a provider sends no usage, or the stream is cut off, the count can be slightly below what the provider bills (its chat template adds tokens LLMux can't see). Events split over several `data:` lines aren't supported; OpenAI, Ollama and Azure always send one line per event.

## Usage tracking

Every request that passes the key check and body validation is recorded, whether it was answered, failed or rejected. The request only hands an event to Kafka; a consumer in the same app writes it to PostgreSQL a moment later:

```
request ──► settle in Redis ──► response
   │
   └──► Kafka: llmux.usage ──► consumer ──► usage_logs (one row per request)
                                       └──► virtual_keys.budget_spent_micros
```

Redis decides whether a request may spend; PostgreSQL keeps the permanent record. Each row holds the request id, key, team, model, provider, tokens, cost, latency and a `status`: `success`, or the error type, such as `rate_limit_exceeded` or `client_disconnected`. Requests that weren't charged have a cost of 0. Prompts and answers are never stored.

Requests with a missing or invalid key (`401`), and bodies that fail validation, are not recorded.

Look up one key's requests, newest first:

```bash
curl -s "localhost:8080/api/usage/logs?keyId=1&from=2027-01-01T00:00:00Z&limit=20" -H "$ADMIN"
```

| Parameter | Default | Meaning |
|---|---|---|
| `keyId` | required | The key's id |
| `from` | 7 days before `to` | Start of the period, included |
| `to` | now | End of the period, not included |
| `limit` | `100` | At most `1000` |

Send dates in UTC with a `Z`: in a URL, the `+` in `+05:30` is read as a space.

**When something fails:**

| What fails | What happens |
|---|---|
| Kafka is down | Requests still succeed, up to about 1 second slower. The event is written to the error log as JSON (`Usage event not sent`), so it can be put back by hand |
| Kafka delivers an event twice | It is saved and charged once: `request_id` is unique, and the row and the spend are written in one transaction |
| PostgreSQL is down | The consumer retries every 5 seconds until it's back; events wait in Kafka |
| An event can't be read, or PostgreSQL rejects it | It moves to the `llmux.usage.dlt` topic, and the next event is processed |

To put a lost event back, send its JSON from the log to the topic. Sending it twice does no harm:

```bash
echo '{"requestId":"...", ...}' | docker compose exec -T kafka \
  /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic llmux.usage
```

In Git Bash on Windows, put `MSYS_NO_PATHCONV=1` before `docker`, or it rewrites the `/opt/...` path.

Limits to know: an event still in memory when LLMux crashes is lost. Until a lost event is put back, PostgreSQL shows less spend than Redis. `usage_logs` has no cleanup job yet, and a client that keeps retrying a `429` adds a row for every attempt.

## Changing a key's limits

`PUT /api/keys/{id}` replaces a key's budget, RPM and TPM. Send all three:

```bash
curl -s -X PUT localhost:8080/api/keys/3 -H "$ADMIN" -H "$JSON" \
  -d '{"budgetLimitMicros":10000000,"rpmLimit":60,"tpmLimit":100000}'
```

The change applies to the key's next request, with no restart. LLMux writes PostgreSQL first, then the budget limit in Redis; if the second step fails, the call returns `500` and sending the same `PUT` again fixes it. A budget below what the key has already spent is allowed: every new request then gets `402`, which freezes the key. Spend itself can't be edited.

## Run it locally

**Requirements:** Java 21, Docker, Python 3 (for the demo)

**1. Start PostgreSQL, Redis, Kafka, Ollama and WireMock, and pull the models**

```bash
docker compose up -d
docker compose exec ollama ollama pull llama3.2:1b
docker compose exec ollama ollama pull qwen2.5:0.5b
```

**2. Start LLMux**

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

On startup, Flyway creates the schema, and the `dev` profile seeds two providers. `llama3.2:1b` goes to WireMock first, which always returns `503`, and falls back to Ollama; `qwen2.5:0.5b` goes straight to Ollama. Outside the `dev` profile, set `LLMUX_ADMIN_KEY` first.

Check it's running (`db` and `redis` should be `UP`):

```bash
curl http://localhost:8080/actuator/health
```

**3. Create a team and a key**

```bash
ADMIN="Authorization: Bearer dev-admin-key"
JSON="Content-Type: application/json"

# Create a team
curl -s -X POST localhost:8080/api/admin/teams -H "$ADMIN" -H "$JSON" -d '{"name":"demo"}'

# Create a key that may only use llama3.2:1b (copy "key" from the response; it is shown once)
curl -s -X POST localhost:8080/api/keys -H "$ADMIN" -H "$JSON" \
  -d '{"teamId":1,"budgetLimitMicros":5000000,"rpmLimit":60,"tpmLimit":100000,"allowedModels":["llama3.2:1b"]}'

export KEY=sk-llmux-...paste...
```

`budgetLimitMicros` is in micro-USD: `5000000` is $5. Leave `allowedModels` out to allow every model. `expiresAt` (for example `"2027-01-31T00:00:00Z"`) is optional too.

**4. Send a chat request**

```bash
curl -i http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "$JSON" \
  -d '{"model":"llama3.2:1b","messages":[{"role":"user","content":"Say hi"}],"max_tokens":50}'
```

`-i` shows the `x-ratelimit-*`, `x-llmux-budget-remaining`, `x-llmux-provider` and `x-request-id` headers. The provider is `ollama`: WireMock was tried first and failed, which the LLMux log shows. After five such requests within 10 seconds, the log also shows WireMock's circuit breaker opening. Asking for `qwen2.5:0.5b` with this key returns `403`.

To stream the answer instead, add `"stream":true`. `-N` stops curl from buffering, so the chunks appear as they arrive:

```bash
curl -N http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "$JSON" \
  -d '{"model":"llama3.2:1b","stream":true,"messages":[{"role":"user","content":"Count from 1 to 20"}]}'
```

On Windows, run this in Git Bash, or call `curl.exe` explicitly: in PowerShell, `curl` is an alias for `Invoke-WebRequest`, which waits for the whole response.

**5. See the rate limit**

Create a second key with `"rpmLimit":2` (as in step 3) and call it three times in a row. The first two return `200`; the third returns `429` with a `Retry-After` header. The counters are visible in Redis, and the key disappears when the window ends:

```bash
docker compose exec redis redis-cli HGETALL "rl:{2}"   # use the key's id
docker compose exec redis redis-cli TTL "rl:{2}"       # seconds left; -2 once the window has reset
```

**6. See the budget run out**

The `dev` profile gives both models made-up prices: $0.10 per 1M input tokens and $0.20 per 1M output tokens on Ollama, and three times that on WireMock. Create a third key with a tiny budget, `"budgetLimitMicros":640` (as in step 3), set `KEY` to it, and send a few requests:

```bash
for i in 1 2 3 4 5 6; do
  curl -s -o /dev/null -w "request $i: %{http_code}\n" localhost:8080/v1/chat/completions \
    -H "Authorization: Bearer $KEY" -H "$JSON" \
    -d '{"model":"llama3.2:1b","messages":[{"role":"user","content":"hi"}]}'
done
```

The first few return `200`, then `402`. Each request reserves about 620 micros, for a possible 1024-token reply at WireMock's price, but costs only a few at Ollama's, so the `402` arrives while most of the budget is still unspent (see [Budgets](#budgets)). Look at the numbers in Redis:

```bash
docker compose exec redis redis-cli HGETALL "budget:{3}"   # use the key's id
```

`reserved` is back to `0`, because every request has settled, and `spent` is the total of the real costs.

Now raise the budget without creating a new key (use the key's id; the request must also send its RPM and TPM):

```bash
curl -s -X PUT localhost:8080/api/keys/3 -H "$ADMIN" -H "$JSON" \
  -d '{"budgetLimitMicros":5000000,"rpmLimit":60,"tpmLimit":100000}'
```

Run the loop again: every request returns `200`, and `HGETALL` shows the new `limit`.

**7. See the recorded usage**

```bash
curl -s "localhost:8080/api/usage/logs?keyId=3" -H "$ADMIN"     # use the key's id
```

The answered requests have the status `success` and a cost; the `402`s from step 6 show `insufficient_quota` and a cost of 0. Each `requestId` is the `x-request-id` the client got.

**8. Revoke the key**

```bash
curl -s -X POST localhost:8080/api/keys/1/revoke -H "$ADMIN"
```

Use the key's `id` from the create response. The next request with that key returns `401`.

**9. Use the OpenAI Python SDK**

```bash
python -m venv .venv
source .venv/bin/activate        # Windows: .venv\Scripts\activate
pip install -r demo/requirements.txt
export LLMUX_KEY=sk-llmux-...    # a key that is not revoked
python demo/chat.py
```

The only change from calling OpenAI directly:

```python
client = OpenAI(base_url="http://localhost:8080/v1", api_key="sk-llmux-...")
```

To see streaming:

```bash
python demo/stream.py
```

The tokens print as they're generated, followed by the token usage. Run it again and press Ctrl+C halfway: the key is still charged, for the tokens streamed until then, and its hold is released:

```bash
docker compose exec redis redis-cli HGETALL "budget:{1}"   # use the key's id; reserved is back to 0
```

**10. Change routing without a restart**

```bash
docker compose exec postgres psql -U llmux -d llmux \
  -c "update llmux.model_routes set is_active = false where provider_model_name = 'llama3.2:1b'"
```

This turns off both of the model's routes. Within 30 seconds, requests for `llama3.2:1b` return 400. Set `is_active = true` to bring it back.

### Reset the local database

```bash
docker compose rm -s -f postgres
docker volume rm llmux_postgres-data     # check the exact name with: docker volume ls
docker compose up -d postgres
```

Avoid `docker compose down -v`: it also deletes the `ollama-data` volume and the pulled models.

## Run the tests

```bash
./mvnw clean test
```

Docker must be running, but the Compose stack doesn't need to be: Testcontainers starts its own PostgreSQL 17, Redis 7.4 and Kafka 4.4 for the test run. The suite includes two concurrency tests:

- 50 requests at the same moment through a key limited to 10 per minute: exactly 10 get through.
- 100 requests at the same moment against a budget that fits 10 worst-case holds, run 10 times: the key never spends more than its limit, every charge is counted exactly once, and every hold is released.

Budget tests against a real Redis cover reserving, `402`, settling, releasing, a crashed call's hold being released after its TTL, expired reservations being released only once, and a changed limit reaching Redis.

Streaming tests run LLMux on a real port against a WireMock provider: a stream with usage, a stream without it, a client that hangs up halfway, a stream that passes its deadline, a fallback before the first chunk, and a provider that breaks off after it. Each one checks both what the client receives and what the key is charged.

Fallback tests cover which errors are retried, passed to the next provider or returned to the client, and which price is charged. One end-to-end test opens a breaker with five failures, reloads the routing table to prove the breaker survives it, then lets the provider recover and checks that it's used again.

Usage tests run the whole path from a request to PostgreSQL with only the provider faked: spend survives a Redis wipe, a duplicate event is charged once, and a failed request is saved at no cost. Others cover Kafka being down, events being retried while PostgreSQL is down, and unreadable events moving to the dead-letter topic.

## API

| Method | Path | Who | Description |
|---|---|---|---|
| POST | `/v1/chat/completions` | Virtual key | OpenAI-compatible chat; `"stream": true` streams it |
| POST | `/api/admin/teams` | Admin key | Create a team |
| POST | `/api/keys` | Admin key | Create a key; the raw key is returned once |
| PUT | `/api/keys/{id}` | Admin key | Change a key's budget, RPM and TPM |
| POST | `/api/keys/{id}/revoke` | Admin key | Revoke a key |
| GET | `/api/usage/logs` | Admin key | One key's recorded requests, newest first |
| GET | `/actuator/health` | Anyone | Health check, including the database and Redis |

Errors use OpenAI's error shape, so OpenAI SDKs raise proper exceptions:

```json
{"error": {"message": "This API key has been revoked", "type": "invalid_api_key", "code": "invalid_api_key"}}
```

Every response, errors included, carries an `x-request-id`. The gateway's log lines for that request show the same id, so quote it when reporting a problem.

| Status | `type` | When |
|---|---|---|
| 400 | `model_not_found` | The model doesn't exist or has no active provider |
| 400 | `invalid_request_error` | The request body failed validation (for example, `max_tokens` below 1), the provider rejected the request, or `from` is not before `to` on `/api/usage/logs`; the message gives the reason |
| 401 | `invalid_api_key` | Missing, unknown, revoked or expired virtual key |
| 401 | `invalid_admin_key` | Missing or wrong admin key on `/api` |
| 402 | `insufficient_quota` | The key's budget can't cover this request's worst-case cost |
| 403 | `model_not_allowed` | The key's allowlist doesn't include the model |
| 404 | `key_not_found` | No key with that id (changing or revoking a key) |
| 429 | `rate_limit_exceeded` | The key is over its RPM or TPM limit; `Retry-After` says when to retry |
| 429 | `request_too_large` | The request alone needs more tokens than the key's TPM limit |
| 500 | `pricing_not_configured` | None of the model's providers has a price yet; an admin must add one |
| 502 | `provider_error` | Every provider for the model failed |
| 503 | `provider_unavailable` | Every provider's circuit breaker is open, so nothing was called |
| 504 | `timeout` | A stream got no first chunk within `llmux.stream-timeout` |

On a stream that has already started, two more errors can arrive as a final event instead of a status code:

| `type` | When |
|---|---|
| `provider_error` | The provider failed or closed the connection mid-stream |
| `timeout` | The stream ran longer than `llmux.stream-timeout` |

## Roadmap

- [x] v0.1: OpenAI-compatible proxy to Ollama
- [x] v0.2: Virtual API keys and database-driven routing
- [x] v0.3: Per-key RPM/TPM rate limits (Redis + Lua)
- [x] v0.4: Reserve-and-settle budget engine (Redis + Lua)
- [x] v0.5: Budget proven under 100 parallel requests, limits editable through the API
- [x] v0.6: SSE streaming on virtual threads; every stream billed exactly once, even when cut off
- [x] v0.7: Multi-provider fallback with retries and circuit breakers, for normal and streaming calls
- [x] v0.8: Kafka usage pipeline into PostgreSQL: every request recorded, spend survives a Redis restart
- [ ] v1.0: Docker image, load test results
- [ ] v2.0: Admin, team and user web UI

See [DEVLOG.md](DEVLOG.md) for what each sprint shipped, what broke, and the design decisions.