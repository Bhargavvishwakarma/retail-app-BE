CREATE TABLE IF NOT EXISTS platform.users (
    id UUID PRIMARY KEY,
    email VARCHAR(255) NOT NULL,
    password_hash VARCHAR(255),
    name VARCHAR(255) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    google_sub VARCHAR(255),
    token_version INTEGER NOT NULL DEFAULT 0,
    workspace_theme VARCHAR(20) NOT NULL DEFAULT 'forest',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_platform_users_status CHECK (status IN ('ACTIVE', 'INACTIVE', 'SUSPENDED')),
    CONSTRAINT uq_platform_users_email UNIQUE (email),
    CONSTRAINT uq_platform_users_google_sub UNIQUE (google_sub)
);

CREATE INDEX IF NOT EXISTS ix_platform_users_status ON platform.users(status);
