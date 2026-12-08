CREATE TABLE virtual_key_allowed_models (
    virtual_key_id BIGINT NOT NULL REFERENCES virtual_keys (id) ON DELETE CASCADE,
    model_id       BIGINT NOT NULL REFERENCES models (id),
    PRIMARY KEY (virtual_key_id, model_id)
);