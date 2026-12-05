ALTER TABLE tracks ADD COLUMN local_metadata JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE tracks ADD COLUMN local_metadata_scanned BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE metadata_artists (
    id UUID PRIMARY KEY,
    identity_key TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    sort_name TEXT,
    artist_type TEXT,
    country TEXT,
    area TEXT,
    begin_date TEXT,
    end_date TEXT,
    description TEXT,
    website TEXT,
    musicbrainz_id TEXT UNIQUE,
    wikidata_id TEXT,
    aliases TEXT[] NOT NULL DEFAULT '{}',
    genres TEXT[] NOT NULL DEFAULT '{}',
    match_status TEXT NOT NULL DEFAULT 'UNMATCHED' CHECK (match_status IN ('MATCHED','NEEDS_REVIEW','UNMATCHED','FAILED','PENDING')),
    manual_lock BOOLEAN NOT NULL DEFAULT FALSE,
    enriched_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX metadata_artists_name ON metadata_artists(lower(name));
CREATE INDEX metadata_artists_wikidata ON metadata_artists(wikidata_id) WHERE wikidata_id IS NOT NULL;

CREATE TABLE metadata_albums (
    id UUID PRIMARY KEY,
    identity_key TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL,
    primary_artist_id UUID REFERENCES metadata_artists(id) ON DELETE SET NULL,
    release_mbid TEXT UNIQUE,
    release_group_mbid TEXT,
    release_type TEXT,
    secondary_types TEXT[] NOT NULL DEFAULT '{}',
    release_date TEXT,
    original_release_date TEXT,
    country TEXT,
    labels JSONB NOT NULL DEFAULT '[]'::jsonb,
    barcode TEXT,
    catalog_number TEXT,
    genres TEXT[] NOT NULL DEFAULT '{}',
    description TEXT,
    media_count INTEGER,
    official_track_count INTEGER,
    match_status TEXT NOT NULL DEFAULT 'UNMATCHED' CHECK (match_status IN ('MATCHED','NEEDS_REVIEW','UNMATCHED','FAILED','PENDING')),
    manual_lock BOOLEAN NOT NULL DEFAULT FALSE,
    enriched_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX metadata_albums_title ON metadata_albums(lower(title));
CREATE INDEX metadata_albums_release_group ON metadata_albums(release_group_mbid) WHERE release_group_mbid IS NOT NULL;

CREATE TABLE metadata_track_details (
    track_id TEXT PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    release_track_mbid TEXT,
    recording_mbid TEXT,
    release_mbid TEXT,
    release_group_mbid TEXT,
    isrcs TEXT[] NOT NULL DEFAULT '{}',
    acoustid_id TEXT,
    acoustid_fingerprint TEXT,
    composers TEXT[] NOT NULL DEFAULT '{}',
    genres TEXT[] NOT NULL DEFAULT '{}',
    release_date TEXT,
    original_release_date TEXT,
    reference_duration_ms BIGINT,
    total_tracks INTEGER,
    total_discs INTEGER,
    replaygain_track_gain TEXT,
    replaygain_track_peak TEXT,
    codec TEXT,
    bitrate INTEGER,
    sample_rate INTEGER,
    bit_depth INTEGER,
    channels INTEGER,
    artist_id UUID REFERENCES metadata_artists(id) ON DELETE SET NULL,
    album_id UUID REFERENCES metadata_albums(id) ON DELETE SET NULL,
    match_status TEXT NOT NULL DEFAULT 'UNMATCHED' CHECK (match_status IN ('MATCHED','NEEDS_REVIEW','UNMATCHED','FAILED','PENDING')),
    match_score DOUBLE PRECISION,
    match_method TEXT,
    match_evidence JSONB NOT NULL DEFAULT '{}'::jsonb,
    duplicate_sha256 TEXT,
    manual_lock BOOLEAN NOT NULL DEFAULT FALSE,
    enriched_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX metadata_track_recording ON metadata_track_details(recording_mbid) WHERE recording_mbid IS NOT NULL;
CREATE INDEX metadata_track_isrcs ON metadata_track_details USING GIN(isrcs);
CREATE INDEX metadata_track_duplicate_hash ON metadata_track_details(duplicate_sha256) WHERE duplicate_sha256 IS NOT NULL;
CREATE INDEX metadata_track_match_status ON metadata_track_details(match_status);

CREATE TABLE metadata_track_artists (
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    artist_id UUID NOT NULL REFERENCES metadata_artists(id) ON DELETE CASCADE,
    credit TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'ARTIST',
    position INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(track_id, artist_id, role, position)
);
CREATE INDEX metadata_track_artists_artist ON metadata_track_artists(artist_id, track_id);

CREATE TABLE metadata_album_tracks (
    album_id UUID NOT NULL REFERENCES metadata_albums(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    medium_number INTEGER,
    track_number INTEGER,
    position INTEGER NOT NULL,
    official_track BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY(album_id, track_id),
    UNIQUE(album_id, position)
);
CREATE INDEX metadata_album_tracks_track ON metadata_album_tracks(track_id);

CREATE TABLE metadata_release_tracks (
    id UUID PRIMARY KEY,
    album_id UUID NOT NULL REFERENCES metadata_albums(id) ON DELETE CASCADE,
    medium_number INTEGER,
    track_number INTEGER,
    position INTEGER NOT NULL,
    title TEXT NOT NULL,
    duration_ms BIGINT,
    recording_mbid TEXT,
    release_track_mbid TEXT,
    artist_credit TEXT,
    local_track_id TEXT REFERENCES tracks(id) ON DELETE SET NULL,
    UNIQUE(album_id, position),
    UNIQUE(album_id, release_track_mbid)
);
CREATE INDEX metadata_release_tracks_recording ON metadata_release_tracks(recording_mbid) WHERE recording_mbid IS NOT NULL;
CREATE INDEX metadata_release_tracks_local ON metadata_release_tracks(local_track_id) WHERE local_track_id IS NOT NULL;

CREATE TABLE metadata_sources (
    id BIGSERIAL PRIMARY KEY,
    entity_type TEXT NOT NULL CHECK (entity_type IN ('ARTIST','ALBUM','TRACK')),
    entity_id TEXT NOT NULL,
    field_name TEXT NOT NULL,
    provider TEXT NOT NULL,
    external_id TEXT,
    source_url TEXT,
    confidence DOUBLE PRECISION,
    license TEXT,
    attribution TEXT,
    storage_allowed BOOLEAN,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(entity_type, entity_id, field_name, provider, external_id)
);
CREATE INDEX metadata_sources_entity ON metadata_sources(entity_type, entity_id);

CREATE TABLE metadata_artwork (
    id UUID PRIMARY KEY,
    entity_type TEXT NOT NULL CHECK (entity_type IN ('ARTIST','ALBUM','TRACK')),
    entity_id TEXT NOT NULL,
    artwork_type TEXT NOT NULL CHECK (artwork_type IN ('COVER','BACK_COVER','PHOTO','BANNER','BACKGROUND','THUMBNAIL','PLACEHOLDER')),
    provider TEXT NOT NULL,
    external_id TEXT,
    source_url TEXT,
    image_url TEXT,
    cache_path TEXT,
    mime_type TEXT,
    width INTEGER,
    height INTEGER,
    sha256 TEXT,
    creator TEXT,
    attribution TEXT,
    license TEXT,
    license_url TEXT,
    storage_allowed BOOLEAN NOT NULL DEFAULT FALSE,
    is_primary BOOLEAN NOT NULL DEFAULT FALSE,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ,
    UNIQUE(entity_type, entity_id, artwork_type, provider, external_id)
);
CREATE INDEX metadata_artwork_entity ON metadata_artwork(entity_type, entity_id, artwork_type, is_primary);
CREATE INDEX metadata_artwork_hash ON metadata_artwork(sha256) WHERE sha256 IS NOT NULL;

CREATE TABLE metadata_match_candidates (
    id UUID PRIMARY KEY,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    provider TEXT NOT NULL,
    external_id TEXT NOT NULL,
    score DOUBLE PRECISION NOT NULL CHECK (score BETWEEN 0 AND 1),
    method TEXT NOT NULL,
    evidence JSONB NOT NULL DEFAULT '{}'::jsonb,
    state TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','CONFIRMED','REJECTED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    reviewed_at TIMESTAMPTZ,
    UNIQUE(track_id, provider, external_id)
);
CREATE INDEX metadata_candidates_review ON metadata_match_candidates(state, score DESC);

CREATE TABLE metadata_jobs (
    id UUID PRIMARY KEY,
    job_type TEXT NOT NULL DEFAULT 'ENRICH_TRACK' CHECK (job_type IN ('ENRICH_TRACK','REFRESH_TRACK','FINGERPRINT')),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','COMPLETED','FAILED','CANCELLED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    locked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX metadata_jobs_active_track ON metadata_jobs(job_type, track_id) WHERE status IN ('QUEUED','RUNNING');
CREATE INDEX metadata_jobs_ready ON metadata_jobs(status, next_attempt_at, created_at);

CREATE TABLE metadata_job_control (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    paused BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO metadata_job_control(singleton, paused) VALUES (TRUE, FALSE) ON CONFLICT(singleton) DO NOTHING;

CREATE TABLE metadata_provider_cache (
    provider TEXT NOT NULL,
    cache_key TEXT NOT NULL,
    response_status INTEGER NOT NULL,
    response_json JSONB,
    etag TEXT,
    last_modified TEXT,
    fetched_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(provider, cache_key)
);
CREATE INDEX metadata_provider_cache_expiry ON metadata_provider_cache(expires_at);
