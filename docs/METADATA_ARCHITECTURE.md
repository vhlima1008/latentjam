# Music Metadata Service

Status: implementation is in the existing Kotlin/Ktor application. External enrichment is opt-in per Owner operation; startup only synchronizes records already in the catalog. The feature does not change the audio model, embeddings, playlists, favorites, history, or files under `/music`.

## Runtime layout

`MetadataService` is a module inside the application container. It uses the existing PostgreSQL connection pool, `CatalogRepository`, `LibraryScanner`, Ktor authentication, and the application's coroutine scope. There is no metadata worker container or message broker.

The metadata worker claims durable rows from `metadata_jobs` using `FOR UPDATE SKIP LOCKED`. A partial unique index prevents two active jobs of the same type for one track. On restart, running metadata jobs return to `QUEUED`; completed work and cache entries remain in PostgreSQL. Jobs retry transient I/O, HTTP 429, and HTTP 5xx failures with bounded exponential backoff and jitter. Permanent parse/validation errors are isolated to their track. Worker concurrency is configurable from 1 to 2.

`POST /api/admin/index` remains the library filesystem scan and original SMART/ONNX analysis operation. The Admin button calls it with `refreshMetadata=true`; after scanner synchronization, the same job enqueues `REFRESH_TRACK` for every available catalog track, including tracks with prior matches, then continues ONNX analysis. Metadata enrichment remains asynchronous in the existing worker. If metadata is disabled, the route still starts scanning and ONNX analysis, omits metadata jobs, and returns `202` with a warning for the frontend. When metadata is enabled, the query flag skips tracks that already have an active metadata job. Other callers retain the previous behavior: unmatched rows are enqueued only when `METADATA_AUTO_ENRICH=true`. `POST /api/admin/metadata/scan` queues enrichment for already cataloged tracks; it does not trigger an audio embedding run. New Syncthing files enter the catalog after the Owner starts the existing library scan.

## Local catalog and canonical identities

The existing `tracks.id` remains the SHA-256 of the relative path. It continues to identify one physical library entry and remains the key used by history, playlists, favorites, and embeddings. `tracks.local_metadata` stores bounded FFprobe tags as JSONB, and `metadata_track_details` stores the normalized/enriched fields for that file.

The canonical local artist identity is normalized artist/album-artist text until a reliable MusicBrainz ID is resolved. The canonical local album identity is the embedded MusicBrainz Release MBID when valid; otherwise it is normalized album title plus artist. Resolving external identity does not merge or delete physical tracks. `metadata_release_tracks` is the external edition tracklist, while `metadata_album_tracks` links files actually present in the local library.

Recording MBIDs are deliberately not unique across local files. One recording can be represented by several files, editions, encodings, or duplicates. The Owner duplicate endpoint reports multiple available files sharing a confirmed Recording MBID; it never deletes, hides, or consolidates them. Files without a trusted common recording ID are not reported as confirmed duplicates.

## Resolution and confidence

Resolution order is: already confirmed internal match, valid embedded Recording MBID, Release Track MBID (resolved separately from Recording MBID), ISRC, MusicBrainz text search, then optional AcoustID fingerprint lookup when enabled and candidates are missing or tied. User-provided paths, playlist/history data, and audio bytes are never sent to providers.

Text matching preserves the display strings and normalizes Unicode, accents, punctuation, and whitespace only for comparison. Live/remix/remaster/acoustic/demo/instrumental/edit/version terms are compared independently. A deterministic score uses title, artist credit, album, duration, version tokens, and exact identifiers. MusicBrainz's search score is not treated as an identity guarantee. A conflicting embedded Release MBID blocks automatic confirmation. Near-tied candidates and medium confidence are `NEEDS_REVIEW`; no candidate is `UNMATCHED`; transient processing failure is `FAILED`; queued work begins as `PENDING`; a reliable selection is `MATCHED`.

The initial matching weights and thresholds are in `MetadataMatchScorer` in `MetadataNormalizer.kt`: confidence `MATCHED` starts at 0.92 with an exact ID or very strong title/artist/version evidence; review starts at 0.62. A candidate margin below 0.06 is treated as ambiguous unless the top score is exact 1.0. These are initial configurable-in-code thresholds, not a claim of measured corpus precision.

Candidate evidence, provider, method, score, and review state persist in `metadata_match_candidates`. Owner confirmation marks the selected candidate and protects the confirmed external identifiers from future automatic reassignment.

## Normalization and field precedence

Public DTOs are provider-neutral. Local file data is retained in `tracks` and `local_metadata`; enriched fields are stored in `metadata_track_details`, `metadata_artists`, and `metadata_albums`. The current precedence is:

1. Owner-confirmed match or manual lock.
2. Valid external identifiers and a high-confidence MusicBrainz identity.
3. Local tags for file properties and values absent from catalogs.
4. MusicBrainz core release/recording/artist fields.
5. Wikidata structured artist context.
6. Enabled optional providers for supplementary descriptions, genres, or art.
7. Null/empty representation.

Updates use `coalesce`/empty-array guards so a missing provider field does not erase a valid value. Descriptions are reduced to plain text before persistence and DTO serialization.

`metadata_sources` records provenance per field: provider, external ID, source URL, fetch time, confidence, license, attribution, storage permission, and validation state. Local fields are marked as `LOCAL_TAGS`, `FFPROBE`, or `LOCAL_EMBEDDED`. `metadata_artwork` separately records image type, source, license, attribution, MIME, dimensions, cache policy, and expiry.

## Provider flow

MusicBrainz is the primary identity source. All calls use one shared process limiter at no more than one outbound request per second and a configured User-Agent. The adapter differentiates Recording MBIDs, Release Track MBIDs, Release MBIDs, and Release Group MBIDs. It parses artist credit, tracks/media, labels, genres/tags, ISRCs, composer relationships, dates, and work relationships present in responses.

Cover Art Archive first checks the exact Release MBID. If no front image exists, the Release Group MBID is a marked fallback. Back covers are retained separately. Cover Art Archive images are treated as copyrighted by their respective owners; no CC0 or local storage permission is inferred.

Wikidata lookup prefers the MusicBrainz Artist ID property P434 and only continues on a unique result. It validates human/non-human property applicability (P27 for people, P495 for non-human entities), reads P18/P136/P856/P569/P570/P571/P576/P31/P131/P276, and requests labels in configured language order (default `pt-BR`, `pt`, `en`). Wikidata structured data is CC0. A P18 filename is not itself treated as a reusable image.

Wikimedia Commons image metadata is checked before use. Only supported raster MIME types and public-domain/CC0 or non-restricted CC BY/CC BY-SA licenses are accepted for persistent local caching. CC BY and CC BY-SA files require an attribution value. Restrictions, unknown licenses, missing required credit, oversized files, invalid images, and unsupported formats are rejected. Accepted originals/thumbnails are content-addressed under `/data/metadata/artwork`, not under `/music`.

Optional TheAudioDB, Last.fm, Fanart.tv, and AcoustID adapters are separate feature flags. They remain disabled unless enabled and configured. Last.fm history/scrobbling is not implemented. AcoustID performs lookup only and requires an application key and user key in headers; it never submits fingerprints. Fingerprints are generated locally by `fpcalc` only when needed.

## Artwork resolution

For albums, an image embedded in an available local track is returned before a remote Cover Art Archive image. Exact release art is preferred to a release-group fallback. For artists, only an explicitly identified artist photo is returned; an album cover is never labeled as an artist photo. Optional providers follow Commons and require their own policy/attribution checks. A null artwork means the client should display its own neutral placeholder.

Commons images with verified reusable terms are stored by SHA-256 and shared by byte-identical content. Other provider images are not copied to disk: their internal `/api/artwork/{id}` endpoint proxies an allowlisted HTTPS host at request time with size, redirect, MIME, and image dimension validation. There is no user-controlled image URL input.

## Persistence and migrations

Migrations are additive and run under a PostgreSQL advisory lock:

- V2 adds JSONB local tags, canonical entities and relationships, sources, artwork, match candidates, durable jobs, provider response cache, and queue pause state.
- V3 adds persistent provider request/error counters, album-level artist credit, artist members, and track Work MBIDs.
- V4 adds Owner-selected artwork precedence without altering existing artwork or its license/provenance.

No migration drops or recreates existing tracks, embeddings, user data, or tables. Provider cache is PostgreSQL JSONB and negative 404 entries expire after seven days. Last.fm cache lifetime is limited by response `Cache-Control`/`Expires` headers and the configured TTL. Other provider TTLs are bounded per provider in the adapters. Cover Art Archive's documented 307 redirect to `archive.org` is followed with a bounded redirect count and an explicit HTTPS host allowlist.

## Security and privacy

- Music and metadata endpoints require the existing access-cookie session; admin routes require `OWNER`.
- Track IDs and entity UUIDs are validated. Provider URLs are constructed only from validated IDs or provider-owned response data and checked against HTTPS hostname allowlists.
- Artwork redirects are revalidated at every hop. Byte size, MIME, decoded dimensions, and pixel count are bounded.
- FFprobe/fpcalc are invoked as argument arrays using stored, server-resolved media paths; no shell interpolation or user path parameter is used.
- Description HTML is removed before storage and before responses.
- API keys are not included in metric errors or logs. AcoustID keys use headers. Last.fm/TheAudioDB/Fanart APIs that require query-string credentials use private cache keys and are not logged by application code.
- Metadata providers receive only music identifiers, textual music metadata needed for lookup, and (if explicitly enabled) a fingerprint and duration. They receive no user identity, history, favorites, playlist, path, or audio file.

## Licenses and attribution

LatentJam code retains its repository copyright and Apache-2.0 notices. MusicBrainz core data is CC0, while supplementary data can be CC BY-NC-SA 3.0. Wikidata structured data is CC0. Cover Art Archive images remain copyrighted by their respective owners. Wikimedia Commons files require per-file license and attribution checks. Optional provider rules are summarized in [`METADATA_PROVIDERS.md`](METADATA_PROVIDERS.md); a provider being technically supported does not authorize every returned image or field for redistribution.
