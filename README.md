# LLMux

Self-hosted, OpenAI-compatible LLM gateway in Java 21 and Spring Boot.

Teams call LLMux exactly like the OpenAI API. LLMux forwards each request to an LLM provider and returns the answer in the OpenAI format, so any OpenAI SDK works by changing only `base_url`.

> **Status: in development.** v0.1 proxies chat requests to a local Ollama model.
> Coming next: virtual API keys, rate limits, budget control, streaming, provider fallback and usage tracking.

## Tech stack

- Java 21, Spring Boot 4
- Ollama for free local models
- Docker Compose for local infrastructure

## Run it locally

**Requirements:** Java 21, Docker, Python 3 (for the demo)

**1. Start Ollama and pull the models**

```bash
docker compose up -d
docker compose exec ollama ollama pull llama3.2:1b
docker compose exec ollama ollama pull qwen2.5:0.5b
```

**2. Start LLMux**

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Check it's running:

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

## API

| Method | Path | Description |
|---|---|---|
| POST | `/v1/chat/completions` | OpenAI-compatible chat (non-streaming for now) |
| GET | `/actuator/health` | Health check |

## Roadmap

- [x] v0.1: OpenAI-compatible proxy to Ollama
- [ ] v0.2: Virtual API keys and database-driven routing
- [ ] v0.3: Per-key RPM/TPM rate limits (Redis + Lua)
- [ ] v0.5: Reserve-and-settle budget engine
- [ ] v0.7: SSE streaming and multi-provider fallback with circuit breakers
- [ ] v0.8: Kafka usage pipeline into PostgreSQL
- [ ] v1.0: Docker image, load test results
- [ ] v2.0: Admin, team and user web UI