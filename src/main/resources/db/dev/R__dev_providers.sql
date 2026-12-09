-- Dev profile only. Re-runs whenever this file changes, so every insert is idempotent.
INSERT INTO providers (code, display_name, auth_scheme, config) VALUES
    ('ollama',   'Ollama (local)',  'BEARER_TOKEN', '{"base_url": "http://localhost:11434/v1"}'),
    ('wiremock', 'WireMock (mock)', 'BEARER_TOKEN', '{"base_url": "http://localhost:8089/v1"}')
    ON CONFLICT (code) DO NOTHING;

INSERT INTO models (name) VALUES ('llama3.2:1b'), ('qwen2.5:0.5b')
    ON CONFLICT (name) DO NOTHING;

INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
SELECT m.id, p.id, m.name, 1
FROM models m JOIN providers p ON p.code = 'ollama'
WHERE m.name IN ('llama3.2:1b', 'qwen2.5:0.5b')
    ON CONFLICT (model_id, priority) DO NOTHING;

-- Made-up prices so the budget engine has something to charge (Sprint 4)
INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
SELECT p.id, m.id, 100000, 200000, TIMESTAMPTZ '2026-01-01 00:00:00+00'
FROM models m JOIN providers p ON p.code = 'ollama'
WHERE m.name IN ('llama3.2:1b', 'qwen2.5:0.5b')
    ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING;