-- V8 assigned its migration timestamp to tracks that were already in the catalog.
-- Those rows have no reliable historical added date, so keep them out of the
-- "recently added" feed while retaining timestamps for tracks discovered later.
UPDATE tracks
SET catalogued_at = NULL
WHERE catalogued_at <= (
    SELECT installed_at FROM schema_migrations WHERE version = 'V8'
);

ALTER TABLE tracks ALTER COLUMN catalogued_at DROP NOT NULL;
ALTER TABLE tracks ALTER COLUMN catalogued_at DROP DEFAULT;
DROP INDEX IF EXISTS tracks_recently_catalogued;
CREATE INDEX tracks_recently_catalogued
    ON tracks(catalogued_at DESC)
    WHERE available AND catalogued_at IS NOT NULL;
