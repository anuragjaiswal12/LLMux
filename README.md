# LLMux

Self-hosted, OpenAI-compatible LLM gateway in Java 21 and Spring Boot.

Teams call LLMux exactly like the OpenAI API. LLMux forwards each request to an LLM provider and returns the answer in the OpenAI format, so any OpenAI SDK works by changing only `base_url`.

> **Status: in development.** Providers, models and routes live in PostgreSQL and are reloaded every 30 seconds, so routing changes need no restart.
> Coming next: virtual API keys, rate limits, budget control, streaming, provider fallback and usage tracking.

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

On startup, Flyway creates the schema, and the `dev` profile seeds Ollama as a provider with routes for both models.

Check it's running (`db` should be `UP`):

```bash
curl http://localhost:8080/actuator/health
```

**3. Send a chat request**

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"llama3.2:1b","messages":[{"role":"user","content":"Say hi"}]}'
```

**4. Use the OpenAI Python SDK**

```bash
python -m venv .venv
source .venv/bin/activate        # Windows: .venv\Scripts\activate
pip install -r demo/requirements.txt
python demo/chat.py
```

The only change from calling OpenAI directly:

```python
client = OpenAI(base_url="http://localhost:8080/v1", api_key="...")
```

**5. Change routing without a restart**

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

| Method | Path | Description |
|---|---|---|
| POST | `/v1/chat/completions` | OpenAI-compatible chat (non-streaming for now) |
| GET | `/actuator/health` | Health check, including the database |

Errors use OpenAI's error shape, so OpenAI SDKs raise proper exceptions:

```json
{"error": {"message": "The model 'gpt-5' does not exist or has no active provider", "type": "model_not_found", "code": "model_not_found"}}
```

## Roadmap

- [x] v0.1: OpenAI-compatible proxy to Ollama
- [ ] v0.2: Virtual API keys and database-driven routing *(routing done; keys in progress)*
- [ ] v0.3: Per-key RPM/TPM rate limits (Redis + Lua)
- [ ] v0.5: Reserve-and-settle budget engine
- [ ] v0.7: SSE streaming and multi-provider fallback with circuit breakers
- [ ] v0.8: Kafka usage pipeline into PostgreSQL
- [ ] v1.0: Docker image, load test results
- [ ] v2.0: Admin, team and user web UI

See [DEVLOG.md](DEVLOG.md) for what each sprint shipped, what broke, and the design decisions.