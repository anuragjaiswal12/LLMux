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

## Sprint 2 (v0.2) — Schema, virtual keys, routing table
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
- **Shipped (Part B):**
    - `VirtualKeyService`: `sk-<name>-` keys from `SecureRandom` (256 bits). The database stores
      the SHA-256 hash and a display prefix, never the key itself. The brand name comes from
      `llmux.key-prefix`; the `sk-` shape stays in code.
    - `ApiKeyAuthFilter` on `/v1/**`: unknown, revoked or expired key → 401 in OpenAI's error
      shape. The model allowlist is checked in `ChatService` (403), because the model is in the
      request body and a filter can't read the body without buffering it.
    - `AdminKeyFilter` on `/api/**`: constant-time key comparison, and an unset key rejects
      every request (fail closed).
    - Endpoints: create team, create key with allowed models, revoke key. Key creation is one
      transaction, so a failed allowlist insert can't leave a key that may use every model.
    - Validation errors on request bodies use the OpenAI error shape too.
    - `@WebMvcTest` tests: no key, unknown key, revoked, expired, model outside the allowlist,
      valid key, and wrong/correct admin key.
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
    - The app failed to start with `Could not resolve placeholder 'llmux.key-prefix'`: I had
      written the Java but not added the property to `application.yml`.
      Lesson: add a property in the same commit as the `@Value` that reads it.
    - Wrong keys got a silent `200` with an empty body. `ApiKeyAuthFilter` stopped after the
      lookup, with no checks and no `chain.doFilter`. The test output showed `Handler = null`,
      which means the request never left the filter.
      Lesson: a filter must end every path in either a rejection or `doFilter`.
    - A wrong admin key reached the controller (201). `AdminKeyFilter` had no `@Component`, so
      Spring never ran it. The test for the wrong key caught it; the test for the right key
      would have passed anyway.
      Lesson: always write the negative test.
    - Creating a key returned a bare 500: the team check read `SELECT EXIST (...` with the
      closing `)` missing. Both test classes mock `VirtualKeyService`, so no test ever ran the SQL.
      Lesson: `@WebMvcTest` tests the HTTP layer, not the queries; services need a real-database
      test (Testcontainers, Sprint 3).
    - Every key's display prefix was `sk-l`: `displayPrefix` cut at a fixed 4 characters instead
      of `keyPrefix.length() + 4`. Found in review, not by a test.
    - Known gaps: key lookup takes two queries per request; a database outage during auth
      returns Boot's default 500 instead of the OpenAI error shape.
- **Decisions:**
    - Tables live in their own `llmux` schema instead of `public` (`currentSchema` in the JDBC URL).
    - No versioned seed migrations. Migrations own the schema; the provider catalogue is
      admin-managed, so prod starts empty and only the dev profile seeds Ollama and WireMock.
    - `usage_logs` deferred to Sprint 8 (V9), so its columns follow the Kafka `UsageEvent`
      instead of being locked in early.
    - `JdbcClient`, not JPA: the important queries are PostgreSQL-specific (`DISTINCT ON`, JSONB,
      `ON CONFLICT`), hot state lives in Redis, and every query stays visible.
    - Primitives for NOT NULL columns, wrappers only for values that can be absent.
    - SHA-256 for virtual keys, not bcrypt: the keys are random, so a slow hash adds nothing,
      and bcrypt's salt would make `WHERE key_hash = ?` impossible.
    - Revoking sets `is_active = false` instead of deleting, so usage logs and the future audit
      log keep their history.
    - No prefix check in the key lookup, so keys issued under an old brand name keep working
      after `llmux.key-prefix` changes.
    - Plain servlet filters for now; Sprint 12 moves them into Spring Security filter chains,
      and the key logic stays.
    - If Sprint 3 caches key lookups in Redis, a revoked key keeps working until the entry
      expires; decide between a short TTL and no cache then.
- **Differently:** check what a cleanup command deletes before running it; pin image tags and
  know that a fresh pull can behave differently from a cached one; write the failing test first
  for every filter.
- **Time:** planned 12.5 h; actual 5 h (Part A) + 5 h (Part B).

## Sprint 3 (v0.3) — Rate limits
- **Shipped:**
    - Redis 7.4 in docker-compose and the Data Redis starter; `/actuator/health` reports Redis.
      No volume: rate-limit counters expire every minute, and budget state (Sprint 4) can be
      rebuilt from PostgreSQL.
    - Ollama image pinned to the version already running.
    - The `llmux` schema moved from the JDBC URL into config: `spring.datasource.hikari.schema`
      for the app's connections, `spring.flyway.default-schema` for migrations.
    - `IntegrationTest` base class: PostgreSQL 17 and Redis 7.4 from Testcontainers, wired in with
      `@ServiceConnection`. Tests no longer need docker-compose running, and run without the dev
      profile against an empty catalogue.
    - `VirtualKeyServiceTest` against a real database: create → find → revoke, and unknown team
      → 400. It would have caught both Sprint 2 key-creation bugs.
    - `max_tokens` must be positive. A negative value would have produced a negative estimate
      and lowered the key's TPM counter, bypassing the limit.
    - `TokenEstimator`: `estimate()` (UTF-8 bytes ÷ 4 per message + chat-template overhead +
      `max_tokens`) for the TPM check, and `promptUpperBound()` (one token per byte) plus
      `maxCompletionTokens()` for budget reservations in Sprint 4. Counts are `long`, so
      `max_tokens` near `Integer.MAX_VALUE` can't overflow into a negative estimate.
    - `VirtualKey` now carries `rpmLimit` and `tpmLimit`.
    - `rate_limit.lua`: one Redis hash per key, `rl:{keyId}` with `requests` and `tokens`, in a
      fixed one-minute window that starts at the key's first request. The script reads, compares
      and increments in one atomic step (one round trip instead of the naive version's four), and
      runs `EXPIRE ... NX` on every call so a key can't be left without an expiry. Called through
      `RedisScript`, which uses `EVALSHA`.
    - 429 responses carry `Retry-After` plus `x-ratelimit-limit-*` and `x-ratelimit-remaining-*`
      (OpenAI's header names); successful responses carry the same `x-ratelimit-*` headers.
      `GatewayException` can now carry response headers, and `ChatService` returns a `ChatResult`,
      so only the controller deals with HTTP.
    - A request whose estimate alone is over the key's TPM gets 429 `request_too_large` with no
      `Retry-After`, and nothing is counted.
    - Tests: sequential limiter tests (RPM, TPM, rejected requests not counted, expiry, remaining
      counts, `Retry-After`, too large), a `@WebMvcTest` for the 429 headers, and
      `RateLimiterConcurrencyTest`: 50 requests released at once by a `CountDownLatch` against
      one key with RPM = 10.
- **Broke:**
    - Under Testcontainers, Flyway created every table in `public`, and `ModelRegistry` failed with
      `relation "model_routes" does not exist`. `@ServiceConnection` gives Flyway its own
      `DataSource` built from the connection details, so `hikari.schema` never reached it; the log
      showed Flyway finishing before HikariPool-1 even started. Fix: `spring.flyway.default-schema`.
      Lesson: the app's pool and Flyway's connections are configured separately; set the schema
      on both.
    - The dev seed (`R__dev_providers`) ran in tests with no profile active: a stale copy from
      an earlier layout was still in `target/classes/db/migration`. Maven never deletes old files
      from `target/`. Fix: `mvn clean`. Lesson: when the classpath behaves differently from `src/`,
      clean first.
    - The naive `RateLimiter` (read the counters, compare, then `HINCRBY`) let 50 of 50 parallel
      requests through a key with RPM = 10. All 50 `HMGET`s reached Redis before the first write,
      so every request saw `requests = 0`. Each Redis command is atomic, but the four commands
      of one check are not. Fix: `rate_limit.lua`; the same test now allows exactly 10 of 50 on
      every run.
    - Known gaps: the TPM counter keeps each request's estimate for the rest of the minute; it is
      corrected to real usage only when Sprint 4's settle step lands. With the default
      `max_tokens` of 1024, a key with a TPM below about 1,030 rejects every request that doesn't
      set `max_tokens` (now with a clear `request_too_large` message; to revisit in Sprint 4).
- **Decisions:**
    - Singleton containers, started once in a static block, instead of `@Testcontainers` and
      `@Container`: Spring caches the test context across classes, and `@Container` would stop
      the database underneath a cached context.
    - Redis in tests is a plain `GenericContainer` with `@ServiceConnection(name = "redis")`,
      so there's no extra Testcontainers module.
    - Test data: rows a test owns get unique names; shared reference rows are inserted with
      `ON CONFLICT DO NOTHING`.
    - No Redis cache for key lookups (the open question from Sprint 2): two indexed queries are
      cheap, and with a cache a revoked key keeps working until its entry expires. Revisit after
      the k6 load test in Sprint 11.
    - Bytes ÷ 4 instead of a real tokenizer for the TPM estimate: every model family tokenizes
      differently, and Sprint 4's settle step replaces the estimate with real usage anyway.
    - Two prompt counts for two jobs. TPM uses the rough bytes ÷ 4, because a small overshoot is
      fine and false 429s should be rare. The budget uses one token per byte, which is a true upper
      bound because every token covers at least one byte, so the reservation can never be below
      the real cost. Template overhead is 8 per message, above the 3–5 that common templates use,
      so the bound holds.
    - The rate limit runs after the allowlist (403) and the model lookup (400), so a bad request
      doesn't use up quota, and before the provider call, so a rejected request costs nothing.
      Rejected requests aren't counted.
    - Fixed one-minute window started by the first request. It allows up to twice the limit across
      a window boundary; a sliding window can come later if that ever matters.
    - A Lua script instead of `MULTI`/`EXEC`, which can't branch on a value read inside the
      transaction, or `WATCH`, which aborts and retries under contention and gets slower the busier
      the key is.
    - OpenAI's `x-ratelimit-*` header names, so existing clients read them unchanged; the OpenAI
      Python SDK honours `Retry-After` when it retries a 429.
    - `request_too_large` is a 429, like OpenAI's own response to oversized requests, but without
      `Retry-After`, because waiting won't help.
- **Differently:** when several tests fail, read the last `Caused by:` of the first stack trace;
  the rest were only "ApplicationContext failure threshold exceeded". Write the sequential test
  before the concurrent one, so a concurrent failure can only mean a race. Test Lua scripts with
  `redis-cli EVAL` before running the Maven suite: a second per try instead of half a minute.
- **Time:** planned 9.5 h; actual 5 h.