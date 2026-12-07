-- Preserve an explicit distinction between a generated artist placeholder and a real photograph.
ALTER TABLE metadata_artwork
    DROP CONSTRAINT metadata_artwork_artwork_type_check;

ALTER TABLE metadata_artwork
    ADD CONSTRAINT metadata_artwork_artwork_type_check
    CHECK (artwork_type IN ('COVER','BACK_COVER','PHOTO','AVATAR','BANNER','BACKGROUND','THUMBNAIL','PLACEHOLDER'));
