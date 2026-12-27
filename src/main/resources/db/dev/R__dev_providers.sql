-- Dev profile only. Re-runs whenever this file changes, so every insert is idempotent.
INSERT INTO providers (code, display_name, auth_scheme, config) VALUES
    ('ollama',   'Ollama (local)',  'BEARER_TOKEN', '{"base_url": "http://localhost:11434/v1"}'),
    ('wiremock', 'WireMock (mock)', 'BEARER_TOKEN', '{"base_url": "http://localhost:8089/v1"}')
    ON CONFLICT (code) DO NOTHING;

INSERT INTO models (name) VALUES ('llama3.2:1b'), ('qwen2.5:0.5b')
    ON CONFLICT (name) DO NOTHING;

-- qwen: Ollama only
INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
SELECT m.id, p.id, m.name, 1
FROM models m JOIN providers p ON p.code = 'ollama'
WHERE m.name = 'qwen2.5:0.5b'
    ON CONFLICT (model_id, priority) DO NOTHING;

-- llama: WireMock (always 503) first, then Ollama, to show the fallback (Sprint 7).
-- DO UPDATE, because older dev databases already have Ollama at priority 1.
INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
SELECT m.id, p.id, m.name, CASE p.code WHEN 'wiremock' THEN 1 ELSE 2 END
FROM models m JOIN providers p ON p.code IN ('wiremock', 'ollama')
WHERE m.name = 'llama3.2:1b'
    ON CONFLICT (model_id, priority) DO UPDATE
    SET provider_id = EXCLUDED.provider_id,
    provider_model_name = EXCLUDED.provider_model_name;

-- Made-up prices so the budget engine has something to charge (Sprint 4)
INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
SELECT p.id, m.id, 100000, 200000, TIMESTAMPTZ '2026-01-01 00:00:00+00'
FROM models m JOIN providers p ON p.code = 'ollama'
WHERE m.name IN ('llama3.2:1b', 'qwen2.5:0.5b')
    ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING;

-- WireMock needs a price too, or its route is skipped. Dearer than Ollama, so the hold uses this
-- price and the settle uses Ollama's (Sprint 7).
INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
SELECT p.id, m.id, 300000, 600000, TIMESTAMPTZ '2026-01-01 00:00:00+00'
FROM models m JOIN providers p ON p.code = 'wiremock'
WHERE m.name = 'llama3.2:1b'
    ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING;