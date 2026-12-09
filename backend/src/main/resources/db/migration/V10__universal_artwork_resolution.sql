CREATE TABLE metadata_artwork_identity (
    entity_type TEXT NOT NULL CHECK (entity_type IN ('ARTIST','ALBUM','TRACK')),
    entity_id TEXT NOT NULL,
    palette_id TEXT NOT NULL CHECK (palette_id IN ('lime','green','teal','cyan','blue','violet','pink','red','orange')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(entity_type, entity_id)
);

ALTER TABLE metadata_artwork
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN palette_id TEXT,
    ADD COLUMN fallback_title TEXT,
    ADD COLUMN fallback_subtitle TEXT,
    ADD COLUMN template_id TEXT;

-- Palette selection is a finite deterministic mapping. Use the first MD5 byte of
-- "ENTITY_TYPE|ENTITY_ID" so existing catalog entities keep the same variant after
-- restarts and across application nodes.
WITH entities AS (
    SELECT 'ARTIST'::text AS entity_type, id::text AS entity_id FROM metadata_artists
    UNION ALL
    SELECT 'ALBUM', id::text FROM metadata_albums
    UNION ALL
    SELECT 'TRACK', id FROM tracks
), indexed AS (
    SELECT entity_type, entity_id,
        mod(
            (strpos('0123456789abcdef', substring(md5(entity_type || '|' || entity_id), 1, 1)) - 1) * 16 +
            (strpos('0123456789abcdef', substring(md5(entity_type || '|' || entity_id), 2, 1)) - 1),
            9
        ) AS palette_index
    FROM entities
)
INSERT INTO metadata_artwork_identity(entity_type, entity_id, palette_id)
SELECT entity_type, entity_id,
    CASE palette_index
        WHEN 0 THEN 'lime' WHEN 1 THEN 'green' WHEN 2 THEN 'teal'
        WHEN 3 THEN 'cyan' WHEN 4 THEN 'blue' WHEN 5 THEN 'violet'
        WHEN 6 THEN 'pink' WHEN 7 THEN 'red' ELSE 'orange'
    END
FROM indexed
ON CONFLICT(entity_type, entity_id) DO NOTHING;

UPDATE metadata_artwork w
SET palette_id=i.palette_id
FROM metadata_artwork_identity i
WHERE i.entity_type=w.entity_type AND i.entity_id=w.entity_id AND w.palette_id IS NULL;

UPDATE metadata_artwork w SET
    fallback_title=CASE w.entity_type
        WHEN 'ARTIST' THEN (SELECT a.name FROM metadata_artists a WHERE a.id::text=w.entity_id)
        WHEN 'ALBUM' THEN (SELECT al.title FROM metadata_albums al WHERE al.id::text=w.entity_id)
        WHEN 'TRACK' THEN (SELECT t.title FROM tracks t WHERE t.id=w.entity_id)
    END,
    fallback_subtitle=CASE w.entity_type
        WHEN 'ALBUM' THEN coalesce((SELECT nullif(al.artist_credit,'') FROM metadata_albums al WHERE al.id::text=w.entity_id),
            (SELECT artist.name FROM metadata_albums al JOIN metadata_artists artist ON artist.id=al.primary_artist_id WHERE al.id::text=w.entity_id))
        WHEN 'TRACK' THEN (SELECT coalesce(nullif(t.artist,''), nullif(t.album_artist,'')) FROM tracks t WHERE t.id=w.entity_id)
        ELSE NULL
    END,
    template_id=CASE WHEN w.entity_type='ARTIST' THEN 'artist-monogram-v4' ELSE 'release-cover-v4' END
WHERE w.provider='LATENTJAM_FALLBACK';

CREATE INDEX metadata_artwork_palette ON metadata_artwork_identity(palette_id);
