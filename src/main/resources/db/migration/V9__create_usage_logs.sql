-- One row per request that passed authentication and validation, written by the Kafka consumer
CREATE TABLE usage_logs (
    id                BIGSERIAL    PRIMARY KEY,
    request_id        VARCHAR(36)  NOT NULL UNIQUE,   -- a redelivered event can't be charged twice
    virtual_key_id    BIGINT       NOT NULL REFERENCES virtual_keys (id),
    team_id           BIGINT       NOT NULL REFERENCES teams (id),
    model             VARCHAR(100) NOT NULL,          -- as the client sent it, so it may not exist
    provider_code     VARCHAR(50),                    -- null if no provider answered
    status            VARCHAR(50)  NOT NULL,          -- 'success' or the error type
    prompt_tokens     INT,                            -- null if unknown
    completion_tokens INT,
    cost_micros       BIGINT       NOT NULL CHECK (cost_micros >= 0),
    streamed          BOOLEAN      NOT NULL,
    latency_ms        BIGINT       NOT NULL,
    created_at        TIMESTAMPTZ  NOT NULL           -- when the request arrived, not when the row was written
);

CREATE INDEX idx_usage_logs_key_created ON usage_logs (virtual_key_id, created_at DESC);