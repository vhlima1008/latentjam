CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE users (
    id UUID PRIMARY KEY,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('OWNER', 'MEMBER')),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    password_change_required BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE auth_sessions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    refresh_hash BYTEA NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    rotated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ
);
CREATE INDEX auth_sessions_user_active ON auth_sessions(user_id, expires_at) WHERE revoked_at IS NULL;

CREATE TABLE tracks (
    id TEXT PRIMARY KEY,
    relative_path TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL,
    artist TEXT,
    album TEXT,
    album_artist TEXT,
    genre TEXT,
    year INTEGER,
    track_number INTEGER,
    disc_number INTEGER,
    duration_ms BIGINT,
    mime_type TEXT NOT NULL,
    extension TEXT NOT NULL,
    file_size BIGINT NOT NULL,
    modified_ms BIGINT NOT NULL,
    source_revision TEXT NOT NULL,
    cover_available BOOLEAN NOT NULL DEFAULT FALSE,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX tracks_title_folded ON tracks (lower(title));
CREATE INDEX tracks_artist_folded ON tracks (lower(artist));
CREATE INDEX tracks_album_folded ON tracks (lower(album));
CREATE INDEX tracks_available ON tracks (available, title);

CREATE TABLE smart_vectors (
    index_kind TEXT NOT NULL CHECK (index_kind IN ('audio', 'text', 'semantic_text', 'energy')),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    model_version TEXT NOT NULL,
    embedding VECTOR NOT NULL CHECK (vector_dims(embedding) BETWEEN 1 AND 960),
    identity TEXT NOT NULL,
    PRIMARY KEY (index_kind, model_version, track_id)
);
CREATE TABLE smart_failed_tracks (
    index_kind TEXT NOT NULL CHECK (index_kind IN ('audio', 'text', 'semantic_text', 'energy')),
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    model_version TEXT NOT NULL,
    identity TEXT NOT NULL,
    PRIMARY KEY (index_kind, model_version, track_id)
);
CREATE INDEX smart_vectors_track ON smart_vectors(track_id);

CREATE TABLE playlists (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    keep_in_smart BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(user_id, name)
);
CREATE TABLE playlist_tracks (
    playlist_id UUID NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    PRIMARY KEY (playlist_id, track_id),
    UNIQUE (playlist_id, position)
);

CREATE TABLE favorites (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(user_id, track_id)
);

CREATE TABLE play_history (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    started_at_ms BIGINT NOT NULL,
    played_ms BIGINT NOT NULL DEFAULT 0 CHECK (played_ms >= 0),
    duration_ms BIGINT,
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    skipped BOOLEAN NOT NULL DEFAULT FALSE,
    smart_sourced BOOLEAN NOT NULL DEFAULT FALSE,
    start_kind TEXT NOT NULL DEFAULT 'UNKNOWN',
    surface TEXT,
    album_parent BOOLEAN NOT NULL DEFAULT FALSE,
    shuffle_off BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX play_history_user_recent ON play_history(user_id, started_at_ms DESC);

CREATE TABLE user_preferences (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    crossfade_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    crossfade_seconds INTEGER NOT NULL DEFAULT 5 CHECK (crossfade_seconds BETWEEN 0 AND 12),
    learn_from_habits BOOLEAN NOT NULL DEFAULT TRUE,
    save_history BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE analysis_jobs (
    id UUID PRIMARY KEY,
    requested_by UUID NOT NULL REFERENCES users(id),
    status TEXT NOT NULL CHECK (status IN ('QUEUED', 'SCANNING', 'RUNNING', 'PAUSED', 'COMPLETED', 'FAILED')),
    total INTEGER NOT NULL DEFAULT 0,
    processed INTEGER NOT NULL DEFAULT 0,
    metadata_processed INTEGER NOT NULL DEFAULT 0,
    succeeded INTEGER NOT NULL DEFAULT 0,
    failed INTEGER NOT NULL DEFAULT 0,
    pause_requested BOOLEAN NOT NULL DEFAULT FALSE,
    current_path TEXT,
    error_summary TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ
);
CREATE INDEX analysis_jobs_recent ON analysis_jobs(created_at DESC);

CREATE TABLE admin_events (
    id BIGSERIAL PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES users(id),
    event_type TEXT NOT NULL,
    target_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX admin_events_recent ON admin_events(occurred_at DESC);
