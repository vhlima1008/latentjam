CREATE TABLE metadata_provider_metrics (
    provider TEXT PRIMARY KEY,
    request_count BIGINT NOT NULL DEFAULT 0,
    rate_limit_count BIGINT NOT NULL DEFAULT 0,
    last_success_at TIMESTAMPTZ,
    last_error_at TIMESTAMPTZ,
    last_error TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE metadata_albums ADD COLUMN artist_credit TEXT;
ALTER TABLE metadata_artists ADD COLUMN members TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE metadata_track_details ADD COLUMN work_mbids TEXT[] NOT NULL DEFAULT '{}';
