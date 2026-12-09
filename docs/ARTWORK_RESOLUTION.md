# Artwork resolution

LatentJam returns one resolved artwork descriptor for each artist, album, and track. The descriptor is produced by the Kotlin metadata repository and is attached to existing DTOs; the browser does not issue per-card lookup requests. The PostgreSQL catalog remains the source of truth for selected artwork and palette identity.

## Resolution order

Resolution is a finite, batched lookup. Related entities are queried for real images only; their fallback descriptors are never recursively resolved.

| Entity | Candidate order |
| --- | --- |
| Artist | Artist photo; real cover from a local album; real artwork from a local track (including embedded local art); generated artist avatar |
| Album | Album cover; embedded cover from a local album track; real artwork attached to a local track; associated artist photo; generated album cover |
| Track with an album | Track artwork; its embedded local cover; album and album-track artwork; associated artist photo; generated album cover |
| Track without an album | Track artwork; embedded local cover; associated artist photo; generated track cover using the track title and artist |

Within a source group, a manual selection wins, followed by the primary candidate, larger images, a square aspect ratio, and the newest record. Candidate descriptors include ordered alternatives (up to 12 for tracks/artists and 16 for albums) so the shared React component can advance after an image load error. If an image is unavailable or every listed candidate fails, the descriptor's generated fallback is rendered locally. This keeps resolution finite and prevents artwork endpoints from calling one another.

Generated artwork never counts as a real candidate for a related entity. A generated album fallback is shared by its tracks, including its palette, title, and artist line; tracks with album relationships do not persist a duplicate track-level generated file. Background jobs persist a raster only when the resolver has no real image available through the entity's relationships. A fallback is virtual until the background metadata job stores a raster; the API can return it with an empty `url` and a complete `fallback` descriptor.

## API descriptor

The additive `artwork` field is present on artist and album summaries/details, track details and player `TrackDto`s, plus recommendation/home items that carry an image. Legacy `artworkUrl` and `coverUrl` remain for compatibility.

The server state is one of `REAL`, `INHERITED`, or `GENERATED`. `LOADING` is a browser-only state while an image request is pending. A descriptor contains:

- `id`, `url`, `type`, `provider`, `entityType`, `entityId`.
- `state`, `representationType`, `inherited`, and `generated`.
- `sourceEntityType` and `sourceEntityId` for inherited images.
- `attribution`, `license`, `licenseUrl`, and source URL when supplied by the provider.
- `artworkRevision` for cache invalidation, and `alternatives` in preference order.
- `paletteId`, `palette`, `templateId`, and `fallback` for generated art.

Example resolved image:

```json
{
  "id": "artwork-id",
  "url": "/api/artwork/artwork-id?rev=3",
  "type": "COVER",
  "provider": "COVER_ART_ARCHIVE",
  "entityType": "TRACK",
  "entityId": "track-sha256",
  "state": "INHERITED",
  "representationType": "INHERITED_ARTWORK",
  "inherited": true,
  "generated": false,
  "sourceEntityType": "ALBUM",
  "sourceEntityId": "album-uuid",
  "artworkRevision": 3,
  "alternatives": []
}
```

Example virtual generated fallback:

```json
{
  "id": "fallback:ALBUM:album-uuid",
  "url": "",
  "type": "COVER",
  "provider": "LATENTJAM_FALLBACK",
  "entityType": "ALBUM",
  "entityId": "album-uuid",
  "state": "GENERATED",
  "representationType": "GENERATED_ALBUM",
  "inherited": false,
  "generated": true,
  "sourceEntityType": "ALBUM",
  "sourceEntityId": "album-uuid",
  "paletteId": "teal",
  "templateId": "release-cover-v4",
  "artworkRevision": 1,
  "fallback": {
    "title": "Album title",
    "subtitle": "Artist name",
    "templateId": "release-cover-v4",
    "paletteId": "teal",
    "palette": {
      "id": "teal",
      "primaryColor": "#1E5E5B",
      "secondaryColor": "#358985",
      "accentColor": "#A4DED1",
      "textColor": "#FFFFFF",
      "shapeColor": "#FFFFFF",
      "shapeSecondaryColor": "#123C3B",
      "shapeOpacity": 0.14,
      "secondaryShapeOpacity": 0.2
    }
  },
  "alternatives": []
}
```

Artist fallback uses `artist-monogram-v4` and includes a Unicode-safe `fallback.monogram`. The generated artist bitmap omits title text; the UI renders the monogram in the circle. Generated album/standalone-track cards carry title and artist text. Fallback presentation never adds a brand label.

## Palette persistence

Migration `V10__universal_artwork_resolution.sql` creates `metadata_artwork_identity` and adds artwork revision/palette/fallback fields. Each existing catalog entity is backfilled to one of nine finite One UI-inspired palettes. New entities receive a deterministic palette from their stable internal ID, then the assigned palette is persisted. `ensureArtworkPalette` reads the persisted value; requests from another session, device, or process therefore use the same variant. Artwork palette colors affect generated branches only.

When an artwork row's display content changes, `revision` increments and the internal image URL includes `?rev=...`. Candidate selection is recomputed from persisted relationships on normal reads, so newly discovered real images take priority over stored or virtual generated art without acoustic reindexing.

## Frontend behavior

The central `Artwork` component is used by artist/album cards, track rows, recommendation cards, and player surfaces. It renders real and inherited images without color filters, gradients, shapes, monograms, or fallback overlays. Generated descriptors may use the One UI palette and decorative treatments. The artist presentation is circular; album and track covers remain square with existing One UI rounding.

While a candidate loads, the component shows the temporary sound-wave placeholder. A failed candidate advances to the next URL; after the candidate queue is exhausted it renders the descriptor's generated fallback. The placeholder is not the final representation. Image errors do not rewrite metadata or replace a stored real image.

## Validation

The PostgreSQL repository regression exercises this sequence against an isolated PostgreSQL/pgvector database: album cover over artist photo for a track; artist fallback to its local album cover; album and track fallback to an artist photo; album and artist inheritance from track artwork; and generated fallbacks after all real candidates are removed. It also checks that the bootstrap scan suppresses redundant fallbacks, that album tracks share the album palette, and that the virtual fallback includes title and artist. Renderer unit tests cover deterministic palette assignment, Unicode initials, local generic backgrounds, and brand-label removal. A high-key white background fixture checks a representative title-area pixel against white text at a contrast ratio of at least 4.5:1; this is a focused regression sample, not a whole-image accessibility certification.

No music file or production database is modified by this feature. Artwork candidates remain attributed to their source provider, and generic raster backgrounds are drawn only from the reviewed, locally bundled assets documented in [FALLBACK_ARTWORK_ASSETS.md](FALLBACK_ARTWORK_ASSETS.md).
