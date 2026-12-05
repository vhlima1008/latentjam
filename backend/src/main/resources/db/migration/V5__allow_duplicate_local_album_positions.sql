-- Local libraries can contain multiple files with the same album and track number
-- (for example, duplicate copies or differing editions). Keep both physical files.
ALTER TABLE metadata_album_tracks
    DROP CONSTRAINT IF EXISTS metadata_album_tracks_album_id_position_key;

CREATE INDEX metadata_album_tracks_album_position
    ON metadata_album_tracks(album_id, position);
