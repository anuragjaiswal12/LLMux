# LLMux

Self-hosted, OpenAI-compatible LLM gateway in Java 21 and Spring Boot.

Teams call LLMux exactly like the OpenAI API. LLMux forwards each request to an LLM provider and returns the answer in the OpenAI format, so any OpenAI SDK works by changing only `base_url`.

> **Status: in development.** Providers, models and routes live in PostgreSQL and are reloaded every 30 seconds, so routing changes need no restart. Every `/v1` request needs a virtual API key.
> Coming next: rate limits, budget control, streaming, provider fallback and usage tracking.

## Tech stack

- Java 21, Spring Boot 4
- PostgreSQL with Flyway migrations, accessed through `JdbcClient`
- Ollama for free local models
- Docker Compose for local infrastructure

## How routing works

```
Client ──► LLMux ──► ModelRegistry (in memory) ──► provider adapter ──► Ollama / OpenAI / ...
                          ▲
                          │ reloads every 30 s
                     PostgreSQL: providers, models, model_routes, pricing
```

- **Providers** hold connection settings as JSON (`base_url`, ...) and an auth scheme.
- **Models** are the names clients send, such as `llama3.2:1b`.
- **Routes** map a model to a provider, with a priority and the provider's own model name.
- **Pricing** is versioned: a price change is a new row, and history is never overwritten.

Requests never query the database for routing; they read an in-memory snapshot.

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

## Run it locally

**Requirements:** Java 21, Docker, Python 3 (for the demo)

**1. Start PostgreSQL and Ollama, and pull the models**

```bash
docker compose up -d
docker compose exec ollama ollama pull llama3.2:1b
docker compose exec ollama ollama pull qwen2.5:0.5b
```

**2. Start LLMux**

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

On startup, Flyway creates the schema, and the `dev` profile seeds Ollama as a provider with routes for both models. Outside the `dev` profile, set `LLMUX_ADMIN_KEY` first.

Check it's running (`db` should be `UP`):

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

Leave `allowedModels` out to allow every model. `expiresAt` (for example `"2027-01-31T00:00:00Z"`) is optional too.

**4. Send a chat request**

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "$JSON" \
  -d '{"model":"llama3.2:1b","messages":[{"role":"user","content":"Say hi"}]}'
```

Asking for `qwen2.5:0.5b` with this key returns `403`.

**5. Revoke the key**

```bash
curl -s -X POST localhost:8080/api/keys/1/revoke -H "$ADMIN"
```

Use the key's `id` from the create response. The next request with that key returns `401`.

**6. Use the OpenAI Python SDK**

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

**7. Change routing without a restart**

```bash
docker compose exec postgres psql -U llmux -d llmux \
  -c "update model_routes set is_active = false where provider_model_name = 'llama3.2:1b'"
```

Within 30 seconds, requests for `llama3.2:1b` return 400. Set `is_active = true` to bring it back.

### Reset the local database

```bash
docker compose rm -s -f postgres
docker volume rm llmux_postgres-data     # check the exact name with: docker volume ls
docker compose up -d postgres
```

Avoid `docker compose down -v`: it also deletes the `ollama-data` volume and the pulled models.

## API

| Method | Path | Who | Description |
|---|---|---|---|
| POST | `/v1/chat/completions` | Virtual key | OpenAI-compatible chat (non-streaming for now) |
| POST | `/api/admin/teams` | Admin key | Create a team |
| POST | `/api/keys` | Admin key | Create a key; the raw key is returned once |
| POST | `/api/keys/{id}/revoke` | Admin key | Revoke a key |
| GET | `/actuator/health` | Anyone | Health check, including the database |

Errors use OpenAI's error shape, so OpenAI SDKs raise proper exceptions:

```json
{"error": {"message": "This API key has been revoked", "type": "invalid_api_key", "code": "invalid_api_key"}}
```

| Status | `type` | When |
|---|---|---|
| 400 | `model_not_found` | The model doesn't exist or has no active provider |
| 400 | `invalid_request_error` | The request body failed validation |
| 401 | `invalid_api_key` | Missing, unknown, revoked or expired virtual key |
| 401 | `invalid_admin_key` | Missing or wrong admin key on `/api` |
| 403 | `model_not_allowed` | The key's allowlist doesn't include the model |

## Roadmap

- [x] v0.1: OpenAI-compatible proxy to Ollama
- [x] v0.2: Virtual API keys and database-driven routing
- [ ] v0.3: Per-key RPM/TPM rate limits (Redis + Lua)
- [ ] v0.5: Reserve-and-settle budget engine
- [ ] v0.7: SSE streaming and multi-provider fallback with circuit breakers
- [ ] v0.8: Kafka usage pipeline into PostgreSQL
- [ ] v1.0: Docker image, load test results
- [ ] v2.0: Admin, team and user web UI

See [DEVLOG.md](DEVLOG.md) for what each sprint shipped, what broke, and the design decisions.