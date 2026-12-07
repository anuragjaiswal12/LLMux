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