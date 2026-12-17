CREATE TABLE api_job_health (
    name text PRIMARY KEY,
    interval_ms bigint NOT NULL,
    attempted_at timestamptz NOT NULL,
    completed_at timestamptz,
    duration_seconds double precision,
    failures bigint NOT NULL DEFAULT 0
);
