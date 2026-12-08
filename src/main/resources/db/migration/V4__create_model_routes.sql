CREATE TABLE model_routes (
    id                  BIGSERIAL    PRIMARY KEY,
    model_id            BIGINT       NOT NULL REFERENCES models (id),
    provider_id         BIGINT       NOT NULL REFERENCES providers (id),
    provider_model_name VARCHAR(200) NOT NULL,
    priority            INT          NOT NULL CHECK (priority > 0),
    is_active           BOOLEAN      NOT NULL DEFAULT TRUE,
    CONSTRAINT uq_model_routes_model_priority UNIQUE (model_id, priority)
);

CREATE INDEX idx_model_routes_provider ON model_routes (provider_id);