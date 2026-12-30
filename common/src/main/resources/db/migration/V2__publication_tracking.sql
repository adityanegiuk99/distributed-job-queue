ALTER TABLE jobs ADD COLUMN last_published_at TIMESTAMPTZ;
CREATE INDEX jobs_republish_idx ON jobs (last_published_at NULLS FIRST, available_at)
    WHERE status IN ('QUEUED', 'RETRYING');
