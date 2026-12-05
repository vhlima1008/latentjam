ALTER TABLE metadata_artwork ADD COLUMN manual_lock BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX metadata_artwork_manual_selection ON metadata_artwork(entity_type, entity_id, artwork_type, manual_lock, is_primary, fetched_at DESC);
