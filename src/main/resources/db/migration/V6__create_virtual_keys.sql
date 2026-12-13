CREATE TABLE virtual_keys (
    id                  BIGSERIAL    PRIMARY KEY,
    key_hash            CHAR(64)     NOT NULL UNIQUE,   -- SHA-256 hex
    key_prefix          VARCHAR(20)  NOT NULL,          -- "sk-llmux-ab12", for display
    team_id             BIGINT       NOT NULL REFERENCES teams (id),
    owner_id            VARCHAR(255),
    budget_limit_micros BIGINT       NOT NULL CHECK (budget_limit_micros >= 0),
    budget_spent_micros BIGINT       NOT NULL DEFAULT 0,
    rpm_limit           INT          NOT NULL CHECK (rpm_limit > 0),
    tpm_limit           INT          NOT NULL CHECK (tpm_limit > 0),
    is_active           BOOLEAN      NOT NULL DEFAULT TRUE,
    expires_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_virtual_keys_team ON virtual_keys (team_id);