CREATE TABLE workers (
    id VARCHAR(128) PRIMARY KEY,
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'STOPPING'))
);

CREATE TABLE jobs (
    id UUID PRIMARY KEY,
    type VARCHAR(40) NOT NULL CHECK (type IN ('SIMULATED_EMAIL', 'IMAGE_RESIZE')),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    idempotency_key VARCHAR(200) NOT NULL UNIQUE,
    request_hash VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'QUEUED'
        CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'RETRYING', 'DEAD')),
    attempts INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5 CHECK (max_attempts > 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    claim_token UUID,
    worker_id VARCHAR(128) REFERENCES workers(id),
    lease_expires_at TIMESTAMPTZ,
    result JSONB,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    CONSTRAINT jobs_attempts_valid CHECK (attempts >= 0 AND attempts <= max_attempts),
    CONSTRAINT jobs_lease_consistent CHECK (
        (status = 'RUNNING' AND claim_token IS NOT NULL AND worker_id IS NOT NULL AND lease_expires_at IS NOT NULL)
        OR (status <> 'RUNNING' AND claim_token IS NULL AND worker_id IS NULL AND lease_expires_at IS NULL)
    ),
    CONSTRAINT jobs_completion_consistent CHECK (
        (status IN ('SUCCEEDED', 'DEAD') AND completed_at IS NOT NULL)
        OR (status NOT IN ('SUCCEEDED', 'DEAD') AND completed_at IS NULL)
    )
);

CREATE INDEX jobs_ready_idx ON jobs (available_at, id)
    WHERE status IN ('QUEUED', 'RETRYING');
CREATE INDEX jobs_expired_lease_idx ON jobs (lease_expires_at)
    WHERE status = 'RUNNING';
CREATE INDEX jobs_status_created_idx ON jobs (status, created_at DESC, id);
