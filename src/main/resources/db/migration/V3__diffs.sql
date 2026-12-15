-- Commit IDs from each push payload, so the diff can be fetched later. Nullable: older rows have none.
ALTER TABLE events ADD COLUMN before_sha TEXT, ADD COLUMN after_sha TEXT;

-- A diff between two commit IDs never changes, so it is cached permanently.
CREATE TABLE diff_cache (
    repo      TEXT        NOT NULL,
    base_sha  TEXT        NOT NULL,
    head_sha  TEXT        NOT NULL,
    diff      JSONB       NOT NULL,
    cached_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (repo, base_sha, head_sha)
);
