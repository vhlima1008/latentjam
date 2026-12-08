ALTER TABLE play_history ADD COLUMN event_id UUID;
CREATE UNIQUE INDEX play_history_user_event ON play_history(user_id, event_id) WHERE event_id IS NOT NULL;

CREATE TABLE user_taste_profiles (
    user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    revision BIGINT NOT NULL DEFAULT 0,
    built_revision BIGINT NOT NULL DEFAULT -1,
    profile_status TEXT NOT NULL DEFAULT 'COLD_START' CHECK (profile_status IN ('COLD_START', 'READY', 'BUILDING', 'FAILED')),
    profile_summary JSONB NOT NULL DEFAULT '{}'::jsonb,
    library_fingerprint TEXT,
    generated_at TIMESTAMPTZ,
    refresh_after TIMESTAMPTZ,
    last_error TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE user_recommendation_sets (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('SMART_MIX', 'WEEKLY_DISCOVERY', 'REDISCOVER', 'CONTINUE_LISTENING', 'RECOMMENDED_TRACKS')),
    stable_key TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT,
    personalized BOOLEAN NOT NULL DEFAULT FALSE,
    context TEXT,
    week_key TEXT,
    artwork_track_id TEXT REFERENCES tracks(id) ON DELETE SET NULL,
    track_count INTEGER NOT NULL DEFAULT 0 CHECK (track_count >= 0),
    duration_ms BIGINT NOT NULL DEFAULT 0 CHECK (duration_ms >= 0),
    artist_names TEXT[] NOT NULL DEFAULT '{}',
    generated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    refresh_at TIMESTAMPTZ,
    UNIQUE(user_id, kind, stable_key)
);
CREATE INDEX user_recommendation_sets_user_kind ON user_recommendation_sets(user_id, kind, refresh_at);

CREATE TABLE user_recommendation_items (
    set_id UUID NOT NULL REFERENCES user_recommendation_sets(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position >= 0),
    score REAL NOT NULL DEFAULT 0,
    PRIMARY KEY(set_id, track_id),
    UNIQUE(set_id, position)
);
CREATE INDEX user_recommendation_items_track ON user_recommendation_items(track_id);

CREATE TABLE recommendation_feedback (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    track_id TEXT NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
    feedback TEXT NOT NULL CHECK (feedback IN ('LIKE', 'NOT_INTERESTED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(user_id, track_id)
);
