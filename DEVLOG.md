## Sprint 1 (v0.1) — Setup and basic proxy
- **Shipped:** POST /v1/chat/completions proxies to Ollama; the OpenAI Python SDK works against it unchanged.
- **Broke:**
    - Every request returned 400 "Failed to read request". DEBUG logs showed Jackson 3 refusing
      to map a missing `temperature` into a primitive `double`. Fixed by using `Double`.
      Lesson: optional DTO fields must be wrapper types; a default of 0.0 would have silently
      sent `temperature: 0` to the provider.
    - Every call to Ollama then failed with `IOException: closed`. I had created the `HttpClient`
      in a try-with-resources block, so it was closed as soon as the constructor finished.
      Lesson: long-lived clients are created once and never closed per use.
    - Known gaps: an unknown model or a stopped Ollama return 500 (fixing in Sprints 2 and 7).
- **Differently:** add dependencies sprint by sprint; turn on DEBUG for `org.springframework.web`
  before guessing, because the 400 body hides the real cause.
- **Time:** planned 9.5 h, actual 3 h.

## Sprint 2 (v0.2) — Schema, virtual keys, routing table *(in progress)*
- **Shipped (Part A):**
    - PostgreSQL + Flyway: V1 creates the `llmux` schema, V2–V8 the tables (providers, models,
      model_routes, teams, virtual_keys, virtual_key_allowed_models, pricing). Money is BIGINT micro-USD.
    - Dev-only repeatable seed (`db/dev/R__dev_providers.sql`) for Ollama and WireMock,
      idempotent with `ON CONFLICT DO NOTHING`.
    - `ModelRegistry` loads active routes and current prices (`DISTINCT ON`) every 30 s into an
      immutable snapshot, swapped through one volatile reference. Requests never hit the DB for routing.
    - `ProviderFactory` builds adapters from `providers` rows (JSONB config); the provider URL
      is no longer in `application-dev.yml`.
    - Upstream gets `provider_model_name`; the client gets back the model name it asked for.
    - Errors use OpenAI's shape: unknown model → 400 `model_not_found` (closes the Sprint 1 gap),
      `stream: true` → 400 until streaming lands in Sprint 6.
    - Disabling a route in the DB takes effect within 30 s, with no restart.
- **Broke:**
    - The app couldn't connect at all: `invalid value for parameter "TimeZone": "Asia/Calcutta"`.
      On Windows the JVM reports IST as `Asia/Calcutta`, and the newly pulled `postgres:17`
      image no longer ships that legacy alias. Older projects worked only because their cached
      images were older. Fix: pin the JVM to UTC (`main()` and the Surefire `argLine`).
      Lesson: server JVMs shouldn't inherit the host's time zone.
    - `docker compose down -v` (to reset the DB) also deleted the `ollama-data` volume, so Ollama
      answered `404 model not found`, which reached the client as a bare 500.
      Lesson: `-v` removes every named volume; remove a single volume instead.
      Provider errors as 500 remain a known gap until Sprint 7.
    - The first `ModelRegistry` caught errors on the startup load too, so a broken query would
      start the app with no routes and `contextLoads` would still pass. Split it: `init()` fails
      fast at startup, the scheduled `reload()` keeps the last good snapshot.
- **Decisions:**
    - Tables live in their own `llmux` schema instead of `public` (`currentSchema` in the JDBC URL).
    - No versioned seed migrations. Migrations own the schema; the provider catalogue is
      admin-managed, so prod starts empty and only the dev profile seeds Ollama and WireMock.
    - `usage_logs` deferred to Sprint 8 (V9), so its columns follow the Kafka `UsageEvent`
      instead of being locked in early.
    - `JdbcClient`, not JPA: the important queries are PostgreSQL-specific (`DISTINCT ON`, JSONB,
      `ON CONFLICT`), hot state lives in Redis, and every query stays visible.
    - Primitives for NOT NULL columns, wrappers only for values that can be absent.
- **Differently:** check what a cleanup command deletes before running it; pin image tags and
  know that a fresh pull can behave differently from a cached one.
- **Time:** planned 12.5 h; actual so far 5 h (Part A).