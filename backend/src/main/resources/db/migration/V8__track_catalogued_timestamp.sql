ALTER TABLE tracks ADD COLUMN catalogued_at TIMESTAMPTZ NOT NULL DEFAULT now();
CREATE INDEX tracks_recently_catalogued ON tracks(catalogued_at DESC) WHERE available;
