CREATE TABLE providers (
    id               BIGSERIAL    PRIMARY KEY,
    code             VARCHAR(50)  NOT NULL UNIQUE,
    display_name     VARCHAR(100) NOT NULL,
    auth_scheme      VARCHAR(30)  NOT NULL
        CHECK (auth_scheme IN ('BEARER_TOKEN', 'API_KEY_HEADER', 'AWS_SIGV4')),
    config           JSONB        NOT NULL DEFAULT '{}'::jsonb,
    encrypted_secret TEXT,
    is_active        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);