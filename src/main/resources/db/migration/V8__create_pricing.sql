-- Prices in micro-USD per 1M tokens: $2.50 / 1M = 2500000
CREATE TABLE pricing (
    id                         BIGSERIAL   PRIMARY KEY,
    provider_id                BIGINT      NOT NULL REFERENCES providers (id),
    model_id                   BIGINT      NOT NULL REFERENCES models (id),
    input_micros_per_million   BIGINT      NOT NULL CHECK (input_micros_per_million >= 0),
    output_micros_per_million  BIGINT      NOT NULL CHECK (output_micros_per_million >= 0),
    effective_from             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_pricing UNIQUE (provider_id, model_id, effective_from)
);