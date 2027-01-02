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

## Sprint 4 (v0.4) — Budget engine core
- **Shipped:**
    - `CostCalculator`: tokens → micro-USD from the current `pricing` row. Rounded once, at the
      end, and always up, so a request is never charged less than it cost. `multiplyExact` and
      `addExact`, so an overflow throws instead of wrapping to a negative cost (a negative
      reservation would have added money to the budget). Plain unit tests, no Spring.
    - The default `max_tokens` (1024) is now sent upstream. Before, a request without it reserved
      for 1024 tokens but let the provider write as long a reply as it liked, so the reservation
      wasn't a real upper bound. The default is applied once, as the first line of
      `ChatService.chat()`, so the TPM estimate, the reservation and the upstream call all use the
      same number.
    - `max_completion_tokens` (what newer OpenAI SDKs send) is accepted as an alias of
      `max_tokens`. `ignoreUnknown = true` had been dropping it silently, so a client's own lower
      limit was lost.
    - `VirtualKey` carries `budgetLimitMicros` and `budgetSpentMicros` from PostgreSQL.
    - `reserve.lua` on `budget:{keyId}` (hash: `limit`, `spent`, `reserved`, and `r:<id>` per open
      reservation) and `budget:{keyId}:expiry` (sorted set scored by expiry time). In one atomic
      step it loads the budget with `HSETNX` on first use, releases expired reservations, checks
      `spent + reserved + cost ≤ limit`, and records the hold. Not enough budget → 402
      `insufficient_quota`.
    - `settle.lua`: removes the hold if it's still open, adds the real cost to `spent`, and
      corrects the TPM counter from the estimate to real usage. This closes the Sprint 3 gap where
      a request with `max_tokens` 1024 that used 40 tokens blocked 984 tokens for the whole minute.
    - `ChatService`: allowlist → route → price → rate limit → reserve → call → settle. A failed
      call releases its hold; a response with no `usage` is charged the full reservation; a model
      with no price fails with 500 `pricing_not_configured`.
    - Tests: `CostCalculatorTest` (rounding, overflow, reservation), `ChatRequestTest` (default,
      alias, the JSON actually sent), `BudgetServiceTest` against real Redis (reserve, 402,
      database spend loaded once, expired holds released, settle, release, a settle after expiry
      not releasing twice, TPM correction), and `ChatAuthTest` for the wiring (settle from usage,
      release on failure, 402 never calls the provider, a missing price counts and reserves nothing).
- **Broke:**
    - Committed the first task on `main` instead of a sprint branch. It wasn't pushed, so:
      `git branch sprint-4` (the branch already had the commit, so my extra cherry-pick came out
      empty), then `git reset --hard origin/main`.
      Lesson: create the sprint branch before the first commit; `git branch --show-current`.
    - `ChatRequestTest` failed although the JSON was right: I had written `isEqualTo` instead of
      `contains`. AssertJ's "expected: … but was: …" format shows it's an equality check.
      Lesson: when a test fails, check whether `but was` is what I wanted before touching the code.
    - Every `IntegrationTest` class failed: Docker Desktop wasn't running after a restart. The first
      class threw `ExceptionInInitializerError` from the static block that starts the containers;
      the others only `NoClassDefFoundError`, because the JVM never retries a failed static
      initializer. Lesson: the first error is the real one.
    - `reserve.lua` didn't compile: `')' expected (to close '(' at line 27) near 'local'` on line 29.
      A `)` was missing on line 27, and Lua noticed only at the next statement. After that, it
      failed at runtime on `spend` instead of `spent`: Redis forbids global variables in scripts,
      so the typo failed loudly instead of becoming `nil`.
      Lesson: `redis-cli SCRIPT LOAD` checks syntax in a second, but only the tests catch wrong names.
    - `Variable used in lambda expression should be final or effectively final`: the first line of
      `chat()` reassigned the `request` parameter, and the new price lookup's `orElseThrow` lambda
      captured it. Fix: name the parameter `incoming` and declare `request` once. The method can no
      longer use the request without the default `max_tokens` by mistake.
    - `NullPointerException: "usage" is null` in the no-usage path: the null check didn't test
      `usage == null` first. `||` stops at the first `true`, so the order of the checks matters.
      The test that sends a response without `usage` caught it.
- **Decisions:**
    - Money stays in integer micro-USD end to end: exact, and Redis `HINCRBY` only works on integers.
    - The reservation is a true upper bound: one token per prompt byte (`promptUpperBound()`) plus
      `max_tokens`. Every token covers at least one byte, and the provider never writes more than
      `max_tokens`.
    - `CostCalculator` takes a `Price`, not a model name. In Sprint 7 the reservation uses the most
      expensive route's price and settle uses the answering provider's, and the calculator doesn't
      change.
    - `HSETNX` at the top of `reserve.lua`, not two calls from Java: between two separate calls, a
      reserve could see `limit` but no `spent` and treat the spend as 0. It also saves two round
      trips per request.
    - `HSETNX`, not `HSET`: until Sprint 8 nothing writes spend back to PostgreSQL, so the
      database's value is stale. Redis keeps the true spend; the database is read once, on first load.
    - One hold per reservation id instead of a single `reserved` total: settle has to remove exactly
      this request's amount, and the expiry cleanup has to know how much each dead hold was.
    - Expiry uses Redis `TIME`, so every gateway instance agrees on "now". Expired holds are removed
      with `ZREMRANGEBYSCORE` rather than `ZREM` with every id, which could overflow Lua's stack.
    - `{keyId}` hash tags on `budget:{id}`, `budget:{id}:expiry` and `rl:{id}`: one script may only
      touch keys in one Redis Cluster slot.
    - Reservation TTL of 5 minutes, longer than the 120 s provider read timeout, so a slow but
      healthy call's hold is never released early for someone else to spend.
    - settle releases a hold only if it's still there: after an expiry, subtracting it again would
      make `reserved` negative and let the key overspend. It always charges the real cost, even after
      an expiry, and never caps it: the provider was paid either way.
    - The TPM correction runs only if the window still exists (`HINCRBY` on a missing key would
      create a counter with no expiry) and never goes below 0.
    - 402 instead of OpenAI's 429 for an empty budget: the OpenAI SDK retries 429s automatically,
      which is pointless when the money has run out. The `type` stays `insufficient_quota`.
    - The price is looked up before the rate limit, so a model that can never succeed doesn't use up
      the key's RPM. A missing price fails closed; treating it as free would make that model
      unlimited for every key.
    - `try/catch` around the provider call (release on failure, settle on success) instead of
      `finally` with a flag.
    - Still no Lombok: records cover the data classes, constructor injection is a few lines, and
      Lombok changes javac internals, which can break on JDK upgrades and hides code from the debugger.
    - Known gaps: a Redis restart reloads spend from PostgreSQL, which is still 0, so every key gets
      its budget back until Sprint 8's consumer writes spend to `budget_spent_micros`. A settle that
      fails after a successful call (a Redis blip) leaves that call uncharged once the hold expires.
      A read timeout after the provider has generated releases the hold, but the provider may still
      bill. The worst-case reservation makes the last part of a budget unusable: a request without
      `max_tokens` reserves about 207 micros at the dev prices while costing about 5. A request
      rejected with 402 has already been counted by the rate limiter. `HSETNX` never updates a
      changed limit (Sprint 5's `PUT` writes both stores). Only the priority-1 route is priced until
      Sprint 7.
- **Differently:** create the sprint branch before writing code. Run `SCRIPT LOAD` after every Lua
  edit, and read new Lua slowly, since nothing checks names before runtime. Before fixing code for
  a failing test, read `but was` and the first stack trace's last `Caused by:`. Start Docker
  Desktop at login.
- **Time:** planned 10 h; actual 6 h.

## Sprint 5 (v0.5) — Budget hardening
- **Shipped:**
    - `BudgetConcurrencyTest`: 100 requests released at once by a `CountDownLatch` against a budget
      worth 10 holds; each reserves 100 micros, "calls" for 20 ms and settles 60. Asserts
      `spent ≤ limit`, `spent = settled × 60` (no lost or double charge), some 402s, `reserved = 0`,
      no open `r:` fields and an empty expiry set. `@RepeatedTest(10)`: 10 of 10 pass.
    - `BudgetCrashTest`: reserve, never settle. The TTL is set to 2 s through `@TestPropertySource`,
      so the test also proves the real property reaches the bean. 402 before the TTL; after it, the
      next reserve releases the dead hold and nothing is left in the hash or the expiry set.
    - `PUT /api/keys/{id}` changes budget, RPM and TPM. RPM and TPM only need PostgreSQL (every
      request reads them there); the budget limit also needs Redis, where `HSETNX` had kept the old
      value forever. Closes the Sprint 4 gap.
    - `x-request-id` on every response, including the auth filters' 401s, and in every log line
      through MDC.
    - `x-llmux-budget-remaining` after each request, also on 402. `settle.lua` returns it in the
      same atomic step; never shown below 0.
    - Review fixes: two assertions in `BudgetServiceTest` that could never fail; `ChatService`
      estimated the tokens twice.
- **Broke:**
    - Found in review, not by a test: `settleReplacesTheHoldWithTheRealCost` checked for
      `"rl:" + id` (the field is `r:`), and an `assertThat(...)` had no condition at all. Both passed
      no matter what the code did.
      Lesson: a test that can't fail proves nothing; break the code once and watch it go red.
    - `git push` on the new branch failed with "no upstream branch". `git push -u origin sprint-5`
      once; `push.autoSetupRemote` makes it automatic.
- **Decisions:**
    - Every new test was mutation-checked. Budget check switched off: 10 of 10 runs fail on the 402
      assertion. Expiry release removed: 402 with 200 of 1,000 left after the TTL. Redis write
      removed from the update: PostgreSQL says 2,000 while the gateway enforces 1,000.
    - The concurrency test calls `BudgetService`, not HTTP: the guarantee lives in the Lua scripts,
      the RPM limiter would reject first, and `ChatAuthTest` already covers the wiring.
    - The guarantee holds because `reserve.lua` keeps `spent + reserved ≤ limit` atomically and
      settle replaces each hold with a cost no larger than it. The honest claim: no overspend while
      every call settles within `reservation-ttl`; a later settle is still charged and can overshoot.
    - The update writes the Redis limit with an unconditional `HSET`, not "only if the hash exists":
      a request that already read the old limit could otherwise create the hash with it after the
      update. With `HSET`, the new limit wins whichever runs first.
    - PostgreSQL first, then Redis, and no `@Transactional`: Redis can't join the transaction. If the
      Redis write fails, the source of truth is already right, and the PUT is idempotent, so a retry
      fixes it.
    - PUT replaces all three values. Spend isn't editable. A limit below what's spent is allowed and
      freezes the key.
    - The path is `/api/keys/{id}`, on the existing controller, since Sprint 13 makes `/api/keys`
      role-scoped.
    - The request id is always generated by the gateway, never taken from the client: Sprint 8 uses
      it as the unique key in `usage_logs`, and a reused id would skip billing.
    - Known gaps: a crashed call blocks its money for up to the TTL (5 minutes), and the provider may
      still bill it. If the Redis write fails after PostgreSQL commits, the two disagree until a
      retry. Streaming responses get the headers in Sprint 6.
- **Differently:** mutation-check every new test once. Before writing an update, check where each
  value is read at request time; that decides which stores the update has to touch.
- **Time:** planned 7 h + 3–4 h buffer; actual 3 h.

## Sprint 6 (v0.6) — Streaming and virtual threads
- **Shipped:**
    - Virtual threads on (`spring.threads.virtual.enabled`). Each stream runs on its own virtual
      thread from a thread-per-task executor (`llmux-stream-N`), never a pool; the request id is
      copied into the stream thread's MDC, so its log lines carry it too.
    - `ChatService` split into `prepare` (allowlist, route, price, rate limit, hold) plus `settle`
      and `release`, returning a `PreparedCall`. A stream runs every check before its first byte,
      so 400/402/403/429 are still normal responses with the right status.
    - `stream_options` on `ChatRequest`. `forUpstream()` always asks the provider for usage on a
      stream and never sends `stream_options` on a non-streaming call (OpenAI rejects it there).
    - `LlmProvider.stream()`: `OpenAiProvider` reads the body line by line through one UTF-8
      reader, forwards each `data:` payload, swallows `[DONE]`, throws the same
      `RestClientResponseException` as `retrieve()` on an error status, and treats a connection
      closed before `[DONE]` as a failure.
    - `StreamRelay` returns an `SseEmitter` with the rate-limit headers, `Cache-Control: no-cache`
      and `X-Accel-Buffering: no`. Errors after the 200 go out as an OpenAI-style error event,
      which the OpenAI SDK raises as `APIError`.
    - `StreamState`, one per stream: puts back the model name the client sent, keeps the usage
      (last one wins), hides the usage chunk from clients that didn't ask for it, and collects the
      streamed text.
    - `x-llmux-budget-remaining` on streams: the value right after the hold, a lower bound, since
      headers go out before the real cost is known. `Reservation` now carries it.
    - `TokenCounter` (jtokkit, `o200k_base`) bills a stream that has no usage: prompt plus the
      streamed text, completion capped at `max_tokens`.
    - Every stream is billed exactly once, however it ends: finished → provider usage or the
      count; provider error, client hang-up or timeout → the count of what was streamed; nothing
      streamed → the hold is released.
    - LLMux's own stream deadline (`llmux.stream-timeout`, 4 min) through Spring's
      `TaskScheduler`, so the client gets a `timeout` event. Startup fails if `stream-timeout`
      isn't below `reservation-ttl`.
    - `Usage` ignores unknown fields (`prompt_tokens_details`); `@Valid` on `messages` moved to the
      element type (Hibernate Validator warning HV000271).
    - Tests: `ChatRequestTest` (stream options), `StreamStateTest`, `TokenCounterTest`,
      `StreamStopperTest`, and `StreamRelayTest` against WireMock on a real port: streaming with
      usage, no usage chunk, client hang-up, deadline, provider 503. 91 tests.
    - `demo/stream.py`: live tokens with the OpenAI Python SDK; Ctrl+C still settles the budget.
- **Broke:**
    - After Step 5, every stream was still charged the full hold: `relay()` kept the Step 4
      placeholder `settle(call, null)`. Found because the "no usage" WARN kept appearing while curl
      showed the usage chunk arriving. Curl straight to Ollama, curl through LLMux and a look at
      the code narrowed it to one line in one pass.
      Lesson: a line marked TEMPORARY needs a test that fails while it's still there.
    - The timeout event never reached the client: it got a truncated stream that ended without
      `[DONE]` or an error, which the OpenAI SDK treats as complete. Spring marks an `SseEmitter`
      completed before it runs `onTimeout`, so the `send()` inside the callback threw
      `IllegalStateException`, which `end()` swallowed. Billing was right the whole time. The log
      showed it: `AsyncRequestTimeoutException ... Response already committed`. Fix: no emitter
      timeout (`-1`); LLMux's own deadline stops the stream thread, which sends the event itself.
      Lesson: read the client's output next to the server log, not the log alone.
    - The deadline then fired on time and did nothing: `schedule(streamStopper::timedOut, ...)`
      referenced the boolean getter, not `timeOut()`. A method reference to a method that returns
      a value is accepted where a `void` `Runnable` is expected; the value is thrown away. A TEMP
      lambda that called `timeOut()` worked, which hid it during the manual check; the WireMock
      timeout test caught it. Fix: the getter is now `wasTimedOut()`.
      Lesson: name an action and its flag so one letter can't swap them.
    - First WireMock run: four of five tests failed with `StreamReadException: Unexpected character
      ('\')`. Pasting the test into IntelliJ doubled the text block's line-continuation backslash,
      so each chunk's JSON arrived split over two lines; the reader takes each `data:` line as a
      whole payload and failed on the first half. Fix: no `\` continuation, `.replace("\n", "")`.
    - A test expected `data:[DONE]`, but Spring writes `data: [DONE]`. The `but was` showed it.
    - Key 3 had a hold 68 hours old: its only request on Dec 22 was a stream running when the app
      was restarted. Nothing inside the JVM survives that; the hold had expired and was released
      by the key's next request, as the reservation TTL is designed to do.
    - Manual checks went wrong twice before the code did: `HGETALL` on the wrong key id returned
      nothing, and in PowerShell `curl` is `Invoke-WebRequest`, which waits for the whole response.
      Fix: `redis-cli --scan --pattern 'budget:*'` first; Git Bash or `curl.exe` for streams.
- **Decisions:**
    - `SseEmitter` plus one virtual thread per stream, not a pool: a pool would cap concurrent
      streams again. Disconnects are noticed on the next write; the failed `send()` escapes the
      read loop, and `exchange()` closes the upstream connection, so Ollama stops generating.
    - The provider owns the protocol in (strips `data:`, swallows `[DONE]`), the relay owns the
      protocol out (sends `[DONE]` or the error). Anthropic and Bedrock (Sprint 10) won't touch the
      relay.
    - Always ask the provider for usage; forward the usage chunk only if the client asked. Its
      `"choices": []` breaks clients that read `chunk.choices[0]`.
    - Chunks are rewritten as a JSON tree, not a record, so fields LLMux doesn't model reach the
      client untouched (Ollama's `timings` came through).
    - Only the stream thread bills. The timeout and disconnect callbacks just stop it (an
      interrupt), so `bill()` has one call site. `StreamStopper` takes a lock so no stop can land
      once billing starts, and clears an earlier interrupt: the JDK HTTP client sets the flag again
      when it throws, Lettuce's blocking calls fail on an interrupted thread, and retrying a
      half-finished settle could charge twice.
    - Nothing streamed → release, the same rule as a failed non-streaming call. Something streamed
      → the provider's usage, or the count.
    - jtokkit `o200k_base` for every model, because LLMux has no per-model tokenizer.
      `countTokensOrdinary`, because client text containing `<|endoftext|>` would make the other
      method throw. The count never exceeds the reservation (each token covers at least one byte;
      completion capped at `max_tokens`), so the Sprint 5 no-overspend argument still holds.
    - The budget header on a stream is a lower bound; the true figure is only known after settle.
    - Errors after the 200 tell the client "The provider failed during the stream"; provider
      details go to the log.
    - `stream-timeout` is total stream time, not idle time, and must stay below `reservation-ttl`
      so a long stream's hold can't expire while it runs.
    - `submit()` instead of `execute()` (the deadline needs the `Future`), with a catch-all
      `log.error` inside the task, because nothing ever reads that `Future`.
    - Known gaps: the count can undercharge the prompt (29 counted against Ollama's 38 for the
      same prompt: Llama 3's template adds more tokens than the 8 per message LLMux allows); it is
      only used for cut-off streams and providers that never send usage. A provider may bill tokens
      it generated after a disconnect, before the connection closed. An event split over several
      `data:` lines isn't supported (OpenAI, Ollama and Azure always send one line). The upstream
      read timeout covers only the response headers, so the deadline is the only bound on a
      provider that stalls mid-stream. On shutdown the executor waits for open streams, up to the
      stream timeout. A failure after the 200 can only be an error event, so Sprint 7's fallback
      can switch provider only before the first chunk. A revoked key's `budget:{id}` hash stays in
      Redis.
- **Differently:** write the WireMock test before the manual checks; it caught a bug the manual
  checks had hidden. Read the client output and the server log together. Restart, or run
  `mvn clean`, before drawing conclusions from behaviour that doesn't match the code. Name actions
  and flags so they can't be confused.
- **Time:** planned 10 h; actual 6.5 h.

## Sprint 7 (v0.7) — Provider fallback
- **Shipped:**
    - WireMock 3.13.2 in docker-compose on port 8089, with one stub that always returns 503: a
      provider that fails on demand.
    - `ProviderException` with a `Kind` that says what to do about a failure: retry, try the next
      route, or give it back to the client. Each adapter translates its own errors, so the router
      sees one type. Closes the Sprint 1 gap where a stopped Ollama returned a bare 500.
    - `ChatService.tryRoutes()` walks a model's routes in priority order, for normal calls and
      streams alike. One hold per request and exactly one settle or release, however many providers
      were tried.
    - The hold covers the most expensive route; the settle uses the answering provider's price.
      Routes without a price are skipped, and only a model with none left fails.
    - `ProviderGuard`: Resilience4j retry (2 attempts, 200 ms apart) inside one circuit breaker per
      provider (at least 5 calls in 10 s, 50% failed → open for 30 s, then one trial call).
    - `x-llmux-provider` says who answered. Failures are 400 with the provider's reason, 502 when
      every provider failed, 503 when every breaker is open, and 504 for a stream with no first chunk.
    - Streams fall back before the first chunk. The request thread now waits for that chunk before
      it sends headers, so an early failure has a real status code instead of a 200 with an error
      event inside.
    - Dev seed: `llama3.2:1b` goes to WireMock, then Ollama. `DO UPDATE` on the routes, because
      `DO NOTHING` would have kept the old Ollama row at priority 1.
    - Tests: `OpenAiProviderTest` (which error becomes which kind), `ChatFallbackTest`,
      `ProviderGuardTest`, four new streaming tests, and `BreakerEndToEndTest` with the real beans:
      the breaker opens, survives a registry reload and closes again. 127 tests.
- **Broke:**
    - The first `fallback-window` was 2 min, the same as the provider read timeout. A provider that
      hung used up the whole window, so the next one would never have been tried. All tests were
      green, because the mocks fail instantly; it was found in review. Fix: 150 s, and timeouts are
      no longer retried on the same provider.
      Lesson: check time limits against each other, not one at a time.
    - Also found in review: a 200 with an empty body caused a `NullPointerException` at
      `response.usage()`, outside the `try`, so the hold stayed until its TTL. The adapter now
      rejects an empty body.
    - 39 tests failed with `NoClassDefFoundError` for classes this sprint never touched:
      `target/classes` was emptied while Maven was running the tests.
      Lesson: stop the app before `mvn clean`, and don't build in the IDE during a Maven run.
    - `BreakerEndToEndTest` failed with `"this.jdbcClient" is null`. The class didn't extend
      `IntegrationTest`, so Spring never started; the missing Spring banner in the log showed it.
- **Decisions:**
    - Retry inside the breaker, not around it: a call that recovers on its second attempt is one
      success, and an open breaker is never retried.
    - The breaker opens at 50% failures, not the 100% in the plan. At 100%, one lucky success every
      10 s keeps a mostly broken provider in use.
    - 5xx, timeouts and broken streams count against the breaker. 429, 401 and 404 don't (the
      provider is up), and neither do the client's own mistakes.
    - Breakers live in `ProviderGuard`, not in the adapters: `ModelRegistry` rebuilds those every
      30 s, which would wipe the failure counts.
    - Two Resilience4j defaults overridden. Calls slower than 60 s count as "slow" and can open a
      breaker, but long answers are normal for an LLM. And a half-open breaker lets 10 calls
      through; one is enough to find out.
    - The plain Resilience4j modules, not the Spring starter: no dependency on the Boot version, and
      the whole setup is one readable class.
    - No retry or fallback after a stream's first chunk: a second provider can't continue the text,
      it would start a different answer.
    - When LLMux stops a stream itself (deadline or disconnect), the interrupted call looks like a
      network error. `StreamStopper.wasStopped()` tells them apart, so the provider isn't blamed and
      the next one isn't called.
    - If one provider really failed and another was skipped, the client gets the real failure: 502,
      not 503.
    - Provider details (internal URLs, a 401's text) go to the log only. A 400 is the exception,
      because the client needs the reason to fix its request.
    - Known gaps: breakers are per instance, so each one learns about an outage by itself. A
      provider that times out may still bill for its answer. A provider that sends headers but never
      a chunk isn't replaced; the stream ends with 504 at its deadline. When the half-open trial is
      a stream, other requests keep using the fallback until it ends. The larger hold also makes a
      bit more of a nearly empty budget unusable.
- **Differently:** test slow failures as well as fast ones; an instant mock can't show a timing bug.
  Write down every timeout in one place before adding another.
- **Time:** planned 10.5 h; actual 6.5 h.

## Sprint 8 (v0.8) — Kafka usage pipeline
- **Shipped:**
    - Kafka 4.4.0 (one KRaft node) in docker-compose and Testcontainers, and the topic
      `llmux.usage` with 3 partitions, created at startup by a `NewTopic` bean.
    - `UsageEvent`: one per request that passes authentication and validation, whether it was
      answered, failed or rejected (402, 403, 429, unknown model). `status` is `success` or the
      error type; the cost is 0 when nothing was charged. It holds no prompt text.
    - `UsagePublisher` sends the event as JSON, keyed by virtual key id. A Kafka problem never
      fails a chat request: the whole event goes to the error log instead.
    - `ChatService` publishes in exactly three places: `prepare` (rejected), `release` (failed)
      and `settle` (charged). Streams go through the same methods, so each publishes once too.
    - Flyway V9 `usage_logs`, with `request_id` unique. `UsageConsumer` and `UsageLogService`
      insert the row and add the cost to `virtual_keys.budget_spent_micros` in one transaction.
      Closes the Sprint 4 gap where a Redis restart gave every key its budget back.
    - `UsageErrorConfig`: temporary database errors are retried every 5 s without limit;
      everything else moves to `llmux.usage.dlt`, so one bad event can't block its partition.
    - `GET /api/usage/logs` with the admin key: one key's requests in a period, newest first.
    - Tests: the publisher, the real producer timeout, the consumer's retries and dead letters,
      the endpoint, and `UsagePipelineTest` from request to PostgreSQL. 148 tests.
- **Broke:**
    - A Sprint 7 bug: when one provider really failed and another was skipped, the client got 503
      instead of 502. The condition in `tryRoutes()` was inverted, the opposite of its own comment
      and of this log, and no test covered the mix.
      Lesson: a decision written in a comment needs a test.
    - With Kafka stopped, a request returned 200 but took 60 seconds. The producer settings were
      indented 2 spaces too little in `application.yml`, so `max.block.ms` was ignored without an
      error and Kafka kept its default. Found by comparing the event's `createdAt` with the log
      line's time. Fix: the indentation, and `UsageProducerConfigTest`, which checks the setting
      the app really loads; `UsagePublisherTest` sets its own, so it could never notice.
      Lesson: check how long a response takes, not just its status.
    - "PostgreSQL is down" went straight to the dead-letter topic instead of being retried. The
      mistake was in `UsageErrorConfig`, and `UsageConsumerFailureTest` caught it before the commit.
    - `UsageControllerTest` got an empty list: the stub used `eq(5)` for a `long` parameter. It
      compiles, but an `Integer` 5 never equals a `Long` 5, so the mock returned its default.
      Fix: `eq(5L)`. Lesson: when a mock returns nothing, check the stub's arguments first.
    - Followed two different versions of the sprint's steps, then reset the branch and started
      again. Lesson: one plan per sprint, written down before the first commit.
- **Decisions:**
    - Kafka instead of writing to PostgreSQL from the request: the response doesn't wait for the
      database, and events wait in Kafka while PostgreSQL is down.
    - Every request is logged, not only the charged ones, so refused and failed calls can be
      explained later.
    - At-least-once delivery plus a unique `request_id`, not Kafka transactions: a repeated event
      changes nothing, so each one is charged once in effect.
    - Keyed by virtual key id: one key's events stay in one partition, in order, and up to three
      consumers share the work.
    - The spend is added in SQL (`budget_spent_micros + cost`), not read and written back, so two
      consumers can't overwrite each other.
    - Publish before the Redis settle: if Redis fails, the charge is still on record.
    - `max.block.ms` is 1 s. Much lower could lose events right after startup, when the first
      `send()` has to fetch the topic's details.
    - Retry only errors that can fix themselves, and send the rest to the dead-letter topic, even
      ones nobody thought of: retried forever, they would block every event behind them.
    - `keyId` is required on `/api/usage/logs`, because the index starts with it.
    - Plain JSON strings, not Spring's JSON serializer: the messages don't depend on Java class
      names, and can be read and put back with the console tools.
    - Known gaps: events still in memory are lost if the gateway crashes; the outbox pattern would
      fix that, at the cost of a database write per request. While Kafka is down, each request
      takes up to 1 s longer, and its event has to be put back from the log by hand. Nothing
      replays the dead-letter topic or alerts on it. `usage_logs` has no cleanup job, and a client
      in a 429 loop adds a row per attempt. Kafka has no volume, so removing its container drops
      events that weren't read yet. A missing or malformed query parameter on `/api/usage/logs`
      returns Spring's error format, not OpenAI's.
- **Differently:** stop each dependency once and time the request, not only check its status. Test
  the configuration the app really loads, because YAML mistakes are silent.
- **Time:** planned 10 h; actual 6 h.