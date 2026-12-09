/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.TrackRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.encodeToString
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal data class MetadataJob(val id: UUID, val trackId: String, val jobType: String, val attempts: Int)
internal data class ProviderMetrics(
    val requests: Long,
    val rateLimits: Long,
    val successAt: String?,
    val errorAt: String?,
    val error: String?,
)

internal class MetadataRepository(
    private val dataSource: DataSource,
    private val catalog: CatalogRepository,
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    fun recordProviderRequest(provider: String) = dataSource.connection.use { connection ->
        connection.prepareStatement("""INSERT INTO metadata_provider_metrics(provider,request_count) VALUES (?,1)
            ON CONFLICT(provider) DO UPDATE SET request_count=metadata_provider_metrics.request_count+1,updated_at=now()""").use {
            it.setString(1, provider); it.executeUpdate()
        }
    }

    fun recordProviderSuccess(provider: String) = dataSource.connection.use { connection ->
        connection.prepareStatement("""INSERT INTO metadata_provider_metrics(provider,last_success_at,last_error) VALUES (?,now(),NULL)
            ON CONFLICT(provider) DO UPDATE SET last_success_at=now(),last_error=NULL,updated_at=now()""").use {
            it.setString(1, provider); it.executeUpdate()
        }
    }

    fun recordProviderRateLimit(provider: String, retryAfterSeconds: Long) = dataSource.connection.use { connection ->
        val error = "HTTP 429; Retry-After=${retryAfterSeconds.coerceIn(1, 3600)}s"
        connection.prepareStatement("""INSERT INTO metadata_provider_metrics(provider,rate_limit_count,last_error_at,last_error) VALUES (?,1,now(),?)
            ON CONFLICT(provider) DO UPDATE SET rate_limit_count=metadata_provider_metrics.rate_limit_count+1,last_error_at=now(),last_error=EXCLUDED.last_error,updated_at=now()""").use {
            it.setString(1, provider); it.setString(2, error); it.executeUpdate()
        }
    }

    fun recordProviderFailure(provider: String, message: String) = dataSource.connection.use { connection ->
        connection.prepareStatement("""INSERT INTO metadata_provider_metrics(provider,last_error_at,last_error) VALUES (?,now(),?)
            ON CONFLICT(provider) DO UPDATE SET last_error_at=now(),last_error=EXCLUDED.last_error,updated_at=now()""").use {
            it.setString(1, provider); it.setString(2, message.take(240)); it.executeUpdate()
        }
    }

    fun providerMetrics(provider: String): ProviderMetrics = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT request_count,rate_limit_count,last_success_at,last_error_at,last_error FROM metadata_provider_metrics WHERE provider=?").use {
            it.setString(1, provider)
            it.executeQuery().use { rows ->
                if (!rows.next()) ProviderMetrics(0, 0, null, null, null) else ProviderMetrics(
                    rows.getLong(1), rows.getLong(2), rows.getTimestamp(3)?.toInstant()?.toString(),
                    rows.getTimestamp(4)?.toInstant()?.toString(), rows.getString(5),
                )
            }
        }
    }

    fun syncLocalCatalog(tracks: List<TrackRecord>) {
        if (tracks.isEmpty()) return
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val artists = mutableMapOf<String, UUID>()
                val albums = mutableMapOf<String, UUID>()
                tracks.forEachIndexed { index, track ->
                    val artistName = MetadataNormalizer.display(track.albumArtist ?: track.artist)
                    val artistKey = artistName?.let { "artist:${MetadataNormalizer.key(it)}" }
                    val artistId = if (artistName != null && artistKey != null) {
                        artists.getOrPut(artistKey) { upsertLocalArtist(connection, artistKey, artistName) }
                    } else null
                    val albumName = MetadataNormalizer.display(track.album)
                    val albumKey = MetadataNormalizer.localAlbumKey(track)
                    val albumId = if (albumName != null && albumKey != null) {
                        albums.getOrPut(albumKey) { upsertLocalAlbum(connection, albumKey, albumName, artistId) }
                    } else null
                    upsertTrackDetails(connection, track, artistId, albumId)
                    upsertTrackCredit(connection, track.id, track.artist, "ARTIST", artists)
                    upsertTrackCredit(connection, track.id, track.albumArtist, "ALBUM_ARTIST", artists)
                    localSource(connection, "TRACK", track.id, "title", track.title)
                    localSource(connection, "TRACK", track.id, "artist", track.artist)
                    localSource(connection, "TRACK", track.id, "album", track.album)
                    if (track.localMetadata.genres.isNotEmpty() || track.genre != null) localSource(connection, "TRACK", track.id, "genres", "LOCAL_TAGS")
                    if (track.localMetadata.composer.isNotEmpty()) localSource(connection, "TRACK", track.id, "composers", "LOCAL_TAGS")
                    if (track.localMetadata.recordingMbid != null) localSource(connection, "TRACK", track.id, "recordingId", "LOCAL_TAGS")
                    if (track.localMetadata.releaseTrackMbid != null) localSource(connection, "TRACK", track.id, "releaseTrackId", "LOCAL_TAGS")
                    if (track.localMetadata.releaseMbid != null) localSource(connection, "TRACK", track.id, "releaseId", "LOCAL_TAGS")
                    if (track.localMetadata.isrcs.isNotEmpty()) localSource(connection, "TRACK", track.id, "isrcs", "LOCAL_TAGS")
                    localSource(connection, "TRACK", track.id, "technical", "FFPROBE")
                    if (track.coverAvailable) localSource(connection, "TRACK", track.id, "artwork", "LOCAL_EMBEDDED")
                    if (artistId != null) localSource(connection, "ARTIST", artistId.toString(), "name", "LOCAL_TAGS")
                    if (albumId != null) {
                        localSource(connection, "ALBUM", albumId.toString(), "title", "LOCAL_TAGS")
                        if (track.coverAvailable) localSource(connection, "ALBUM", albumId.toString(), "artwork", "LOCAL_EMBEDDED")
                        val position = ((track.discNumber ?: 0).coerceAtMost(99) * 100_000) +
                            (track.trackNumber?.coerceAtMost(99_999) ?: index + 1)
                        connection.prepareStatement(
                            """INSERT INTO metadata_album_tracks(album_id, track_id, medium_number, track_number, position, official_track)
                               VALUES (?, ?, ?, ?, ?, FALSE) ON CONFLICT(album_id, track_id) DO UPDATE SET
                               medium_number = EXCLUDED.medium_number, track_number = EXCLUDED.track_number, position = EXCLUDED.position""",
                        ).use {
                            it.setObject(1, albumId); it.setString(2, track.id); it.setObject(3, track.discNumber)
                            it.setObject(4, track.trackNumber); it.setInt(5, position); it.executeUpdate()
                        }
                    }
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    private fun localSource(connection: Connection, type: String, id: String, field: String, source: String?) {
        if (source == null) return
        insertSource(connection, type, id, field, source, "local", null, 1.0, null, null, true, false)
    }

    private fun upsertLocalArtist(connection: Connection, key: String, name: String): UUID {
        val id = stableId(key)
        connection.prepareStatement(
            """INSERT INTO metadata_artists(id, identity_key, name) VALUES (?, ?, ?)
               ON CONFLICT(identity_key) DO UPDATE SET name = CASE WHEN metadata_artists.manual_lock THEN metadata_artists.name ELSE EXCLUDED.name END,
               updated_at = now()""",
        ).use { it.setObject(1, id); it.setString(2, key); it.setString(3, name); it.executeUpdate() }
        return idByKey(connection, "metadata_artists", key)
    }

    private fun upsertLocalAlbum(connection: Connection, key: String, title: String, artistId: UUID?): UUID {
        val id = stableId(key)
        connection.prepareStatement(
            """INSERT INTO metadata_albums(id, identity_key, title, primary_artist_id) VALUES (?, ?, ?, ?)
               ON CONFLICT(identity_key) DO UPDATE SET title = CASE WHEN metadata_albums.manual_lock THEN metadata_albums.title ELSE EXCLUDED.title END,
               primary_artist_id = coalesce(metadata_albums.primary_artist_id, EXCLUDED.primary_artist_id), updated_at = now()""",
        ).use { it.setObject(1, id); it.setString(2, key); it.setString(3, title); it.setObject(4, artistId); it.executeUpdate() }
        return idByKey(connection, "metadata_albums", key)
    }

    private fun idByKey(connection: Connection, table: String, key: String): UUID = connection.prepareStatement("SELECT id FROM $table WHERE identity_key = ?").use {
        it.setString(1, key)
        it.executeQuery().use { rows -> check(rows.next()); rows.getObject(1, UUID::class.java) }
    }

    private fun upsertTrackCredit(
        connection: Connection,
        trackId: String,
        credit: String?,
        role: String,
        artists: MutableMap<String, UUID>,
    ) {
        val name = MetadataNormalizer.display(credit) ?: return
        val key = "artist:${MetadataNormalizer.key(name)}"
        val artistId = artists.getOrPut(key) { upsertLocalArtist(connection, key, name) }
        connection.prepareStatement(
            "INSERT INTO metadata_track_artists(track_id, artist_id, credit, role, position) VALUES (?, ?, ?, ?, 0) ON CONFLICT DO NOTHING",
        ).use { it.setString(1, trackId); it.setObject(2, artistId); it.setString(3, name); it.setString(4, role); it.executeUpdate() }
    }

    private fun upsertTrackDetails(connection: Connection, track: TrackRecord, artistId: UUID?, albumId: UUID?) {
        val local = track.localMetadata
        val genres = (local.genres + listOfNotNull(track.genre)).distinctBy(MetadataNormalizer::key).toTypedArray()
        connection.prepareStatement(
            """INSERT INTO metadata_track_details(track_id, release_track_mbid, recording_mbid, release_mbid,
               release_group_mbid, isrcs, acoustid_id, acoustid_fingerprint, composers, genres, work_mbids, release_date,
               original_release_date, total_tracks, total_discs, replaygain_track_gain, replaygain_track_peak, codec,
               bitrate, sample_rate, bit_depth, channels, artist_id, album_id)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(track_id) DO UPDATE SET
               release_track_mbid = CASE WHEN metadata_track_details.manual_lock THEN metadata_track_details.release_track_mbid ELSE coalesce(EXCLUDED.release_track_mbid, metadata_track_details.release_track_mbid) END,
               recording_mbid = CASE WHEN metadata_track_details.manual_lock THEN metadata_track_details.recording_mbid ELSE coalesce(EXCLUDED.recording_mbid, metadata_track_details.recording_mbid) END,
               release_mbid = CASE WHEN metadata_track_details.manual_lock THEN metadata_track_details.release_mbid ELSE coalesce(EXCLUDED.release_mbid, metadata_track_details.release_mbid) END,
               release_group_mbid = CASE WHEN metadata_track_details.manual_lock THEN metadata_track_details.release_group_mbid ELSE coalesce(EXCLUDED.release_group_mbid, metadata_track_details.release_group_mbid) END,
               isrcs = CASE WHEN cardinality(EXCLUDED.isrcs) = 0 THEN metadata_track_details.isrcs ELSE EXCLUDED.isrcs END,
               acoustid_id = coalesce(EXCLUDED.acoustid_id, metadata_track_details.acoustid_id),
               acoustid_fingerprint = coalesce(EXCLUDED.acoustid_fingerprint, metadata_track_details.acoustid_fingerprint),
               composers = CASE WHEN cardinality(EXCLUDED.composers) = 0 THEN metadata_track_details.composers ELSE EXCLUDED.composers END,
               genres = CASE WHEN cardinality(EXCLUDED.genres) = 0 THEN metadata_track_details.genres ELSE EXCLUDED.genres END,
               work_mbids = CASE WHEN cardinality(EXCLUDED.work_mbids) = 0 THEN metadata_track_details.work_mbids ELSE EXCLUDED.work_mbids END,
               release_date = coalesce(EXCLUDED.release_date, metadata_track_details.release_date),
               original_release_date = coalesce(EXCLUDED.original_release_date, metadata_track_details.original_release_date),
               total_tracks = coalesce(EXCLUDED.total_tracks, metadata_track_details.total_tracks),
               total_discs = coalesce(EXCLUDED.total_discs, metadata_track_details.total_discs),
               replaygain_track_gain = coalesce(EXCLUDED.replaygain_track_gain, metadata_track_details.replaygain_track_gain),
               replaygain_track_peak = coalesce(EXCLUDED.replaygain_track_peak, metadata_track_details.replaygain_track_peak),
               codec = coalesce(EXCLUDED.codec, metadata_track_details.codec), bitrate = coalesce(EXCLUDED.bitrate, metadata_track_details.bitrate),
               sample_rate = coalesce(EXCLUDED.sample_rate, metadata_track_details.sample_rate), bit_depth = coalesce(EXCLUDED.bit_depth, metadata_track_details.bit_depth),
               channels = coalesce(EXCLUDED.channels, metadata_track_details.channels), artist_id = coalesce(EXCLUDED.artist_id, metadata_track_details.artist_id),
               album_id = coalesce(EXCLUDED.album_id, metadata_track_details.album_id), updated_at = now()""",
        ).use { statement ->
            statement.setString(1, track.id)
            statement.setString(2, local.releaseTrackMbid); statement.setString(3, local.recordingMbid)
            statement.setString(4, local.releaseMbid); statement.setString(5, local.releaseGroupMbid)
            statement.setArray(6, connection.createArrayOf("text", local.isrcs.toTypedArray()))
            statement.setString(7, local.acoustidId); statement.setString(8, local.acoustidFingerprint)
            statement.setArray(9, connection.createArrayOf("text", local.composer.toTypedArray()))
            statement.setArray(10, connection.createArrayOf("text", genres))
            statement.setArray(11, connection.createArrayOf("text", local.workMbids.mapNotNull(MetadataNormalizer::validMbid).toTypedArray()))
            statement.setString(12, local.releaseDate); statement.setString(13, local.originalReleaseDate)
            statement.setObject(14, local.totalTracks); statement.setObject(15, local.totalDiscs)
            statement.setString(16, local.replaygainTrackGain); statement.setString(17, local.replaygainTrackPeak)
            statement.setString(18, local.codec); statement.setObject(19, local.bitrate); statement.setObject(20, local.sampleRate)
            statement.setObject(21, local.bitDepth); statement.setObject(22, local.channels); statement.setObject(23, artistId)
            statement.setObject(24, albumId); statement.executeUpdate()
        }
    }

    private fun stableId(key: String): UUID = UUID.nameUUIDFromBytes(key.toByteArray(StandardCharsets.UTF_8))

    fun artists(query: String?, limit: Int, offset: Int): List<ArtistSummaryDto> = dataSource.connection.use { connection ->
        val args = mutableListOf<Any>()
        val search = query?.trim()?.take(200)?.takeIf(String::isNotEmpty)
        val where = if (search != null) { args += "%${escapeLike(MetadataNormalizer.key(search))}%"; "WHERE lower(translate(a.name, 'áàãâäéèêëíìîïóòõôöúùûüçñ', 'aaaaaeeeeiiiiooooouuuucn')) LIKE ? ESCAPE '\\'" } else ""
        val sql = """SELECT a.id, a.name, a.sort_name, a.artist_type, a.musicbrainz_id, a.wikidata_id,
            count(DISTINCT al.id)::int AS albums, count(DISTINCT ta.track_id)::int AS tracks, a.match_status
            FROM metadata_artists a
            LEFT JOIN metadata_track_artists ta ON ta.artist_id=a.id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
            LEFT JOIN tracks t ON t.id=ta.track_id AND t.available
            LEFT JOIN metadata_albums al ON al.primary_artist_id=a.id AND EXISTS (
                SELECT 1 FROM metadata_album_tracks ax JOIN tracks at ON at.id=ax.track_id AND at.available WHERE ax.album_id=al.id
            )
            ${if (where.isEmpty()) "WHERE t.id IS NOT NULL" else "$where AND t.id IS NOT NULL"}
            GROUP BY a.id
            ORDER BY lower(a.name), a.id LIMIT ? OFFSET ?"""
        val base = connection.prepareStatement(sql).use { statement ->
            var i = 1
            args.forEach { statement.setObject(i++, it) }
            statement.setInt(i++, limit.coerceIn(1, 100)); statement.setInt(i, offset.coerceAtLeast(0))
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.artistSummary()) } }
        }
        val artworks = artistArtworkDescriptors(connection, base.map { UUID.fromString(it.id) })
        ensureArtworkPalettes(connection, base.map { "ARTIST" to it.id })
        base.map { it.copy(artwork = artworks[it.id]) }
    }

    fun artist(id: UUID): ArtistDetailsDto? = dataSource.connection.use { connection ->
        val dto = connection.prepareStatement(
            """SELECT a.*, (SELECT count(DISTINCT ta.track_id)::int FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id WHERE ta.artist_id=a.id AND t.available) AS local_track_count
               FROM metadata_artists a WHERE a.id = ? AND EXISTS (
                   SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available WHERE ta.artist_id=a.id
               )""",
        ).use { it.setObject(1, id); it.executeQuery().use { rows -> if (rows.next()) rows.artistDetailsBase() else null } } ?: return null
        val sourceRows = sources(connection, "ARTIST", id.toString())
        val wikipediaLinks = sourceRows.filter { it.provider == "WIKIPEDIA" && it.field == "article" }
            .mapNotNull { source -> source.sourceUrl?.let { ExternalLinkDto("WIKIPEDIA", it, source.externalId) } }
        ensureArtworkPalette(connection, "ARTIST", id.toString())
        dto.copy(albums = artistAlbums(id, 200, 0), artwork = artistArtworkDescriptors(connection, listOf(id))[id.toString()],
            externalLinks = (dto.externalLinks + wikipediaLinks).distinctBy { it.provider to it.url }, sources = sourceRows)
    }

    fun albums(query: String?, artistId: UUID?, limit: Int, offset: Int): List<AlbumSummaryDto> = dataSource.connection.use { connection ->
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        query?.trim()?.take(200)?.takeIf(String::isNotEmpty)?.let { where += "lower(translate(a.title, 'áàãâäéèêëíìîïóòõôöúùûüçñ', 'aaaaaeeeeiiiiooooouuuucn')) LIKE ? ESCAPE '\\'"; args += "%${escapeLike(MetadataNormalizer.key(it))}%" }
        artistId?.let {
            where += "(a.primary_artist_id = ? OR EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks at ON at.id=ax.track_id AND at.available JOIN metadata_track_artists tx ON tx.track_id=at.id WHERE ax.album_id=a.id AND tx.artist_id=?))"
            args += it; args += it
        }
        where += "EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks at ON at.id=ax.track_id AND at.available WHERE ax.album_id=a.id)"
        val sql = """SELECT a.id FROM metadata_albums a ${if (where.isEmpty()) "" else "WHERE ${where.joinToString(" AND ")}"}
            ORDER BY coalesce(a.release_date, '' ) DESC, lower(a.title), a.id LIMIT ? OFFSET ?"""
        val albumIds = connection.prepareStatement(sql).use { statement ->
            var i = 1; args.forEach { statement.setObject(i++, it) }
            statement.setInt(i++, limit.coerceIn(1, 100)); statement.setInt(i, offset.coerceAtLeast(0))
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }
        albumSummaries(connection, albumIds)
    }

    fun album(id: UUID): AlbumDetailsDto? = dataSource.connection.use { connection ->
        val base = connection.prepareStatement("""SELECT a.*, ar.name AS artist_name,
            count(DISTINCT t.id)::int AS local_track_count, coalesce(sum(t.duration_ms), 0)::bigint AS local_duration_ms,
            (SELECT t2.id FROM metadata_album_tracks ax JOIN tracks t2 ON t2.id=ax.track_id WHERE ax.album_id=a.id AND t2.available AND t2.cover_available ORDER BY ax.position, t2.id LIMIT 1) AS cover_track_id
            FROM metadata_albums a LEFT JOIN metadata_artists ar ON ar.id = a.primary_artist_id
            LEFT JOIN metadata_album_tracks at ON at.album_id = a.id LEFT JOIN tracks t ON t.id = at.track_id AND t.available
            WHERE a.id = ? AND EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks tx ON tx.id=ax.track_id AND tx.available WHERE ax.album_id=a.id)
            GROUP BY a.id, ar.name""").use { it.setObject(1, id); it.executeQuery().use { rows -> if (rows.next()) rows.albumDetailsBase() else null } } ?: return null
        val localTrackIds = connection.prepareStatement("""SELECT t.id FROM metadata_album_tracks at JOIN tracks t ON t.id = at.track_id
            WHERE at.album_id = ? AND t.available ORDER BY at.medium_number NULLS FIRST, at.track_number NULLS LAST, at.position, lower(t.title), t.id""").use {
            it.setObject(1, id); it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        val localTracks = trackDetailsBatch(connection, localTrackIds)
        val selectedArtwork = resolvedAlbumArtwork(connection, id)
        ensureArtworkPalette(connection, "ALBUM", id.toString())
        base.copy(localTracks = localTracks, officialTracks = officialTracks(connection, id), credits = albumCredits(connection, id),
            artwork = selectedArtwork,
            backCover = artwork(connection, "ALBUM", id.toString(), "BACK_COVER"), sources = sources(connection, "ALBUM", id.toString()))
    }

    fun albumHasLocalCover(albumId: UUID): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("""SELECT EXISTS(SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id
            WHERE at.album_id=? AND t.available AND t.cover_available)""").use {
            it.setObject(1, albumId)
            it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    fun track(id: String): TrackDetailsDto? = dataSource.connection.use { connection ->
        val result = trackDetails(connection, id, includeArtwork = false) ?: return@use null
        result.copy(artwork = trackArtworkDescriptors(connection, listOf(id))[id])
    }

    /** Resolve artwork for a page of tracks in batches; candidates are ordered before they reach the UI. */
    fun trackArtworkDescriptors(trackIds: Collection<String>): Map<String, ArtworkDto> {
        val ids = trackIds.asSequence().filter { it.matches(Regex("[a-fA-F0-9]{64}")) }.distinct().toList()
        if (ids.isEmpty()) return emptyMap()
        return dataSource.connection.use { connection -> trackArtworkDescriptors(connection, ids) }
    }

    private fun trackArtworkDescriptors(connection: Connection, ids: List<String>): Map<String, ArtworkDto> {
            if (ids.isEmpty()) return emptyMap()
            ensureArtworkPalettes(connection, ids.map { "TRACK" to it })
            val resolved = buildMap {
                ids.chunked(1000).forEach { batch ->
                    val values = connection.createArrayOf("text", batch.toTypedArray())
                    val refs = linkedMapOf<String, MutableList<ArtworkCandidateRef>>()
                    try {
                        connection.prepareStatement(
                    """WITH wanted AS (SELECT unnest(?::text[]) AS track_id), album_links AS (
                        SELECT d.track_id, d.album_id, 0 AS link_priority FROM metadata_track_details d WHERE d.album_id IS NOT NULL
                        UNION ALL
                        SELECT at.track_id, at.album_id, 1 AS link_priority FROM metadata_album_tracks at
                    ), candidates AS (
                        SELECT t.id AS track_id, w.id AS artwork_id, NULL::text AS local_track_id, 0 AS priority,
                               w.manual_lock, w.is_primary, w.fetched_at, coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint AS pixel_area,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END AS shape_delta
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type IN ('PHOTO','COVER')
                            AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                        UNION ALL
                        SELECT t.id, NULL::uuid, t.id, 1, FALSE, TRUE, t.updated_at, 0::bigint, 2147483647
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available AND t.cover_available
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 2, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN album_links l ON l.track_id=t.id
                        JOIN metadata_artwork w ON w.entity_type='ALBUM' AND w.entity_id=l.album_id::text AND w.artwork_type='COVER'
                            AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                        UNION ALL
                        SELECT t.id, NULL::uuid, cover.id, 2, FALSE, TRUE, cover.updated_at, 0::bigint, 2147483647
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN album_links l ON l.track_id=t.id
                        JOIN metadata_album_tracks at ON at.album_id=l.album_id
                        JOIN tracks cover ON cover.id=at.track_id AND cover.available AND cover.cover_available
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 2, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN album_links l ON l.track_id=t.id
                        JOIN metadata_album_tracks at ON at.album_id=l.album_id
                        JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=at.track_id AND w.artwork_type IN ('PHOTO','COVER')
                            AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 3, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN album_links l ON l.track_id=t.id
                        JOIN metadata_albums al ON al.id=l.album_id
                        JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.artwork_type='PHOTO'
                            AND (w.entity_id=al.primary_artist_id::text OR EXISTS (
                                SELECT 1 FROM metadata_album_tracks ax JOIN metadata_track_artists ta ON ta.track_id=ax.track_id
                                JOIN tracks related ON related.id=ax.track_id AND related.available
                                WHERE ax.album_id=al.id AND ta.artist_id::text=w.entity_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                            ))
                            AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 3, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        LEFT JOIN metadata_track_details d ON d.track_id=t.id
                        JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.artwork_type='PHOTO'
                            AND (w.entity_id=d.artist_id::text OR EXISTS (
                                SELECT 1 FROM metadata_track_artists ta WHERE ta.track_id=t.id AND ta.artist_id::text=w.entity_id
                                    AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                            ))
                            AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                        WHERE NOT EXISTS (SELECT 1 FROM album_links l WHERE l.track_id=t.id)
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 4, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN album_links l ON l.track_id=t.id
                        JOIN metadata_artwork w ON w.entity_type='ALBUM' AND w.entity_id=l.album_id::text AND w.artwork_type='COVER'
                            AND w.provider='LATENTJAM_FALLBACK'
                        UNION ALL
                        SELECT t.id, w.id, NULL::text, 5, w.manual_lock, w.is_primary, w.fetched_at,
                               coalesce(w.width,0)::bigint * coalesce(w.height,0)::bigint,
                               CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                        FROM wanted x JOIN tracks t ON t.id=x.track_id AND t.available
                        JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type='COVER'
                            AND w.provider='LATENTJAM_FALLBACK'
                        WHERE NOT EXISTS (SELECT 1 FROM album_links l WHERE l.track_id=t.id)
                    ), distinct_candidates AS (
                        SELECT DISTINCT ON (track_id, coalesce(artwork_id::text, 'local:' || local_track_id)) * FROM candidates
                        ORDER BY track_id, coalesce(artwork_id::text, 'local:' || local_track_id), priority, manual_lock DESC, is_primary DESC, pixel_area DESC, shape_delta
                    ), ranked AS (
                        SELECT *, row_number() OVER (PARTITION BY track_id ORDER BY priority, manual_lock DESC, is_primary DESC,
                            pixel_area DESC, shape_delta, fetched_at DESC, artwork_id NULLS LAST, local_track_id) AS candidate_number
                        FROM distinct_candidates
                    )
                    SELECT track_id, artwork_id, local_track_id FROM ranked WHERE candidate_number <= 12
                    ORDER BY track_id, candidate_number""",
                        ).use { statement ->
                            statement.setArray(1, values)
                            statement.executeQuery().use { rows ->
                                while (rows.next()) refs.getOrPut(rows.getString("track_id"), ::mutableListOf) += ArtworkCandidateRef(
                                    rows.getObject("artwork_id", UUID::class.java), rows.getString("local_track_id"),
                                )
                            }
                        }
                    } finally { values.free() }
                    val resolved = loadArtworkCandidates(connection, refs, "TRACK")
                    putAll(resolved)
                }
            }
            return completeTrackArtworkDescriptors(connection, ids, resolved)
    }

    fun coverArtworkUrls(trackIds: Collection<String>): Map<String, String> =
        trackArtworkDescriptors(trackIds).mapNotNull { (id, artwork) -> artwork.url.takeIf(String::isNotBlank)?.let { id to it } }.toMap()

    private fun completeTrackArtworkDescriptors(
        connection: Connection,
        trackIds: List<String>,
        resolved: Map<String, ArtworkDto>,
    ): Map<String, ArtworkDto> {
        if (trackIds.isEmpty()) return resolved
        val values = connection.createArrayOf("text", trackIds.toTypedArray())
        data class TrackArtworkContext(val id: String, val title: String, val artist: String?, val albumId: UUID?, val albumTitle: String?, val albumArtist: String?)
        val contexts = try {
            connection.prepareStatement("""SELECT t.id,t.title,coalesce(nullif(t.artist,''),ar.name,nullif(t.album_artist,'')) AS artist_name,
                coalesce(d.album_id,at.album_id) AS artwork_album_id,al.title AS artwork_album_title,
                coalesce(nullif(al.artist_credit,''),album_artist.name,nullif(t.album_artist,'')) AS artwork_album_artist
                FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id=t.id
                LEFT JOIN metadata_artists ar ON ar.id=d.artist_id
                LEFT JOIN LATERAL (SELECT x.album_id FROM metadata_album_tracks x WHERE x.track_id=t.id ORDER BY x.position LIMIT 1) at ON TRUE
                LEFT JOIN metadata_albums al ON al.id=coalesce(d.album_id,at.album_id)
                LEFT JOIN metadata_artists album_artist ON album_artist.id=al.primary_artist_id
                WHERE t.id=ANY(?::text[]) AND t.available""").use { statement ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(TrackArtworkContext(rows.getString("id"),rows.getString("title"),rows.getString("artist_name"),
                        rows.getObject("artwork_album_id", UUID::class.java),rows.getString("artwork_album_title"),rows.getString("artwork_album_artist")))
                } }
            }
        } finally { values.free() }
        val albumArtwork = albumArtworkDescriptors(connection, contexts.mapNotNull(TrackArtworkContext::albumId).distinct())
        val palettes = artworkPalettes(connection,"TRACK",contexts.map(TrackArtworkContext::id))
        val completed = resolved.toMutableMap()
        contexts.forEach { context ->
            val palette = palettes[context.id] ?: ensureArtworkPalette(connection,"TRACK",context.id)
            val fromAlbum = context.albumId?.let { albumArtwork[it.toString()] }
            val fallback = if (context.albumId != null && !context.albumTitle.isNullOrBlank()) fromAlbum?.fallback
                else generatedFallback("TRACK",context.id,context.title,context.artist,palette)?.fallback
            val current = completed[context.id]
            val resolvedArtwork = if (current != null) {
                current.copy(fallback=fallback ?: current.fallback)
            } else if (fromAlbum != null) {
                resolvedForTarget(fromAlbum,"TRACK",context.id,palette)
            } else {
                generatedFallback("TRACK",context.id,context.title,context.artist,palette)
            }
            if (resolvedArtwork != null) completed[context.id] = resolvedArtwork
        }
        return completed
    }

    private data class ArtworkCandidateRef(val artworkId: UUID?, val localTrackId: String?)

    private fun loadArtworkCandidates(
        connection: Connection,
        refs: Map<String, List<ArtworkCandidateRef>>,
        targetType: String,
    ): Map<String, ArtworkDto> {
        ensureArtworkPalettes(connection, refs.keys.map { targetType to it })
        val palettes = artworkPalettes(connection, targetType, refs.keys)
        val stored = storedArtworkRows(connection, refs.values.flatten())
        return buildMap {
            refs.forEach { (targetId, orderedRefs) ->
                val palette = palettes[targetId] ?: ArtworkPalettes.forEntity(targetType, targetId)
                val candidates = resolveCandidateList(orderedRefs, stored, targetType, targetId, palette)
                val primary = candidates.firstOrNull() ?: return@forEach
                put(targetId, primary.copy(alternatives = candidates.drop(1).map { it.asCandidate() }))
            }
        }
    }

    private fun artworkPalettes(connection: Connection, entityType: String, entityIds: Collection<String>): Map<String, ArtworkPaletteDto> {
        if (entityIds.isEmpty()) return emptyMap()
        val values = connection.createArrayOf("text", entityIds.distinct().toTypedArray())
        return try {
            connection.prepareStatement("SELECT entity_id,palette_id FROM metadata_artwork_identity WHERE entity_type=? AND entity_id=ANY(?::text[])").use { statement ->
                statement.setString(1, entityType.uppercase()); statement.setArray(2, values)
                statement.executeQuery().use { rows -> buildMap {
                    while (rows.next()) ArtworkPalettes.get(rows.getString("palette_id"))?.let { put(rows.getString("entity_id"), it) }
                } }
            }
        } finally { values.free() }
    }

    private fun storedArtworkRows(connection: Connection, refs: Collection<ArtworkCandidateRef>): Map<UUID, ArtworkDto> {
        val artworkIds = refs.mapNotNull(ArtworkCandidateRef::artworkId).distinct()
        return if (artworkIds.isEmpty()) emptyMap() else {
            val values = connection.createArrayOf("uuid", artworkIds.toTypedArray())
            try {
                connection.prepareStatement("SELECT * FROM metadata_artwork WHERE id=ANY(?::uuid[])").use { statement ->
                    statement.setArray(1, values)
                    statement.executeQuery().use { rows -> buildMap {
                        while (rows.next()) put(rows.getObject("id", UUID::class.java), rows.artwork())
                    } }
                }
            } finally { values.free() }
        }
    }

    private fun resolveCandidateList(
        refs: List<ArtworkCandidateRef>,
        stored: Map<UUID, ArtworkDto>,
        targetType: String,
        targetId: String,
        targetPalette: ArtworkPaletteDto,
    ): List<ArtworkDto> = refs.mapNotNull { ref ->
        (ref.artworkId?.let(stored::get) ?: ref.localTrackId?.let(::localArtwork))
            ?.let { resolvedForTarget(it, targetType, targetId, targetPalette) }
    }.distinctBy(ArtworkDto::id)

    private fun resolvedForTarget(source: ArtworkDto, targetType: String, targetId: String, targetPalette: ArtworkPaletteDto): ArtworkDto {
        val sourceType = source.sourceEntityType ?: source.entityType ?: targetType
        val sourceId = source.sourceEntityId ?: source.entityId ?: targetId
        val inherited = sourceType != targetType || sourceId != targetId
        val generated = source.generated || source.provider.equals("LATENTJAM_FALLBACK", ignoreCase = true)
        val palette = if (generated) source.palette ?: targetPalette else targetPalette
        return source.copy(
            entityType = targetType,
            entityId = targetId,
            representationType = artworkRepresentation(targetType, source.type, generated, inherited),
            state = if (generated) "GENERATED" else if (inherited) "INHERITED" else "REAL",
            inherited = inherited,
            generated = generated,
            sourceEntityType = sourceType,
            sourceEntityId = sourceId,
            paletteId = palette.id,
            palette = palette,
            fallback = if (generated) source.fallback?.copy(paletteId = palette.id, palette = palette) else null,
            alternatives = source.alternatives.map { candidate ->
                val candidateGenerated = candidate.generated || candidate.state == "GENERATED" || candidate.provider == "LATENTJAM_FALLBACK"
                if (!inherited || candidateGenerated) candidate else candidate.copy(
                    state = "INHERITED", inherited = true, representationType = "INHERITED_ARTWORK",
                )
            },
        )
    }

    private fun ArtworkDto.asCandidate(): ArtworkCandidateDto = ArtworkCandidateDto(
        id = id, url = url, type = type, provider = provider, state = state,
        representationType = representationType ?: "INHERITED_ARTWORK",
        sourceEntityType = sourceEntityType ?: entityType ?: "TRACK",
        sourceEntityId = sourceEntityId ?: entityId.orEmpty(), inherited = inherited, generated = generated,
        attribution = attribution, license = license, licenseUrl = licenseUrl,
        paletteId = paletteId, palette = palette, artworkRevision = artworkRevision, fallback = fallback,
    )

    private fun ensureArtworkPalette(connection: Connection, entityType: String, entityId: String): ArtworkPaletteDto {
        val type = entityType.uppercase()
        require(type in setOf("ARTIST", "ALBUM", "TRACK"))
        val computed = ArtworkPalettes.forEntity(type, entityId)
        connection.prepareStatement("INSERT INTO metadata_artwork_identity(entity_type,entity_id,palette_id) VALUES (?,?,?) ON CONFLICT(entity_type,entity_id) DO NOTHING").use {
            it.setString(1, type); it.setString(2, entityId); it.setString(3, computed.id); it.executeUpdate()
        }
        return connection.prepareStatement("SELECT palette_id FROM metadata_artwork_identity WHERE entity_type=? AND entity_id=?").use {
            it.setString(1, type); it.setString(2, entityId)
            it.executeQuery().use { rows -> check(rows.next()); requireNotNull(ArtworkPalettes.get(rows.getString(1))) }
        }
    }

    private fun resolvedAlbumArtwork(connection: Connection, albumId: UUID): ArtworkDto? =
        albumArtworkDescriptors(connection, listOf(albumId))[albumId.toString()]

    /** Resolve all albums for a page in bounded SQL batches, without per-card artwork queries. */
    private fun albumArtworkDescriptors(connection: Connection, albumIds: Collection<UUID>): Map<String, ArtworkDto> {
        val ids = albumIds.distinct()
        if (ids.isEmpty()) return emptyMap()
        ensureArtworkPalettes(connection, ids.map { "ALBUM" to it.toString() })
        val values = connection.createArrayOf("uuid", ids.toTypedArray())
        val refs = linkedMapOf<String, MutableList<ArtworkCandidateRef>>()
        try {
            connection.prepareStatement(
                """WITH wanted AS (SELECT unnest(?::uuid[]) AS album_id), candidates AS (
                    SELECT x.album_id::text AS target_id,w.id AS artwork_id,NULL::text AS local_track_id,0 AS priority,
                           w.manual_lock,w.is_primary,w.fetched_at,coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint AS pixel_area,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END AS shape_delta
                    FROM wanted x JOIN metadata_artwork w ON w.entity_type='ALBUM' AND w.entity_id=x.album_id::text
                        AND w.artwork_type='COVER' AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    UNION ALL
                    SELECT x.album_id::text,NULL::uuid,t.id,1,FALSE,TRUE,t.updated_at,0::bigint,2147483647
                    FROM wanted x JOIN metadata_album_tracks at ON at.album_id=x.album_id
                    JOIN tracks t ON t.id=at.track_id AND t.available AND t.cover_available
                    UNION ALL
                    SELECT x.album_id::text,w.id,NULL::text,2,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_album_tracks at ON at.album_id=x.album_id
                    JOIN tracks t ON t.id=at.track_id AND t.available
                    JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type IN ('PHOTO','COVER')
                        AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    UNION ALL
                        SELECT x.album_id::text,w.id,NULL::text,3,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_albums al ON al.id=x.album_id
                    JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.artwork_type='PHOTO'
                        AND (w.entity_id=al.primary_artist_id::text OR EXISTS (
                            SELECT 1 FROM metadata_album_tracks at JOIN metadata_track_artists ta ON ta.track_id=at.track_id
                            JOIN tracks t ON t.id=at.track_id AND t.available WHERE at.album_id=al.id
                                AND ta.artist_id::text=w.entity_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                        ))
                        AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    UNION ALL
                    SELECT x.album_id::text,w.id,NULL::text,4,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_artwork w ON w.entity_type='ALBUM' AND w.entity_id=x.album_id::text
                        AND w.artwork_type='COVER' AND w.provider='LATENTJAM_FALLBACK'
                ), unique_candidates AS (
                    SELECT DISTINCT ON (target_id,coalesce(artwork_id::text,'local:'||local_track_id)) * FROM candidates
                    ORDER BY target_id,coalesce(artwork_id::text,'local:'||local_track_id),priority,manual_lock DESC,
                        is_primary DESC,pixel_area DESC,shape_delta,fetched_at DESC
                ), ranked AS (
                    SELECT *,row_number() OVER (PARTITION BY target_id ORDER BY priority,manual_lock DESC,is_primary DESC,
                        pixel_area DESC,shape_delta,fetched_at DESC,artwork_id NULLS LAST,local_track_id) AS candidate_number
                    FROM unique_candidates
                ) SELECT target_id,artwork_id,local_track_id FROM ranked WHERE candidate_number<=16 ORDER BY target_id,candidate_number""",
            ).use { statement ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows -> while (rows.next()) {
                    refs.getOrPut(rows.getString("target_id"), ::mutableListOf) += ArtworkCandidateRef(
                        rows.getObject("artwork_id", UUID::class.java), rows.getString("local_track_id"),
                    )
                } }
            }
        } finally { values.free() }
        val resolved = loadArtworkCandidates(connection, refs, "ALBUM").toMutableMap()
        if (ids.isNotEmpty()) {
            val missingValues = connection.createArrayOf("uuid", ids.toTypedArray())
            val metadata = try {
                connection.prepareStatement("""SELECT al.id,al.title,coalesce(nullif(al.artist_credit,''),ar.name) AS artist_name
                    FROM metadata_albums al LEFT JOIN metadata_artists ar ON ar.id=al.primary_artist_id WHERE al.id=ANY(?::uuid[])""").use { statement ->
                    statement.setArray(1, missingValues)
                    statement.executeQuery().use { rows -> buildList {
                        while (rows.next()) add(Triple(rows.getObject("id",UUID::class.java).toString(),rows.getString("title"),rows.getString("artist_name")))
                    } }
                }
            } finally { missingValues.free() }
            val palettes = artworkPalettes(connection,"ALBUM",metadata.map { it.first })
            metadata.forEach { (id,title,artist) ->
                val fallback = generatedFallback("ALBUM",id,title,artist,palettes[id] ?: ArtworkPalettes.forEntity("ALBUM",id))
                if (fallback != null) resolved[id] = resolved[id]?.copy(fallback=fallback.fallback) ?: fallback
            }
        }
        return resolved
    }

    /** One finite pass over real album/track/artist images, followed by the album's generated cover. */
    private fun albumArtworkRefs(connection: Connection, albumId: String): List<ArtworkCandidateRef> {
        val sql = """WITH candidates AS (
            SELECT w.id AS artwork_id, NULL::text AS local_track_id, 0 AS priority, w.manual_lock, w.is_primary, w.fetched_at,
                   coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint AS pixel_area,
                   CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END AS shape_delta
            FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=? AND w.artwork_type='COVER' AND w.provider<>'LATENTJAM_FALLBACK'
            UNION ALL
            SELECT NULL::uuid, t.id, 1, FALSE, TRUE, t.updated_at, 0::bigint, 2147483647
            FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available AND t.cover_available
            WHERE at.album_id=?
            UNION ALL
            SELECT w.id, NULL::text, 2, w.manual_lock, w.is_primary, w.fetched_at,
                   coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                   CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
            FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available
            JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type='COVER'
                AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
            WHERE at.album_id=?
            UNION ALL
            SELECT w.id, NULL::text, 3, w.manual_lock, w.is_primary, w.fetched_at,
                   coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                   CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
            FROM metadata_albums al JOIN metadata_artists a ON a.id=al.primary_artist_id OR EXISTS (
                SELECT 1 FROM metadata_album_tracks at JOIN metadata_track_artists ta ON ta.track_id=at.track_id
                WHERE at.album_id=al.id AND ta.artist_id=a.id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
            )
            JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type='PHOTO'
                AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
            WHERE al.id::text=?
            UNION ALL
            SELECT w.id, NULL::text, 4, w.manual_lock, w.is_primary, w.fetched_at,
                   coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                   CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
            FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=? AND w.artwork_type='COVER' AND w.provider='LATENTJAM_FALLBACK'
        ), distinct_candidates AS (
            SELECT DISTINCT ON (coalesce(artwork_id::text, 'local:'||local_track_id)) * FROM candidates
            ORDER BY coalesce(artwork_id::text, 'local:'||local_track_id), priority, manual_lock DESC, is_primary DESC, pixel_area DESC, shape_delta
        ), ranked AS (
            SELECT *, row_number() OVER (ORDER BY priority, manual_lock DESC, is_primary DESC, pixel_area DESC,
                shape_delta, fetched_at DESC, artwork_id NULLS LAST, local_track_id) AS candidate_number
            FROM distinct_candidates
        )
        SELECT artwork_id, local_track_id FROM ranked WHERE candidate_number<=16 ORDER BY candidate_number"""
        return connection.prepareStatement(sql).use { statement ->
            val uuid = UUID.fromString(albumId)
            statement.setString(1, albumId)
            statement.setObject(2, uuid)
            statement.setObject(3, uuid)
            statement.setString(4, albumId)
            statement.setString(5, albumId)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(ArtworkCandidateRef(rows.getObject("artwork_id", UUID::class.java), rows.getString("local_track_id")))
            } }
        }
    }

    private fun trackArtworkRefs(connection: Connection, trackId: String, albumId: UUID?, coverAvailable: Boolean): List<ArtworkCandidateRef> {
        val refs = mutableListOf<ArtworkCandidateRef>()
        refs += queryArtworkRefs(connection, """SELECT id AS artwork_id, NULL::text AS local_track_id FROM metadata_artwork
            WHERE entity_type='TRACK' AND entity_id=? AND artwork_type IN ('PHOTO','COVER')
                AND (manual_lock OR provider<>'LATENTJAM_FALLBACK') ORDER BY manual_lock DESC,is_primary DESC,
                coalesce(width,0)::bigint*coalesce(height,0)::bigint DESC,fetched_at DESC,id LIMIT 8""") { it.setString(1, trackId) }
        if (coverAvailable) refs += ArtworkCandidateRef(null, trackId)
        if (albumId != null) {
            refs += albumArtworkRefs(connection, albumId.toString())
        } else {
            refs += queryArtworkRefs(connection, """SELECT w.id AS artwork_id,NULL::text AS local_track_id FROM metadata_artwork w
                WHERE w.entity_type='ARTIST' AND w.artwork_type='PHOTO' AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                  AND (w.entity_id=(SELECT d.artist_id::text FROM metadata_track_details d WHERE d.track_id=?) OR EXISTS (
                    SELECT 1 FROM metadata_track_artists ta WHERE ta.track_id=? AND ta.artist_id::text=w.entity_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')))
                ORDER BY w.manual_lock DESC,coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint DESC,w.fetched_at DESC,w.id LIMIT 6""") {
                it.setString(1, trackId); it.setString(2, trackId)
            }
            refs += queryArtworkRefs(connection, """SELECT id AS artwork_id,NULL::text AS local_track_id FROM metadata_artwork
                WHERE entity_type='TRACK' AND entity_id=? AND artwork_type='COVER' AND provider='LATENTJAM_FALLBACK'
                ORDER BY manual_lock DESC,is_primary DESC,fetched_at DESC,id LIMIT 1""") { it.setString(1, trackId) }
        }
        return refs.distinctBy { it.artworkId?.toString() ?: "local:${it.localTrackId}" }
    }

    private fun queryArtworkRefs(connection: Connection, sql: String, bind: (java.sql.PreparedStatement) -> Unit): List<ArtworkCandidateRef> =
        connection.prepareStatement(sql).use { statement ->
            bind(statement)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(ArtworkCandidateRef(rows.getObject("artwork_id", UUID::class.java), rows.getString("local_track_id")))
            } }
        }

    private fun trackDetails(connection: Connection, id: String, includeArtwork: Boolean = true): TrackDetailsDto? = connection.prepareStatement(
        """SELECT t.*, d.*, d.track_id AS detail_track_id, a.name AS resolved_artist, al.title AS resolved_album,
           coalesce(d.album_id,(SELECT at.album_id FROM metadata_album_tracks at WHERE at.track_id=t.id ORDER BY at.position LIMIT 1)) AS artwork_album_id,
           EXISTS(SELECT 1 FROM smart_vectors v WHERE v.track_id = t.id AND v.index_kind = 'audio') AS has_embedding
           FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id = t.id
           LEFT JOIN metadata_artists a ON a.id = d.artist_id LEFT JOIN metadata_albums al ON al.id = d.album_id WHERE t.id = ?""",
    ).use { it.setString(1, id); it.executeQuery().use { rows -> if (rows.next()) rows.trackDetails(connection,includeArtwork) else null } }

    private fun trackDetailsBatch(connection: Connection, ids: List<String>): List<TrackDetailsDto> {
        if (ids.isEmpty()) return emptyList()
        val base = ids.mapNotNull { trackDetails(connection,it,includeArtwork=false) }
        val artworks = trackArtworkDescriptors(connection,base.map(TrackDetailsDto::id))
        return base.map { it.copy(artwork=artworks[it.id]) }
    }

    fun search(query: String, limit: Int, offset: Int): MetadataSearchResponse {
        val normalized = query.trim().take(200)
        if (normalized.isEmpty()) return MetadataSearchResponse(emptyList(), emptyList(), emptyList())
        return MetadataSearchResponse(
            artists = artists(normalized, minOf(20, limit.coerceIn(1, 50)), offset),
            albums = albums(normalized, null, minOf(20, limit.coerceIn(1, 50)), offset),
            tracks = catalog.search(normalized, minOf(50, limit.coerceIn(1, 50)), offset).mapNotNull { track(it.id) },
        )
    }

    fun artistTracks(id: UUID, limit: Int, offset: Int): List<TrackDetailsDto> = dataSource.connection.use { connection ->
        val ids = connection.prepareStatement("""SELECT t.id FROM tracks t
            WHERE t.available AND EXISTS (
                SELECT 1 FROM metadata_track_artists ta WHERE ta.artist_id=? AND ta.track_id=t.id
            )
            ORDER BY lower(t.title), t.id LIMIT ? OFFSET ?""").use {
            it.setObject(1, id); it.setInt(2, limit.coerceIn(1, 200)); it.setInt(3, offset.coerceAtLeast(0))
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        trackDetailsBatch(connection,ids)
    }

    fun artistAlbums(id: UUID, limit: Int, offset: Int): List<AlbumSummaryDto> = dataSource.connection.use { connection ->
        val ids = connection.prepareStatement("""SELECT DISTINCT a.id FROM metadata_albums a
            JOIN metadata_album_tracks at ON at.album_id=a.id
            JOIN tracks t ON t.id=at.track_id AND t.available
            LEFT JOIN metadata_track_artists ta ON ta.track_id=at.track_id
            WHERE a.primary_artist_id=? OR ta.artist_id=? ORDER BY a.id LIMIT ? OFFSET ?""").use {
            it.setObject(1, id); it.setObject(2, id); it.setInt(3, limit.coerceIn(1, 200)); it.setInt(4, offset.coerceAtLeast(0))
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getObject(1, UUID::class.java)) } }
        }
        albumSummaries(connection, ids)
    }

    fun unmatchedTracks(limit: Int, offset: Int): List<TrackDetailsDto> = dataSource.connection.use { connection ->
        val ids = connection.prepareStatement("""SELECT t.id FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id=t.id
            WHERE t.available AND coalesce(d.match_status,'UNMATCHED') IN ('UNMATCHED','FAILED','NEEDS_REVIEW')
            ORDER BY coalesce(d.match_status,'UNMATCHED'), lower(t.title), t.id LIMIT ? OFFSET ?""").use {
            it.setInt(1, limit.coerceIn(1, 200)); it.setInt(2, offset.coerceAtLeast(0))
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
        trackDetailsBatch(connection,ids)
    }

    fun artistIdForIdentity(identityKey: String): UUID? = dataSource.connection.use { artistIdForKey(it, identityKey) }

    fun artistDescriptionForIdentity(identityKey: String): String? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT description FROM metadata_artists WHERE identity_key=?").use {
            it.setString(1, identityKey)
            it.executeQuery().use { rows -> if (rows.next()) MetadataNormalizer.plainText(rows.getString(1)) else null }
        }
    }
    fun albumIdForIdentity(identityKey: String): UUID? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT id FROM metadata_albums WHERE identity_key=?").use {
            it.setString(1, identityKey); it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
        }
    }

    fun confirmedRecording(trackId: String): String? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT recording_mbid FROM metadata_track_details WHERE track_id=? AND match_status='MATCHED'").use {
            it.setString(1, trackId); it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    fun markUnmatched(trackId: String, reason: String) = dataSource.connection.use { connection ->
        connection.prepareStatement("UPDATE metadata_track_details SET match_status='UNMATCHED', match_method=?, updated_at=now() WHERE track_id=? AND NOT manual_lock").use {
            it.setString(1, reason.take(80)); it.setString(2, trackId); it.executeUpdate()
        }
    }

    fun markNeedsReview(trackId: String, score: Double, method: String, evidence: Map<String, String>) = dataSource.connection.use { connection ->
        connection.prepareStatement("UPDATE metadata_track_details SET match_status='NEEDS_REVIEW', match_score=?, match_method=?, match_evidence=?::jsonb, updated_at=now() WHERE track_id=? AND NOT manual_lock").use {
            it.setDouble(1, score); it.setString(2, method); it.setString(3, evidenceJson(evidence)); it.setString(4, trackId); it.executeUpdate()
        }
    }

    fun sources(entityType: String, entityId: String): List<MetadataSourceDto> = dataSource.connection.use { sources(it, entityType, entityId) }

    private fun sources(connection: Connection, entityType: String, entityId: String): List<MetadataSourceDto> = connection.prepareStatement(
        "SELECT field_name, provider, external_id, source_url, confidence, license, attribution, storage_allowed, verified, fetched_at FROM metadata_sources WHERE entity_type = ? AND entity_id = ? ORDER BY field_name, provider",
    ).use {
        it.setString(1, entityType); it.setString(2, entityId)
        it.executeQuery().use { rows -> buildList { while (rows.next()) add(MetadataSourceDto(
            rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getObject(5)?.toString()?.toDoubleOrNull(),
            rows.getString(6), rows.getString(7), rows.getObject(8)?.let { rows.getBoolean(8) }, rows.getBoolean(9), rows.getTimestamp(10).toInstant().toString(),
        )) } }
    }

    fun artwork(id: UUID): ArtworkDto? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM metadata_artwork WHERE id = ?").use { it.setObject(1, id); it.executeQuery().use { rows -> if (rows.next()) rows.artwork() else null } }
    }

    fun ensureArtworkPalette(entityType: String, entityId: String): ArtworkPaletteDto {
        val type = entityType.uppercase()
        require(type in setOf("ARTIST", "ALBUM", "TRACK"))
        val computed = ArtworkPalettes.forEntity(type, entityId)
        return dataSource.connection.use { connection ->
            connection.prepareStatement("INSERT INTO metadata_artwork_identity(entity_type,entity_id,palette_id) VALUES (?,?,?) ON CONFLICT(entity_type,entity_id) DO NOTHING").use {
                it.setString(1, type); it.setString(2, entityId); it.setString(3, computed.id); it.executeUpdate()
            }
            connection.prepareStatement("SELECT palette_id FROM metadata_artwork_identity WHERE entity_type=? AND entity_id=?").use {
                it.setString(1, type); it.setString(2, entityId)
                it.executeQuery().use { rows -> check(rows.next()); requireNotNull(ArtworkPalettes.get(rows.getString(1))) }
            }
        }
    }

    /** Returns true when the normal resolver finds a real image for this entity or its relations. */
    fun hasResolvedRealArtwork(entityType: String, entityId: String): Boolean = dataSource.connection.use { connection ->
        val resolved = when (entityType.uppercase()) {
            "ARTIST" -> artistArtworkDescriptors(connection, listOf(UUID.fromString(entityId)))[entityId]
            "ALBUM" -> albumArtworkDescriptors(connection, listOf(UUID.fromString(entityId)))[entityId]
            "TRACK" -> trackArtworkDescriptors(connection, listOf(entityId))[entityId]
            else -> null
        }
        resolved != null && resolved.state != "GENERATED"
    }

    /** Tracks on an album share its generated fallback instead of storing a duplicate per track. */
    fun trackHasAlbum(trackId: String): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("""SELECT EXISTS(
            SELECT 1 FROM metadata_track_details d WHERE d.track_id=? AND d.album_id IS NOT NULL
            UNION ALL SELECT 1 FROM metadata_album_tracks at WHERE at.track_id=?
        )""").use {
            it.setString(1, trackId); it.setString(2, trackId)
            it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    fun ensureArtworkPalettes(entities: Collection<Pair<String, String>>) = dataSource.connection.use { connection ->
        ensureArtworkPalettes(connection, entities)
    }

    private fun ensureArtworkPalettes(connection: Connection, entities: Collection<Pair<String, String>>) {
        val unique = entities.map { it.first.uppercase() to it.second }.distinct()
            .filter { it.first in setOf("ARTIST", "ALBUM", "TRACK") }
        if (unique.isEmpty()) return
        connection.prepareStatement("INSERT INTO metadata_artwork_identity(entity_type,entity_id,palette_id) VALUES (?,?,?) ON CONFLICT(entity_type,entity_id) DO NOTHING").use { statement ->
            unique.forEach { (type, id) ->
                statement.setString(1, type); statement.setString(2, id); statement.setString(3, ArtworkPalettes.forEntity(type, id).id); statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /** Resolve photos first, then real discography art, and finally the artist's generated avatar. */
    private fun artistArtworkDescriptors(connection: Connection, artistIds: Collection<UUID>): Map<String, ArtworkDto> {
        val ids = artistIds.distinct()
        if (ids.isEmpty()) return emptyMap()
        ensureArtworkPalettes(connection, ids.map { "ARTIST" to it.toString() })
        val values = connection.createArrayOf("uuid", ids.toTypedArray())
        val refs = linkedMapOf<String, MutableList<ArtworkCandidateRef>>()
        try {
            connection.prepareStatement(
                """WITH wanted AS (SELECT unnest(?::uuid[]) AS artist_id), candidates AS (
                    SELECT x.artist_id::text AS target_id,w.id AS artwork_id,NULL::text AS local_track_id,0 AS priority,
                           w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint AS pixel_area,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END AS shape_delta
                    FROM wanted x JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.entity_id=x.artist_id::text
                        AND w.artwork_type='PHOTO' AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    UNION ALL
                    SELECT x.artist_id::text,w.id,NULL::text,1,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_albums al ON al.primary_artist_id=x.artist_id OR EXISTS (
                        SELECT 1 FROM metadata_album_tracks ax JOIN metadata_track_artists ta ON ta.track_id=ax.track_id
                        JOIN tracks at ON at.id=ax.track_id AND at.available
                        WHERE ax.album_id=al.id AND ta.artist_id=x.artist_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                    )
                    JOIN metadata_artwork w ON w.entity_type='ALBUM' AND w.entity_id=al.id::text AND w.artwork_type='COVER'
                        AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    WHERE EXISTS(SELECT 1 FROM metadata_album_tracks ax JOIN tracks at ON at.id=ax.track_id AND at.available WHERE ax.album_id=al.id)
                    UNION ALL
                    SELECT x.artist_id::text,w.id,NULL::text,2,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_track_artists ta ON ta.artist_id=x.artist_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                    JOIN tracks t ON t.id=ta.track_id AND t.available
                    JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type IN ('PHOTO','COVER')
                        AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                    UNION ALL
                    SELECT x.artist_id::text,NULL::uuid,t.id,3,FALSE,TRUE,t.updated_at,0::bigint,2147483647
                    FROM wanted x JOIN metadata_track_artists ta ON ta.artist_id=x.artist_id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                    JOIN tracks t ON t.id=ta.track_id AND t.available AND t.cover_available
                    UNION ALL
                    SELECT x.artist_id::text,w.id,NULL::text,4,w.manual_lock,w.is_primary,w.fetched_at,
                           coalesce(w.width,0)::bigint*coalesce(w.height,0)::bigint,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width-w.height) END
                    FROM wanted x JOIN metadata_artwork w ON w.entity_type='ARTIST' AND w.entity_id=x.artist_id::text
                        AND w.provider='LATENTJAM_FALLBACK' AND w.artwork_type IN ('AVATAR','PHOTO','COVER')
                ), unique_candidates AS (
                    SELECT DISTINCT ON (target_id,coalesce(artwork_id::text,'local:'||local_track_id)) * FROM candidates
                    ORDER BY target_id,coalesce(artwork_id::text,'local:'||local_track_id),priority,manual_lock DESC,
                        is_primary DESC,pixel_area DESC,shape_delta,fetched_at DESC
                ), ranked AS (
                    SELECT *,row_number() OVER (PARTITION BY target_id ORDER BY priority,manual_lock DESC,is_primary DESC,
                        pixel_area DESC,shape_delta,fetched_at DESC,artwork_id NULLS LAST,local_track_id) AS candidate_number
                    FROM unique_candidates
                ) SELECT target_id,artwork_id,local_track_id FROM ranked WHERE candidate_number<=12 ORDER BY target_id,candidate_number""",
            ).use { statement ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows -> while (rows.next()) {
                    refs.getOrPut(rows.getString("target_id"), ::mutableListOf) += ArtworkCandidateRef(
                        rows.getObject("artwork_id", UUID::class.java), rows.getString("local_track_id"),
                    )
                } }
            }
        } finally { values.free() }
        val resolved = loadArtworkCandidates(connection, refs, "ARTIST").toMutableMap()
        if (ids.isNotEmpty()) {
            val missingValues = connection.createArrayOf("uuid", ids.toTypedArray())
            val metadata = try {
                connection.prepareStatement("SELECT id,name FROM metadata_artists WHERE id=ANY(?::uuid[])").use { statement ->
                    statement.setArray(1, missingValues)
                    statement.executeQuery().use { rows -> buildList {
                        while (rows.next()) add(rows.getObject("id",UUID::class.java).toString() to rows.getString("name"))
                    } }
                }
            } finally { missingValues.free() }
            val palettes = artworkPalettes(connection,"ARTIST",metadata.map { it.first })
            metadata.forEach { (id,name) ->
                val fallback = generatedFallback("ARTIST",id,name,null,palettes[id] ?: ArtworkPalettes.forEntity("ARTIST",id))
                if (fallback != null) resolved[id] = resolved[id]?.copy(fallback=fallback.fallback) ?: fallback
            }
        }
        return resolved
    }

    private fun generatedFallback(
        entityType: String,
        entityId: String,
        title: String,
        subtitle: String?,
        palette: ArtworkPaletteDto,
        sourceEntityType: String = entityType,
        sourceEntityId: String = entityId,
    ): ArtworkDto? {
        val safeTitle = MetadataNormalizer.display(title) ?: return null
        val artist = MetadataNormalizer.display(subtitle)
        val template = if (entityType == "ARTIST") "artist-monogram-v4" else "release-cover-v4"
        val fallback = ArtworkFallbackDto(safeTitle,artist,template,palette.id,palette,
            monogram=if (entityType == "ARTIST") ArtworkPalettes.initials(safeTitle) else null)
        return ArtworkDto(
            id="fallback:$sourceEntityType:$sourceEntityId",url="",type=if (entityType == "ARTIST") "AVATAR" else "COVER",
            provider="LATENTJAM_FALLBACK",storageAllowed=true,entityType=entityType,entityId=entityId,
            representationType=if (entityType == "ARTIST") "GENERATED_ARTIST" else "GENERATED_ALBUM",
            state="GENERATED",inherited=sourceEntityType!=entityType || sourceEntityId!=entityId,generated=true,
            sourceEntityType=sourceEntityType,sourceEntityId=sourceEntityId,paletteId=palette.id,palette=palette,
            templateId=template,artworkRevision=1,fallback=fallback,
        )
    }

    private fun artwork(connection: Connection, id: UUID): ArtworkDto? = connection.prepareStatement("SELECT * FROM metadata_artwork WHERE id=?").use {
        it.setObject(1, id); it.executeQuery().use { rows -> if (rows.next()) rows.artwork() else null }
    }

    fun selectArtwork(id: UUID): ArtworkDto? = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val target = connection.prepareStatement("SELECT entity_type, entity_id, artwork_type, source_url, license, attribution, storage_allowed FROM metadata_artwork WHERE id=? FOR UPDATE").use {
                it.setObject(1, id)
                it.executeQuery().use { rows -> if (rows.next()) arrayOf<Any?>(
                    rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6), rows.getObject(7)?.let { _ -> rows.getBoolean(7) },
                ) else null }
            } ?: run { connection.rollback(); return@use null }
            connection.prepareStatement("UPDATE metadata_artwork SET manual_lock=FALSE, is_primary=FALSE WHERE entity_type=? AND entity_id=? AND artwork_type=?").use {
                it.setString(1, target[0] as String); it.setString(2, target[1] as String); it.setString(3, target[2] as String); it.executeUpdate()
            }
            connection.prepareStatement("UPDATE metadata_artwork SET manual_lock=TRUE, is_primary=TRUE WHERE id=?").use {
                it.setObject(1, id); it.executeUpdate()
            }
            insertSource(connection, target[0] as String, target[1] as String, "artworkSelection", "OWNER", id.toString(),
                target[3] as String?, 1.0, target[4] as String?, target[5] as String?, target[6] as Boolean?, true)
            connection.commit()
            artwork(connection, id)
        } catch (failure: Throwable) { runCatching { connection.rollback() }; throw failure }
        finally { connection.autoCommit = true }
    }

    fun artworkAsset(id: UUID): StoredArtwork? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT cache_path, image_url, provider, mime_type, sha256, storage_allowed FROM metadata_artwork WHERE id=?").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> if (!rows.next()) null else StoredArtwork(id, rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), rows.getBoolean(6)) }
        }
    }

    fun artworkForEntity(entityType: String, entityId: String, artworkType: String): ArtworkDto? = dataSource.connection.use { artwork(it, entityType, entityId, artworkType) }

    /** Finds missing artwork and pre-v2 generated cards for a one-time local visual upgrade. */
    fun missingArtworkFallbackTargets(): List<ArtworkFallbackTarget> = dataSource.connection.use { connection ->
        val targets = mutableListOf<ArtworkFallbackTarget>()
        val queries = listOf(
            """SELECT 'ARTIST' AS entity_type,a.id::text AS entity_id,'AVATAR' AS artwork_type,a.name AS title,NULL::text AS subtitle
                FROM metadata_artists a
                WHERE EXISTS (SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available WHERE ta.artist_id=a.id)
                  AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type='PHOTO')
                  AND NOT EXISTS (
                      SELECT 1 FROM metadata_albums al
                      WHERE (al.primary_artist_id=a.id OR EXISTS (
                          SELECT 1 FROM metadata_album_tracks ax JOIN metadata_track_artists ta ON ta.track_id=ax.track_id
                          JOIN tracks t ON t.id=ax.track_id AND t.available
                          WHERE ax.album_id=al.id AND ta.artist_id=a.id AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                      )) AND EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks t ON t.id=ax.track_id AND t.available WHERE ax.album_id=al.id)
                      AND (
                          EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=al.id::text AND w.artwork_type='COVER' AND w.provider<>'LATENTJAM_FALLBACK')
                          OR EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks t ON t.id=ax.track_id AND t.available AND t.cover_available WHERE ax.album_id=al.id)
                          OR EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks t ON t.id=ax.track_id AND t.available
                              JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type IN ('PHOTO','COVER') AND w.provider<>'LATENTJAM_FALLBACK'
                              WHERE ax.album_id=al.id)
                      )
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available
                      WHERE ta.artist_id=a.id AND ta.role IN ('ARTIST','ALBUM_ARTIST') AND (
                          t.cover_available OR EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='TRACK' AND w.entity_id=t.id
                              AND w.artwork_type IN ('PHOTO','COVER') AND w.provider<>'LATENTJAM_FALLBACK')
                      )
                  )
                  AND (NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type='AVATAR')
                       OR EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type='AVATAR'
                           AND w.provider='LATENTJAM_FALLBACK' AND w.external_id NOT LIKE 'v4-%'))""",
            """SELECT 'ALBUM' AS entity_type,a.id::text AS entity_id,'COVER' AS artwork_type,a.title,
                    coalesce(nullif(a.artist_credit,''), ar.name,
                        (SELECT nullif(t.album_artist,'') FROM metadata_album_tracks ax JOIN tracks t ON t.id=ax.track_id AND t.available WHERE ax.album_id=a.id ORDER BY ax.position,t.id LIMIT 1),
                        (SELECT nullif(t.artist,'') FROM metadata_album_tracks ax JOIN tracks t ON t.id=ax.track_id AND t.available WHERE ax.album_id=a.id ORDER BY ax.position,t.id LIMIT 1)) AS subtitle
                FROM metadata_albums a LEFT JOIN metadata_artists ar ON ar.id=a.primary_artist_id
                WHERE EXISTS (SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available WHERE at.album_id=a.id)
                  AND NOT EXISTS (SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available AND t.cover_available WHERE at.album_id=a.id)
                  AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=a.id::text AND w.artwork_type='COVER' AND w.provider<>'LATENTJAM_FALLBACK')
                  AND NOT EXISTS (SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available
                      JOIN metadata_artwork w ON w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type IN ('PHOTO','COVER')
                          AND w.provider<>'LATENTJAM_FALLBACK' WHERE at.album_id=a.id)
                  AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.artwork_type='PHOTO'
                      AND w.provider<>'LATENTJAM_FALLBACK' AND (w.entity_id=a.primary_artist_id::text OR EXISTS (
                          SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available
                          JOIN metadata_track_artists ta ON ta.track_id=t.id AND ta.artist_id::text=w.entity_id
                              AND ta.role IN ('ARTIST','ALBUM_ARTIST') WHERE at.album_id=a.id
                      )))
                  AND (NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=a.id::text AND w.artwork_type='COVER')
                       OR EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=a.id::text AND w.artwork_type='COVER'
                           AND w.provider='LATENTJAM_FALLBACK' AND w.external_id NOT LIKE 'v4-%'))""",
            """SELECT 'TRACK' AS entity_type,t.id AS entity_id,'COVER' AS artwork_type,t.title,coalesce(nullif(t.artist,''),nullif(t.album_artist,'')) AS subtitle
                FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id=t.id
                WHERE t.available AND NOT t.cover_available AND d.album_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM metadata_album_tracks at WHERE at.track_id=t.id)
                  AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type='COVER' AND w.provider<>'LATENTJAM_FALLBACK')
                  AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.artwork_type='PHOTO'
                      AND w.provider<>'LATENTJAM_FALLBACK' AND (w.entity_id=d.artist_id::text OR EXISTS (
                          SELECT 1 FROM metadata_track_artists ta WHERE ta.track_id=t.id AND ta.artist_id::text=w.entity_id
                              AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                      )))
                  AND (NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type='COVER')
                       OR EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='TRACK' AND w.entity_id=t.id AND w.artwork_type='COVER'
                           AND w.provider='LATENTJAM_FALLBACK' AND w.external_id NOT LIKE 'v4-%'))""",
        )
        queries.forEach { sql ->
            connection.prepareStatement(sql).use { statement ->
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        targets += ArtworkFallbackTarget(rows.getString("entity_type"), rows.getString("entity_id"),
                            rows.getString("artwork_type"), rows.getString("title"), rows.getString("subtitle"))
                    }
                }
            }
        }
        targets
    }

    private fun artwork(connection: Connection, entityType: String, entityId: String, artworkType: String): ArtworkDto? = connection.prepareStatement(
        "SELECT * FROM metadata_artwork WHERE entity_type = ? AND entity_id = ? AND artwork_type = ? ORDER BY manual_lock DESC, is_primary DESC, fetched_at DESC LIMIT 1",
    ).use {
        it.setString(1, entityType); it.setString(2, entityId); it.setString(3, artworkType)
        it.executeQuery().use { rows -> if (rows.next()) rows.artwork() else null }
    }

    fun metadataStatus(): MetadataStatusDto = dataSource.connection.use { connection ->
        fun count(sql: String): Int = connection.createStatement().use { it.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) } }
        val paused = connection.createStatement().use { it.executeQuery("SELECT paused FROM metadata_job_control WHERE singleton").use { rows -> rows.next(); rows.getBoolean(1) } }
        val updated = connection.createStatement().use { it.executeQuery("SELECT max(updated_at) FROM metadata_jobs").use { rows -> rows.next(); rows.getTimestamp(1)?.toInstant()?.toString() } }
        val lastSync = connection.createStatement().use { it.executeQuery("SELECT max(updated_at) FROM tracks").use { rows -> rows.next(); rows.getTimestamp(1)?.toInstant()?.toString() } }
        MetadataStatusDto(
            tracksTotal = count("SELECT count(*) FROM tracks WHERE available"),
            tracksMatched = count("SELECT count(*) FROM metadata_track_details d JOIN tracks t ON t.id=d.track_id WHERE t.available AND d.match_status='MATCHED'"),
            tracksNeedsReview = count("SELECT count(*) FROM metadata_track_details d JOIN tracks t ON t.id=d.track_id WHERE t.available AND d.match_status='NEEDS_REVIEW'"),
            tracksUnmatched = count("SELECT count(*) FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id=t.id WHERE t.available AND coalesce(d.match_status,'UNMATCHED')='UNMATCHED'"),
            artistsTotal = count("""SELECT count(*) FROM metadata_artists a WHERE EXISTS (
                SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available WHERE ta.artist_id=a.id)"""),
            artistsEnriched = count("""SELECT count(*) FROM metadata_artists a WHERE a.match_status='MATCHED' AND EXISTS (
                SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available WHERE ta.artist_id=a.id)"""),
            artistsWithoutArtwork = count("""SELECT count(*) FROM metadata_artists a WHERE EXISTS (
                SELECT 1 FROM metadata_track_artists ta JOIN tracks t ON t.id=ta.track_id AND t.available WHERE ta.artist_id=a.id)
                AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type IN ('PHOTO','AVATAR'))"""),
            albumsTotal = count("""SELECT count(*) FROM metadata_albums a WHERE EXISTS (
                SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available WHERE at.album_id=a.id)"""),
            albumsEnriched = count("""SELECT count(*) FROM metadata_albums a WHERE a.match_status='MATCHED' AND EXISTS (
                SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available WHERE at.album_id=a.id)"""),
            albumsWithoutArtwork = count("""SELECT count(*) FROM metadata_albums a WHERE EXISTS (
                SELECT 1 FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available WHERE at.album_id=a.id)
                AND NOT EXISTS (SELECT 1 FROM metadata_album_tracks ax JOIN tracks tx ON tx.id=ax.track_id AND tx.available AND tx.cover_available WHERE ax.album_id=a.id)
                AND NOT EXISTS (SELECT 1 FROM metadata_artwork w WHERE w.entity_type='ALBUM' AND w.entity_id=a.id::text AND w.artwork_type='COVER')"""),
            queued = count("SELECT count(*) FROM metadata_jobs WHERE status='QUEUED'"), running = count("SELECT count(*) FROM metadata_jobs WHERE status='RUNNING'"),
            completed = count("SELECT count(*) FROM metadata_jobs WHERE status='COMPLETED'"), failed = count("SELECT count(*) FROM metadata_jobs WHERE status='FAILED'"),
            pendingCandidates = count("SELECT count(*) FROM metadata_match_candidates WHERE state='PENDING'"), paused = paused, lastUpdatedAt = updated, lastSyncAt = lastSync,
        )
    }

    fun candidates(trackId: String? = null, limit: Int = 100, offset: Int = 0): List<MetadataMatchCandidateDto> = dataSource.connection.use { connection ->
        val sql = if (trackId == null) "SELECT * FROM metadata_match_candidates WHERE state='PENDING' ORDER BY score DESC, created_at LIMIT ? OFFSET ?"
        else "SELECT * FROM metadata_match_candidates WHERE track_id=? AND state='PENDING' ORDER BY score DESC, created_at LIMIT ? OFFSET ?"
        connection.prepareStatement(sql).use {
            var i = 1; if (trackId != null) it.setString(i++, trackId); it.setInt(i++, limit.coerceIn(1, 200)); it.setInt(i, offset.coerceAtLeast(0))
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.candidate()) } }
        }
    }

    fun candidateById(candidateId: UUID): MetadataMatchCandidateDto? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM metadata_match_candidates WHERE id=? AND state='PENDING'").use {
            it.setObject(1, candidateId); it.executeQuery().use { rows -> if (rows.next()) rows.candidate() else null }
        }
    }

    fun duplicateGroups(limit: Int = 100): List<DuplicateFileDto> = dataSource.connection.use { connection ->
        connection.prepareStatement("""SELECT 'RECORDING:'||d.recording_mbid AS duplicate_key, 'RECORDING_MBID' AS identity_type
            FROM metadata_track_details d JOIN tracks t ON t.id=d.track_id AND t.available WHERE d.recording_mbid IS NOT NULL
            GROUP BY d.recording_mbid HAVING count(DISTINCT d.track_id)>1 ORDER BY count(DISTINCT d.track_id) DESC LIMIT ?""").use { statement ->
            statement.setInt(1, limit.coerceIn(1, 500))
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) {
                    val key = rows.getString(1)
                    val identityType = rows.getString(2)
                    val recordingMbid = key.removePrefix("RECORDING:")
                    val tracks = connection.prepareStatement("""SELECT t.id, t.title, t.artist, t.album, t.available, t.file_size FROM metadata_track_details d
                        JOIN tracks t ON t.id=d.track_id AND t.available WHERE d.recording_mbid=? ORDER BY t.relative_path""").use { inner ->
                        inner.setString(1, recordingMbid); inner.executeQuery().use { matches -> buildList { while (matches.next()) add(DuplicateTrackDto(
                            matches.getString(1), matches.getString(2), matches.getString(3), matches.getString(4), matches.getBoolean(5), matches.getLong(6),
                        )) } }
                    }
                    add(DuplicateFileDto(key, identityType, tracks))
                }
            } }
        }
    }

    fun enqueue(jobType: String = "ENRICH_TRACK", limit: Int? = null): Int = dataSource.connection.use { connection ->
        val sql = """INSERT INTO metadata_jobs(id, job_type, track_id)
            SELECT gen_random_uuid(), ?, t.id FROM tracks t LEFT JOIN metadata_track_details d ON d.track_id=t.id
            WHERE t.available AND (? <> 'ENRICH_TRACK' OR d.match_status IN ('UNMATCHED','FAILED') OR d.match_status IS NULL)
            AND NOT EXISTS (SELECT 1 FROM metadata_jobs j WHERE j.track_id=t.id AND j.status IN ('QUEUED','RUNNING'))
            ORDER BY t.relative_path LIMIT coalesce(?::integer, 2147483647) ON CONFLICT DO NOTHING"""
        connection.prepareStatement(sql).use {
            it.setString(1, jobType); it.setString(2, jobType); it.setObject(3, limit?.coerceIn(1, 5000)); it.executeUpdate()
        }
    }

    fun enqueueTrackIds(trackIds: Collection<String>, jobType: String = "REFRESH_TRACK"): Int {
        val ids = trackIds.map(String::trim).filter { it.matches(Regex("[a-fA-F0-9]{64}")) }.distinct().take(500)
        if (ids.isEmpty()) return 0
        return dataSource.connection.use { connection ->
            connection.prepareStatement("""INSERT INTO metadata_jobs(id,job_type,track_id)
                SELECT gen_random_uuid(), ?, t.id FROM tracks t WHERE t.available AND t.id=ANY(?::text[])
                AND NOT EXISTS (SELECT 1 FROM metadata_jobs j WHERE j.track_id=t.id AND j.status IN ('QUEUED','RUNNING'))
                ON CONFLICT DO NOTHING""").use {
                it.setString(1, jobType); it.setArray(2, connection.createArrayOf("text", ids.toTypedArray())); it.executeUpdate()
            }
        }
    }

    fun claimNext(): MetadataJob? = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val paused = connection.createStatement().use { it.executeQuery("SELECT paused FROM metadata_job_control WHERE singleton FOR UPDATE").use { rows -> rows.next(); rows.getBoolean(1) } }
            if (paused) { connection.commit(); return null }
            val claimed = connection.prepareStatement("""SELECT id, track_id, job_type, attempts FROM metadata_jobs WHERE status='QUEUED' AND next_attempt_at <= now()
                ORDER BY next_attempt_at, created_at LIMIT 1 FOR UPDATE SKIP LOCKED""").use { it.executeQuery().use { rows -> if (rows.next()) MetadataJob(rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), rows.getInt(4)) else null } }
            if (claimed != null) connection.prepareStatement("UPDATE metadata_jobs SET status='RUNNING', attempts=attempts+1, locked_at=now(), updated_at=now() WHERE id=?").use {
                it.setObject(1, claimed.id); it.executeUpdate()
            }
            connection.commit()
            claimed?.copy(attempts = claimed.attempts + 1)
        } catch (failure: Throwable) { runCatching { connection.rollback() }; throw failure }
        finally { connection.autoCommit = true }
    }

    fun complete(job: MetadataJob) = updateJob(job.id, "COMPLETED", null, null)

    fun fail(job: MetadataJob, message: String, retry: Boolean, retryAfterSeconds: Long? = null) {
        val backoff = (5L shl job.attempts.coerceIn(0, 8)).coerceAtMost(3600)
        val jitter = kotlin.random.Random.nextLong(0, maxOf(1, backoff / 4))
        val seconds = retryAfterSeconds?.coerceIn(1, 3600) ?: (backoff + jitter).coerceAtMost(3600)
        updateJob(job.id, if (retry) "QUEUED" else "FAILED", message.take(600), if (retry) seconds else null)
    }

    private fun updateJob(id: UUID, status: String, error: String?, retryAfterSeconds: Long?) = dataSource.connection.use { connection ->
        connection.prepareStatement("""UPDATE metadata_jobs SET status=?, last_error=?, locked_at=NULL,
            next_attempt_at=CASE WHEN ?::bigint IS NULL THEN next_attempt_at ELSE now() + (?::bigint * interval '1 second') END, updated_at=now() WHERE id=?""").use {
            it.setString(1, status); it.setString(2, error); it.setObject(3, retryAfterSeconds); it.setObject(4, retryAfterSeconds); it.setObject(5, id); it.executeUpdate()
        }
    }

    fun resumeInterrupted() = dataSource.connection.use { connection ->
        connection.createStatement().use { it.executeUpdate("UPDATE metadata_jobs SET status='QUEUED', locked_at=NULL, next_attempt_at=now(), updated_at=now() WHERE status='RUNNING'") }
    }

    fun setPaused(paused: Boolean) = dataSource.connection.use { connection ->
        connection.prepareStatement("UPDATE metadata_job_control SET paused=?, updated_at=now() WHERE singleton").use { it.setBoolean(1, paused); it.executeUpdate() }
    }

    fun isPaused(): Boolean = dataSource.connection.use { connection ->
        connection.createStatement().use { it.executeQuery("SELECT paused FROM metadata_job_control WHERE singleton").use { rows -> rows.next(); rows.getBoolean(1) } }
    }

    fun recordProviderCache(provider: String, key: String, status: Int, body: String?, ttlSeconds: Long, etag: String? = null, lastModified: String? = null) {
        dataSource.connection.use { connection ->
            val isLastFm = provider.equals("LASTFM", ignoreCase = true)
            val incomingBytes = body?.toByteArray(StandardCharsets.UTF_8)?.size?.toLong() ?: 0L
            if (isLastFm) {
                connection.autoCommit = false
                try {
                    connection.prepareStatement("DELETE FROM metadata_provider_cache WHERE provider=? AND expires_at<=now()").use {
                        it.setString(1, provider); it.executeUpdate()
                    }
                    val existingBytes = connection.prepareStatement("SELECT coalesce(octet_length(response_json::text),0) FROM metadata_provider_cache WHERE provider=? AND cache_key=?").use {
                        it.setString(1, provider); it.setString(2, key); it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
                    }
                    var totalBytes = providerCacheBytes(connection, provider)
                    while (totalBytes - existingBytes + incomingBytes > LASTFM_CACHE_MAX_BYTES) {
                        val removed = connection.prepareStatement("""DELETE FROM metadata_provider_cache WHERE provider=? AND cache_key=(
                            SELECT cache_key FROM metadata_provider_cache WHERE provider=? AND cache_key<>? ORDER BY fetched_at LIMIT 1)""").use {
                            it.setString(1, provider); it.setString(2, provider); it.setString(3, key); it.executeUpdate()
                        }
                        if (removed == 0) break
                        totalBytes = providerCacheBytes(connection, provider)
                    }
                    if (totalBytes - existingBytes + incomingBytes <= LASTFM_CACHE_MAX_BYTES) upsertProviderCache(connection, provider, key, status, body, ttlSeconds, etag, lastModified)
                    connection.commit()
                } catch (failure: Throwable) {
                    runCatching { connection.rollback() }
                    throw failure
                } finally { connection.autoCommit = true }
            } else {
                connection.prepareStatement("DELETE FROM metadata_provider_cache WHERE expires_at<=now() AND provider=?").use {
                    it.setString(1, provider); it.executeUpdate()
                }
                upsertProviderCache(connection, provider, key, status, body, ttlSeconds, etag, lastModified)
            }
        }
    }

    private fun providerCacheBytes(connection: Connection, provider: String): Long = connection.prepareStatement(
        "SELECT coalesce(sum(octet_length(response_json::text)),0) FROM metadata_provider_cache WHERE provider=?",
    ).use { it.setString(1, provider); it.executeQuery().use { rows -> rows.next(); rows.getLong(1) } }

    private fun upsertProviderCache(connection: Connection, provider: String, key: String, status: Int, body: String?, ttlSeconds: Long, etag: String?, lastModified: String?) {
        connection.prepareStatement("""INSERT INTO metadata_provider_cache(provider, cache_key, response_status, response_json, etag, last_modified, expires_at)
            VALUES (?, ?, ?, ?::jsonb, ?, ?, now() + (? * interval '1 second')) ON CONFLICT(provider, cache_key) DO UPDATE SET
            response_status=EXCLUDED.response_status, response_json=EXCLUDED.response_json, etag=EXCLUDED.etag, last_modified=EXCLUDED.last_modified,
            fetched_at=now(), expires_at=EXCLUDED.expires_at""").use {
            it.setString(1, provider); it.setString(2, key); it.setInt(3, status); it.setString(4, body); it.setString(5, etag); it.setString(6, lastModified)
            it.setLong(7, ttlSeconds.coerceIn(1, 2_592_000)); it.executeUpdate()
        }
    }

    fun providerCache(provider: String, key: String): Pair<Int, String?>? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT response_status, response_json::text FROM metadata_provider_cache WHERE provider=? AND cache_key=? AND expires_at > now()").use {
            it.setString(1, provider); it.setString(2, key); it.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) to rows.getString(2) else null }
        }
    }

    fun saveCandidate(track: TrackRecord, provider: String, candidate: RecordingCandidate, score: MatchScore) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("""INSERT INTO metadata_match_candidates(id, track_id, provider, external_id, score, method, evidence)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb) ON CONFLICT(track_id, provider, external_id) DO UPDATE SET score=EXCLUDED.score,
                method=EXCLUDED.method, evidence=EXCLUDED.evidence, created_at=now() WHERE metadata_match_candidates.state='PENDING'""").use {
                it.setObject(1, UUID.randomUUID()); it.setString(2, track.id); it.setString(3, provider); it.setString(4, candidate.id)
                it.setDouble(5, score.score); it.setString(6, score.method); it.setString(7, json.encodeToString(score.evidence)); it.executeUpdate()
            }
            if (score.status == "MATCHED") {
                confirmTrackMatch(connection, track, candidate, score, manual = false)
                connection.prepareStatement("UPDATE metadata_match_candidates SET state='CONFIRMED', reviewed_at=now() WHERE track_id=? AND provider=? AND external_id=?").use {
                    it.setString(1, track.id); it.setString(2, provider); it.setString(3, candidate.id); it.executeUpdate()
                }
            }
            else if (score.status == "NEEDS_REVIEW") connection.prepareStatement("UPDATE metadata_track_details SET match_status='NEEDS_REVIEW', match_score=?, match_method=?, match_evidence=?::jsonb, updated_at=now() WHERE track_id=? AND NOT manual_lock").use {
                it.setDouble(1, score.score); it.setString(2, score.method); it.setString(3, evidenceJson(score.evidence)); it.setString(4, track.id); it.executeUpdate()
            }
        }
    }

    fun confirmCandidate(candidateId: UUID, ownerTrackId: String): Boolean = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val candidate = connection.prepareStatement("SELECT external_id, score, method, evidence::text, track_id FROM metadata_match_candidates WHERE id=? AND state='PENDING' FOR UPDATE").use {
                it.setObject(1, candidateId); it.executeQuery().use { rows -> if (!rows.next()) null else rows.getCandidateRow() }
            } ?: run { connection.rollback(); return false }
            require(candidate.trackId == ownerTrackId) { "Candidate does not belong to the requested track" }
            val track = catalog.findTrack(ownerTrackId, availableOnly = false) ?: run { connection.rollback(); return false }
            val recording = RecordingCandidate(candidate.externalId, track.title, track.artist, track.album, track.durationMs, track.localMetadata.isrcs.toSet())
            val score = MatchScore(candidate.score, "MATCHED", candidate.method, candidate.evidence)
            confirmTrackMatch(connection, track, recording, score, manual = true)
            connection.prepareStatement("UPDATE metadata_match_candidates SET state='CONFIRMED', reviewed_at=now() WHERE id=?").use { it.setObject(1, candidateId); it.executeUpdate() }
            connection.prepareStatement("INSERT INTO metadata_jobs(id,job_type,track_id) VALUES (gen_random_uuid(),'REFRESH_TRACK',?) ON CONFLICT DO NOTHING").use {
                it.setString(1, ownerTrackId); it.executeUpdate()
            }
            connection.commit(); true
        } catch (failure: Throwable) { runCatching { connection.rollback() }; throw failure }
        finally { connection.autoCommit = true }
    }

    private fun confirmTrackMatch(connection: Connection, track: TrackRecord, candidate: RecordingCandidate, score: MatchScore, manual: Boolean) {
        connection.prepareStatement("""UPDATE metadata_track_details SET recording_mbid=?, release_mbid=coalesce(?, release_mbid),
            release_group_mbid=coalesce(?, release_group_mbid), isrcs=CASE WHEN cardinality(?::text[])=0 THEN isrcs ELSE ?::text[] END,
            match_status='MATCHED', match_score=?, match_method=?, match_evidence=?::jsonb, manual_lock=manual_lock OR ?, enriched_at=now(), updated_at=now()
            WHERE track_id=?""").use {
            it.setString(1, candidate.id); it.setString(2, candidate.releaseId); it.setString(3, candidate.releaseGroupId)
            val isrcs = connection.createArrayOf("text", candidate.isrcs.toTypedArray())
            it.setArray(4, isrcs); it.setArray(5, isrcs); it.setDouble(6, score.score); it.setString(7, score.method)
            it.setString(8, evidenceJson(score.evidence)); it.setBoolean(9, manual); it.setString(10, track.id); it.executeUpdate()
        }
        insertSource(connection, "TRACK", track.id, "recordingMbid", "MUSICBRAINZ", candidate.id,
            "https://musicbrainz.org/recording/${candidate.id}", score.score, "CC0 core data; supplementary data CC BY-NC-SA 3.0", null, true)
    }

    fun updateTrackMetadata(trackId: String, fields: TrackEnrichment): Unit = dataSource.connection.use { connection ->
        connection.prepareStatement("""UPDATE metadata_track_details SET release_track_mbid=CASE WHEN manual_lock THEN release_track_mbid ELSE coalesce(?, release_track_mbid) END,
            recording_mbid=CASE WHEN manual_lock THEN recording_mbid ELSE coalesce(?, recording_mbid) END,
            release_mbid=CASE WHEN manual_lock THEN release_mbid ELSE coalesce(?, release_mbid) END,
            release_group_mbid=CASE WHEN manual_lock THEN release_group_mbid ELSE coalesce(?, release_group_mbid) END,
            isrcs=CASE WHEN manual_lock OR cardinality(?::text[])=0 THEN isrcs ELSE ?::text[] END, release_date=coalesce(?, release_date),
            original_release_date=coalesce(?, original_release_date), composers=CASE WHEN cardinality(?::text[])=0 THEN composers ELSE ?::text[] END,
            genres=CASE WHEN cardinality(?::text[])=0 THEN genres ELSE ?::text[] END,
            work_mbids=CASE WHEN cardinality(?::text[])=0 THEN work_mbids ELSE ?::text[] END, enriched_at=now(), updated_at=now()
            WHERE track_id=?""").use {
            it.setString(1, fields.releaseTrackMbid); it.setString(2, fields.recordingMbid); it.setString(3, fields.releaseMbid); it.setString(4, fields.releaseGroupMbid)
            val isrcs = connection.createArrayOf("text", fields.isrcs.toTypedArray()); it.setArray(5, isrcs); it.setArray(6, isrcs)
            it.setString(7, fields.releaseDate); it.setString(8, fields.originalReleaseDate)
            val composers = connection.createArrayOf("text", fields.composers.toTypedArray()); it.setArray(9, composers); it.setArray(10, composers)
            val genres = connection.createArrayOf("text", fields.genres.toTypedArray()); it.setArray(11, genres); it.setArray(12, genres)
            val works = connection.createArrayOf("text", fields.workMbids.mapNotNull(MetadataNormalizer::validMbid).toTypedArray()); it.setArray(13, works); it.setArray(14, works)
            it.setString(15, trackId); it.executeUpdate()
        }
    }

    fun updateArtist(mbid: String, fields: ArtistEnrichment) {
        dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val localId = fields.localIdentityKey?.let { key -> artistIdForKey(connection, key) }
            val externalId = artistIdForMbid(connection, mbid)
            if (localId != null && externalId != null && localId != externalId) {
                connection.prepareStatement("UPDATE metadata_artists SET match_status='NEEDS_REVIEW',updated_at=now() WHERE id=? AND NOT manual_lock").use {
                    it.setObject(1, localId); it.executeUpdate()
                }
                connection.commit(); return@use
            }
            val id = localId ?: externalId
            if (id == null) { connection.commit(); return@use }
            connection.prepareStatement("""UPDATE metadata_artists SET sort_name=coalesce(?,sort_name), artist_type=coalesce(?,artist_type), country=coalesce(?,country), area=coalesce(?,area),
                begin_date=coalesce(?,begin_date), end_date=coalesce(?,end_date), description=coalesce(?,description), website=coalesce(?,website), wikidata_id=coalesce(?,wikidata_id),
                aliases=CASE WHEN cardinality(?::text[])=0 THEN aliases ELSE ?::text[] END, genres=CASE WHEN cardinality(?::text[])=0 THEN genres ELSE ?::text[] END,
                musicbrainz_id=coalesce(musicbrainz_id,?), match_status='MATCHED', enriched_at=now(), updated_at=now()
                WHERE id=? AND NOT manual_lock""").use {
                it.setString(1, fields.sortName); it.setString(2, fields.artistType); it.setString(3, fields.country); it.setString(4, fields.area)
                it.setString(5, fields.beginDate); it.setString(6, fields.endDate); it.setString(7, fields.description); it.setString(8, fields.website); it.setString(9, fields.wikidataId)
                val aliases = connection.createArrayOf("text", fields.aliases.toTypedArray()); it.setArray(10, aliases); it.setArray(11, aliases)
                val genres = connection.createArrayOf("text", fields.genres.toTypedArray()); it.setArray(12, genres); it.setArray(13, genres)
                it.setString(14, mbid); it.setObject(15, id); it.executeUpdate()
            }
            if (fields.members.isNotEmpty()) connection.prepareStatement("UPDATE metadata_artists SET members=?,updated_at=now() WHERE id=? AND NOT manual_lock").use {
                it.setArray(1, connection.createArrayOf("text", fields.members.distinctBy(MetadataNormalizer::key).toTypedArray()))
                it.setObject(2, id); it.executeUpdate()
            }
            insertSource(connection, "ARTIST", id.toString(), "profile", "MUSICBRAINZ", mbid, "https://musicbrainz.org/artist/$mbid", 1.0, "CC0 core data; supplementary data CC BY-NC-SA 3.0", null, true)
            if (fields.wikidataId != null) insertSource(connection, "ARTIST", id.toString(), "wikidataId", "WIKIDATA", fields.wikidataId, "https://www.wikidata.org/wiki/${fields.wikidataId}", 1.0, "CC0", null, true)
            connection.commit()
        } catch (failure: Throwable) { runCatching { connection.rollback() }; throw failure }
        finally { connection.autoCommit = true }
        }
    }

    fun updateAlbum(releaseMbid: String, fields: AlbumEnrichment) = dataSource.connection.use { connection ->
        val localId = fields.identityKey?.let { albumIdForIdentity(connection, it) }
        val externalId = albumIdForRelease(connection, releaseMbid)
        if (localId != null && externalId != null && localId != externalId) {
            connection.prepareStatement("UPDATE metadata_albums SET match_status='NEEDS_REVIEW',updated_at=now() WHERE id=? AND NOT manual_lock").use {
                it.setObject(1, localId); it.executeUpdate()
            }
            return@use
        }
        val targetId = localId ?: externalId ?: return@use
        connection.prepareStatement("""UPDATE metadata_albums SET release_group_mbid=coalesce(?,release_group_mbid), release_type=coalesce(?,release_type), artist_credit=coalesce(?,artist_credit),
            secondary_types=CASE WHEN cardinality(?::text[])=0 THEN secondary_types ELSE ?::text[] END, release_date=coalesce(?,release_date), original_release_date=coalesce(?,original_release_date),
            country=coalesce(?,country), labels=CASE WHEN ?::jsonb='[]'::jsonb THEN labels ELSE ?::jsonb END, barcode=coalesce(?,barcode), catalog_number=coalesce(?,catalog_number),
            genres=CASE WHEN cardinality(?::text[])=0 THEN genres ELSE ?::text[] END, description=coalesce(?,description), media_count=coalesce(?,media_count), official_track_count=coalesce(?,official_track_count),
            release_mbid=coalesce(release_mbid,?), match_status='MATCHED', enriched_at=now(), updated_at=now()
            WHERE id=? AND NOT manual_lock""").use {
            it.setString(1, fields.releaseGroupMbid); it.setString(2, fields.releaseType); it.setString(3, fields.artistCredit)
            val secondary = connection.createArrayOf("text", fields.secondaryTypes.toTypedArray()); it.setArray(4, secondary); it.setArray(5, secondary)
            it.setString(6, fields.releaseDate); it.setString(7, fields.originalReleaseDate); it.setString(8, fields.country)
            val labels = json.encodeToString(fields.labels); it.setString(9, labels); it.setString(10, labels)
            it.setString(11, fields.barcode); it.setString(12, fields.catalogNumber)
            val genres = connection.createArrayOf("text", fields.genres.toTypedArray()); it.setArray(13, genres); it.setArray(14, genres)
            it.setString(15, fields.description); it.setObject(16, fields.mediaCount); it.setObject(17, fields.officialTrackCount)
            it.setString(18, releaseMbid); it.setObject(19, targetId)
            it.executeUpdate()
        }
        val id = albumIdForRelease(connection, releaseMbid)
        if (id != null) insertSource(connection, "ALBUM", id.toString(), "release", "MUSICBRAINZ", releaseMbid,
            "https://musicbrainz.org/release/$releaseMbid", 1.0, "CC0 core data; supplementary data CC BY-NC-SA 3.0", null, true)
    }

    fun saveReleaseTracks(albumId: UUID, entries: List<ReleaseTrackMetadata>) = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            connection.prepareStatement("DELETE FROM metadata_release_tracks WHERE album_id=?").use { it.setObject(1, albumId); it.executeUpdate() }
            val insert = connection.prepareStatement("""INSERT INTO metadata_release_tracks(id,album_id,medium_number,track_number,position,title,duration_ms,
                recording_mbid,release_track_mbid,artist_credit,local_track_id) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(album_id,position) DO UPDATE SET medium_number=EXCLUDED.medium_number,track_number=EXCLUDED.track_number,title=EXCLUDED.title,
                duration_ms=EXCLUDED.duration_ms,recording_mbid=EXCLUDED.recording_mbid,release_track_mbid=EXCLUDED.release_track_mbid,
                artist_credit=EXCLUDED.artist_credit,local_track_id=EXCLUDED.local_track_id""")
            insert.use { statement ->
                entries.forEachIndexed { index, entry ->
                    val localTracks = catalog.search(entry.title, 100, 0)
                val local = localTracks.firstOrNull { track ->
                    (entry.recordingMbid != null && track.localMetadata.recordingMbid == entry.recordingMbid) ||
                        (entry.trackMbid != null && track.localMetadata.releaseTrackMbid == entry.trackMbid)
                } ?: localTracks.filter { MetadataMatchScorer.similarity(it.title, entry.title) >= 0.995 }
                    .filter { track -> track.artist == null || entry.artistCredit == null || MetadataMatchScorer.similarity(track.artist, entry.artistCredit) >= 0.90 }
                    .filter { track -> track.durationMs == null || entry.durationMs == null || kotlin.math.abs(track.durationMs - entry.durationMs) <= 1500 }
                    .singleOrNull()
                val stableKey = "release-track:$albumId:${entry.trackMbid ?: "${entry.mediumNumber}:${entry.position}"}"
                statement.setObject(1, stableId(stableKey)); statement.setObject(2, albumId); statement.setObject(3, entry.mediumNumber)
                statement.setObject(4, entry.trackNumber); statement.setInt(5, index + 1); statement.setString(6, entry.title.take(512))
                statement.setObject(7, entry.durationMs); statement.setString(8, entry.recordingMbid); statement.setString(9, entry.trackMbid)
                statement.setString(10, entry.artistCredit); statement.setString(11, local?.id); statement.addBatch()
                }
                statement.executeBatch()
            }
            connection.commit()
        } catch (failure: Throwable) { runCatching { connection.rollback() }; throw failure }
        finally { connection.autoCommit = true }
    }

    fun saveArtwork(artwork: ArtworkRecord): UUID = dataSource.connection.use { connection ->
        val id = stableId("artwork:${artwork.entityType}:${artwork.entityId}:${artwork.artworkType}:${artwork.provider}:${artwork.externalId.orEmpty()}")
        connection.prepareStatement("""INSERT INTO metadata_artwork(id, entity_type, entity_id, artwork_type, provider, external_id, source_url, image_url,
            cache_path, mime_type, width, height, sha256, creator, attribution, license, license_url, storage_allowed, is_primary, expires_at,
            palette_id, fallback_title, fallback_subtitle, template_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(entity_type, entity_id, artwork_type, provider, external_id) DO UPDATE SET
            revision=metadata_artwork.revision + CASE WHEN
                metadata_artwork.source_url IS DISTINCT FROM EXCLUDED.source_url OR metadata_artwork.image_url IS DISTINCT FROM EXCLUDED.image_url OR
                metadata_artwork.cache_path IS DISTINCT FROM EXCLUDED.cache_path OR metadata_artwork.mime_type IS DISTINCT FROM EXCLUDED.mime_type OR
                metadata_artwork.width IS DISTINCT FROM EXCLUDED.width OR metadata_artwork.height IS DISTINCT FROM EXCLUDED.height OR
                metadata_artwork.sha256 IS DISTINCT FROM EXCLUDED.sha256 OR metadata_artwork.fallback_title IS DISTINCT FROM EXCLUDED.fallback_title OR
                metadata_artwork.fallback_subtitle IS DISTINCT FROM EXCLUDED.fallback_subtitle OR metadata_artwork.template_id IS DISTINCT FROM EXCLUDED.template_id OR
                metadata_artwork.is_primary IS DISTINCT FROM EXCLUDED.is_primary THEN 1 ELSE 0 END,
            source_url=EXCLUDED.source_url, image_url=EXCLUDED.image_url, cache_path=coalesce(EXCLUDED.cache_path, metadata_artwork.cache_path), mime_type=coalesce(EXCLUDED.mime_type, metadata_artwork.mime_type),
            width=coalesce(EXCLUDED.width, metadata_artwork.width), height=coalesce(EXCLUDED.height, metadata_artwork.height), sha256=coalesce(EXCLUDED.sha256, metadata_artwork.sha256),
            creator=coalesce(EXCLUDED.creator, metadata_artwork.creator), attribution=coalesce(EXCLUDED.attribution, metadata_artwork.attribution), license=coalesce(EXCLUDED.license, metadata_artwork.license),
            license_url=coalesce(EXCLUDED.license_url, metadata_artwork.license_url), storage_allowed=EXCLUDED.storage_allowed, is_primary=EXCLUDED.is_primary,
            palette_id=coalesce(EXCLUDED.palette_id, metadata_artwork.palette_id), fallback_title=coalesce(EXCLUDED.fallback_title, metadata_artwork.fallback_title),
            fallback_subtitle=coalesce(EXCLUDED.fallback_subtitle, metadata_artwork.fallback_subtitle), template_id=coalesce(EXCLUDED.template_id, metadata_artwork.template_id),
            fetched_at=now(), expires_at=EXCLUDED.expires_at""").use {
            it.setObject(1, id); it.setString(2, artwork.entityType); it.setString(3, artwork.entityId); it.setString(4, artwork.artworkType); it.setString(5, artwork.provider)
            it.setString(6, artwork.externalId); it.setString(7, artwork.sourceUrl); it.setString(8, artwork.imageUrl); it.setString(9, artwork.cachePath); it.setString(10, artwork.mimeType)
            it.setObject(11, artwork.width); it.setObject(12, artwork.height); it.setString(13, artwork.sha256); it.setString(14, artwork.creator); it.setString(15, artwork.attribution)
            it.setString(16, artwork.license); it.setString(17, artwork.licenseUrl); it.setBoolean(18, artwork.storageAllowed); it.setBoolean(19, artwork.primary)
            it.setObject(20, artwork.expiresAt?.let(java.sql.Timestamp::from)); it.setString(21, artwork.paletteId ?: ArtworkPalettes.forEntity(artwork.entityType, artwork.entityId).id)
            it.setString(22, artwork.fallbackTitle); it.setString(23, artwork.fallbackSubtitle); it.setString(24, artwork.templateId); it.executeUpdate()
        }
        id
    }

    fun saveSource(source: SourceRecord) = dataSource.connection.use { connection -> insertSource(connection, source.entityType, source.entityId, source.field, source.provider, source.externalId, source.url, source.confidence, source.license, source.attribution, source.storageAllowed, source.verified) }

    private fun insertSource(connection: Connection, entityType: String, entityId: String, field: String, provider: String, externalId: String?, url: String?, confidence: Double?, license: String?, attribution: String?, storageAllowed: Boolean?, verified: Boolean = false) {
        connection.prepareStatement("""INSERT INTO metadata_sources(entity_type, entity_id, field_name, provider, external_id, source_url, confidence, license, attribution, storage_allowed, verified)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(entity_type, entity_id, field_name, provider, external_id) DO UPDATE SET source_url=EXCLUDED.source_url,
            confidence=EXCLUDED.confidence, license=EXCLUDED.license, attribution=EXCLUDED.attribution, storage_allowed=EXCLUDED.storage_allowed, verified=EXCLUDED.verified, fetched_at=now()""").use {
            it.setString(1, entityType); it.setString(2, entityId); it.setString(3, field); it.setString(4, provider); it.setString(5, externalId); it.setString(6, url)
            it.setObject(7, confidence); it.setString(8, license); it.setString(9, attribution); it.setObject(10, storageAllowed); it.setBoolean(11, verified); it.executeUpdate()
        }
    }

    private fun albumSummary(connection: Connection, id: UUID): AlbumSummaryDto =
        albumSummaries(connection, listOf(id)).single()

    private fun albumSummaries(connection: Connection, albumIds: Collection<UUID>): List<AlbumSummaryDto> {
        val ids = albumIds.distinct()
        if (ids.isEmpty()) return emptyList()
        val values = connection.createArrayOf("uuid", ids.toTypedArray())
        val base = try {
            connection.prepareStatement("""SELECT a.id,a.title,a.primary_artist_id,ar.name AS artist_name,a.release_type,a.release_date,
                a.release_mbid,a.release_group_mbid,a.official_track_count,a.match_status,
                (SELECT count(*)::int FROM metadata_album_tracks x JOIN tracks t ON t.id=x.track_id AND t.available WHERE x.album_id=a.id) AS local_count
                FROM metadata_albums a LEFT JOIN metadata_artists ar ON ar.id=a.primary_artist_id
                WHERE a.id=ANY(?::uuid[]) AND EXISTS(SELECT 1 FROM metadata_album_tracks x JOIN tracks t ON t.id=x.track_id AND t.available WHERE x.album_id=a.id)
                ORDER BY coalesce(a.release_date,'' ) DESC,lower(a.title),a.id""").use { statement ->
                statement.setArray(1, values)
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(AlbumSummaryDto(
                        id=rows.getObject("id", UUID::class.java).toString(), title=rows.getString("title"),
                        artistId=rows.getObject("primary_artist_id", UUID::class.java)?.toString(), artistName=rows.getString("artist_name"),
                        releaseType=rows.getString("release_type"), releaseDate=rows.getString("release_date"), year=MetadataNormalizer.year(rows.getString("release_date")),
                        musicbrainzReleaseId=rows.getString("release_mbid"), musicbrainzReleaseGroupId=rows.getString("release_group_mbid"),
                        localTrackCount=rows.getInt("local_count"), officialTrackCount=rows.getObject("official_track_count")?.let { rows.getInt("official_track_count") },
                        metadataStatus=rows.getString("match_status"),
                    ))
                } }
            }
        } finally { values.free() }
        val artworks = albumArtworkDescriptors(connection, base.map { UUID.fromString(it.id) })
        return base.map { it.copy(artwork=artworks[it.id]) }
    }

    private fun ResultSet.artistSummary(): ArtistSummaryDto {
        val id = getObject("id", UUID::class.java)
        return ArtistSummaryDto(id.toString(), getString("name"), getString("sort_name"), getString("artist_type"),
            getString("musicbrainz_id"), getString("wikidata_id"), null, getInt("albums"), getInt("tracks"), getString("match_status"))
    }

    private fun ResultSet.artistDetailsBase(): ArtistDetailsDto {
        val id = getObject("id", UUID::class.java)
        val art: ArtworkDto? = null
        val links = buildList {
            getString("musicbrainz_id")?.let { add(ExternalLinkDto("MUSICBRAINZ", "https://musicbrainz.org/artist/$it")) }
            getString("wikidata_id")?.let { add(ExternalLinkDto("WIKIDATA", "https://www.wikidata.org/wiki/$it")) }
            getString("website")?.let { add(ExternalLinkDto("OFFICIAL", it)) }
        }
        val updated = getTimestamp("updated_at")?.toInstant()?.toString() ?: Instant.EPOCH.toString()
        return ArtistDetailsDto(id.toString(), getString("name"), getString("sort_name"), strings("aliases"), strings("members"), getString("artist_type"),
            getString("country"), getString("area"), getString("begin_date"), getString("end_date"),
            MetadataNormalizer.plainText(getString("description")), strings("genres"), getString("website"), getString("musicbrainz_id"), getString("wikidata_id"), links, art,
            emptyList(), getInt("local_track_count"), getString("match_status"), updated)
    }

    private fun artworkForRow(rows: ResultSet): ArtworkDto? = rows.getString("cover_track_id")?.let(::localArtwork)

    private fun ResultSet.albumDetailsBase(): AlbumDetailsDto {
        val id = getObject("id", UUID::class.java)
        val date = getString("release_date")
        return AlbumDetailsDto(id.toString(), getString("title"), getObject("primary_artist_id", UUID::class.java)?.toString(), getString("artist_name"), getString("artist_credit"),
            emptyList(), getString("release_type"), strings("secondary_types"), date, getString("original_release_date"), getString("country"), jsonStrings("labels"),
            getString("barcode"), getString("catalog_number"), strings("genres"), MetadataNormalizer.plainText(getString("description")), getString("release_mbid"),
            getString("release_group_mbid"), artworkForRow(this), null, getObject("media_count")?.let { getInt("media_count") },
            getObject("official_track_count")?.let { getInt("official_track_count") }, getInt("local_track_count"), getLong("local_duration_ms"), emptyList(), emptyList(), getString("match_status"),
            getTimestamp("updated_at")?.toInstant()?.toString() ?: Instant.EPOCH.toString())
    }

    private fun ResultSet.trackDetails(connection: Connection, includeArtwork: Boolean = true): TrackDetailsDto {
        val id = getString("id")
        val local = runCatching { json.decodeFromString(LocalTrackMetadata.serializer(), getString("local_metadata")) }.getOrDefault(LocalTrackMetadata())
        val available = getBoolean("available")
        val artist = getString("artist") ?: getString("resolved_artist")
        val album = getString("resolved_album") ?: getString("album")
        val hasArtwork = getBoolean("cover_available")
        val albumId = getObject("artwork_album_id", UUID::class.java)
        val artwork = if (includeArtwork) loadArtworkCandidates(connection, mapOf(id to trackArtworkRefs(connection, id, albumId, hasArtwork && available)), "TRACK")[id] else null
        return TrackDetailsDto(id, getString("title"), artist, album, getString("album_artist"),
            (strings("genres") + listOfNotNull(getString("genre"))).distinctBy(MetadataNormalizer::key),
            if (getString("composers") == null) local.composer else strings("composers"), getString("release_date") ?: local.releaseDate,
            getString("original_release_date") ?: local.originalReleaseDate, getObject("track_number")?.let { getInt("track_number") },
            getObject("total_tracks")?.let { getInt("total_tracks") }, getObject("disc_number")?.let { getInt("disc_number") },
            getObject("total_discs")?.let { getInt("total_discs") }, getObject("duration_ms")?.let { getLong("duration_ms") },
            getObject("reference_duration_ms")?.let { getLong("reference_duration_ms") }, getString("extension").uppercase(), getString("codec") ?: local.codec,
            getObject("bitrate")?.let { getInt("bitrate") } ?: local.bitrate, getObject("sample_rate")?.let { getInt("sample_rate") } ?: local.sampleRate,
            getObject("bit_depth")?.let { getInt("bit_depth") } ?: local.bitDepth, getObject("channels")?.let { getInt("channels") } ?: local.channels,
            getString("replaygain_track_gain") ?: local.replaygainTrackGain, getString("replaygain_track_peak") ?: local.replaygainTrackPeak,
            getString("release_track_mbid") ?: local.releaseTrackMbid, getString("recording_mbid") ?: local.recordingMbid,
            getString("release_mbid") ?: local.releaseMbid, getString("release_group_mbid") ?: local.releaseGroupMbid,
            arrayStrings("work_mbids").ifEmpty { local.workMbids }, arrayStrings("isrcs").ifEmpty { local.isrcs },
            getString("acoustid_id") ?: local.acoustidId, getBoolean("has_embedding"), available,
            artwork, getString("match_status") ?: "UNMATCHED", getObject("match_score")?.toString()?.toDoubleOrNull(), getString("match_method"),
            false, trackCredits(dataSource, id), sourcesForTrack(id))
    }

    private fun ResultSet.artwork(idColumn: String = "id"): ArtworkDto {
        val id = getObject(idColumn, UUID::class.java)
        val type = getString("entity_type")
        val entityId = getString("entity_id")
        val provider = getString("provider")
        val artworkType = getString("artwork_type")
        val generated = provider.equals("LATENTJAM_FALLBACK", ignoreCase = true)
        val revision = getLong("revision").coerceAtLeast(1)
        val paletteId = getString("palette_id") ?: ArtworkPalettes.forEntity(type, entityId).id
        val palette = ArtworkPalettes.get(paletteId)
        val title = getString("fallback_title")
        val templateId = getString("template_id")
        val fallback = if (generated && !title.isNullOrBlank() && palette != null) ArtworkFallbackDto(
            title = title,
            subtitle = getString("fallback_subtitle"),
            templateId = templateId ?: if (type == "ARTIST") "artist-monogram-v4" else "release-cover-v4",
            paletteId = palette.id,
            palette = palette,
            monogram = if (type == "ARTIST") ArtworkPalettes.initials(title) else null,
        ) else null
        return ArtworkDto(
            id = id.toString(), url = "/api/artwork/$id?rev=$revision", type = artworkType, provider = provider,
            sourceUrl = getString("source_url"), creator = getString("creator"), attribution = getString("attribution"),
            license = getString("license"), licenseUrl = getString("license_url"), mimeType = getString("mime_type"),
            width = getObject("width")?.let { getInt("width") }, height = getObject("height")?.let { getInt("height") },
            storageAllowed = getBoolean("storage_allowed"), selectedManually = getBoolean("manual_lock"),
            entityType = type, entityId = entityId,
            representationType = artworkRepresentation(type, artworkType, generated, inherited = false),
            state = if (generated) "GENERATED" else "REAL", generated = generated,
            sourceEntityType = type, sourceEntityId = entityId, paletteId = paletteId, palette = palette,
            templateId = templateId, artworkRevision = revision, fallback = fallback,
        )
    }

    private fun localArtwork(trackId: String): ArtworkDto {
        val palette = ArtworkPalettes.forEntity("TRACK", trackId)
        return ArtworkDto(
            id = "local:$trackId", url = "/api/tracks/$trackId/cover", type = "COVER", provider = "LOCAL",
            storageAllowed = true, mimeType = "image/jpeg", entityType = "TRACK", entityId = trackId,
            representationType = "TRACK_COVER", state = "REAL", sourceEntityType = "TRACK", sourceEntityId = trackId,
            paletteId = palette.id, palette = palette,
        )
    }

    private fun artworkRepresentation(entityType: String?, artworkType: String?, generated: Boolean, inherited: Boolean): String = when {
        generated && entityType == "ARTIST" -> "GENERATED_ARTIST"
        generated -> "GENERATED_ALBUM"
        inherited -> "INHERITED_ARTWORK"
        entityType == "ARTIST" && artworkType == "PHOTO" -> "ARTIST_PHOTO"
        entityType == "ALBUM" -> "ALBUM_COVER"
        else -> "TRACK_COVER"
    }

    private fun albumCredits(connection: Connection, albumId: UUID): List<ArtistCreditDto> = connection.prepareStatement("""SELECT a.id, a.name FROM metadata_album_tracks at JOIN tracks t ON t.id=at.track_id AND t.available JOIN metadata_track_artists ta ON ta.track_id=at.track_id AND ta.role='ARTIST'
        JOIN metadata_artists a ON a.id=ta.artist_id WHERE at.album_id=? GROUP BY a.id,a.name ORDER BY min(ta.position),lower(a.name) LIMIT 50""").use {
        it.setObject(1, albumId); it.executeQuery().use { rows -> buildList { var i=0; while (rows.next()) add(ArtistCreditDto(rows.getObject(1, UUID::class.java).toString(), rows.getString(2), position=i++)) } }
    }

    private fun trackCredits(dataSource: DataSource, trackId: String): List<ArtistCreditDto> = dataSource.connection.use { connection ->
        connection.prepareStatement("""SELECT a.id,a.name,ta.role,ta.position,ta.credit FROM metadata_track_artists ta
            JOIN metadata_artists a ON a.id=ta.artist_id WHERE ta.track_id=? ORDER BY ta.position,ta.role LIMIT 50""").use {
            it.setString(1, trackId); it.executeQuery().use { rows -> buildList {
                while (rows.next()) add(ArtistCreditDto(rows.getObject(1, UUID::class.java).toString(), rows.getString(5), rows.getString(3), rows.getInt(4)))
            } }
        }
    }

    private fun officialTracks(connection: Connection, albumId: UUID): List<AlbumTrackEntryDto> = connection.prepareStatement("""SELECT rt.medium_number, rt.track_number, rt.position, rt.title, rt.duration_ms,
        rt.recording_mbid, rt.release_track_mbid, rt.artist_credit, rt.local_track_id, coalesce(t.available, FALSE) AS available
        FROM metadata_release_tracks rt LEFT JOIN tracks t ON t.id=rt.local_track_id WHERE rt.album_id=? ORDER BY rt.position LIMIT 1000""").use {
        it.setObject(1, albumId)
        it.executeQuery().use { rows -> buildList { while (rows.next()) add(AlbumTrackEntryDto(
            rows.getObject(1)?.let { rows.getInt(1) }, rows.getObject(2)?.let { rows.getInt(2) }, rows.getInt(3), rows.getString(4),
            rows.getObject(5)?.let { rows.getLong(5) }, rows.getString(6), rows.getString(7), rows.getString(8), rows.getString(9), rows.getBoolean(10),
        )) } }
    }

    private fun sourcesForTrack(trackId: String): List<MetadataSourceDto> = dataSource.connection.use { sources(it, "TRACK", trackId) }

    private fun ResultSet.strings(column: String): List<String> = runCatching { getArray(column)?.array?.let { arr -> (arr as Array<*>).mapNotNull { it?.toString() } }.orEmpty() }.getOrDefault(emptyList())
    private fun ResultSet.arrayStrings(column: String): List<String> = strings(column)
    private fun ResultSet.jsonStrings(column: String): List<String> = runCatching { json.parseToJsonElement(getString(column)).let { e -> (e as? kotlinx.serialization.json.JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList() } }.getOrDefault(emptyList())
    private fun ResultSet.candidate(): MetadataMatchCandidateDto = MetadataMatchCandidateDto(getObject("id", UUID::class.java).toString(), getString("track_id"), getString("provider"), getString("external_id"), getDouble("score"), getString("method"), json.parseToJsonElement(getString("evidence")).let { e -> (e as? JsonObject)?.mapValues { it.value.toString().trim('"') }.orEmpty() }, getString("state"))
    private fun ResultSet.getCandidateRow() = CandidateRow(getString(1), getDouble(2), getString(3), json.parseToJsonElement(getString(4)).let { e -> (e as? JsonObject)?.mapValues { it.value.toString().trim('"') }.orEmpty() }, getString(5))

    private fun albumIdForRelease(connection: Connection, mbid: String): UUID? = connection.prepareStatement("SELECT id FROM metadata_albums WHERE release_mbid=?").use { it.setString(1, mbid); it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null } }
    private fun albumIdForIdentity(connection: Connection, key: String): UUID? = connection.prepareStatement("SELECT id FROM metadata_albums WHERE identity_key=?").use { it.setString(1, key); it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null } }
    private fun artistIdForMbid(connection: Connection, mbid: String): UUID? = connection.prepareStatement("SELECT id FROM metadata_artists WHERE musicbrainz_id=?").use { it.setString(1, mbid); it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null } }
    private fun artistIdForKey(connection: Connection, key: String): UUID? = connection.prepareStatement("SELECT id FROM metadata_artists WHERE identity_key=?").use { it.setString(1, key); it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null } }
    private fun escapeLike(value: String) = value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun evidenceJson(evidence: Map<String, String>) = json.encodeToString(evidence)

    private data class CandidateRow(val externalId: String, val score: Double, val method: String, val evidence: Map<String, String>, val trackId: String)

    companion object {
        private const val LASTFM_CACHE_MAX_BYTES = 100_000_000L
        private const val ARTIST_ARTWORK_LATERAL = """
            LEFT JOIN LATERAL (
                SELECT choice.artwork_id, choice.local_track_id, choice.artwork_type, choice.provider, choice.source_url,
                       choice.creator, choice.attribution, choice.license, choice.license_url, choice.mime_type, choice.width,
                       choice.height, choice.storage_allowed, choice.manual_lock
                FROM (
                    SELECT w.id AS artwork_id, NULL::text AS local_track_id, w.artwork_type, w.provider, w.source_url,
                           w.creator, w.attribution, w.license, w.license_url, w.mime_type, w.width, w.height,
                           w.storage_allowed, w.manual_lock, w.is_primary, w.fetched_at,
                           CASE
                               WHEN w.entity_type='ARTIST' AND w.artwork_type='PHOTO' THEN 0
                               WHEN w.manual_lock THEN 1
                               WHEN w.provider='COVER_ART_ARCHIVE' THEN 2
                               WHEN w.provider='WIKIMEDIA_COMMONS' THEN 3
                               WHEN w.provider<>'LATENTJAM_FALLBACK' THEN 4
                               ELSE 6
                           END AS source_priority,
                           coalesce(w.width, 0)::bigint * coalesce(w.height, 0)::bigint AS pixel_area,
                           CASE WHEN w.width IS NULL OR w.height IS NULL THEN 2147483647 ELSE abs(w.width - w.height) END AS shape_delta,
                           CASE w.entity_type WHEN 'ALBUM' THEN 0 WHEN 'TRACK' THEN 1 ELSE 2 END AS entity_priority
                    FROM metadata_artwork w
                    WHERE (
                        (w.entity_type='ARTIST' AND w.entity_id=a.id::text AND w.artwork_type IN ('PHOTO','AVATAR'))
                        OR (w.entity_type='ALBUM' AND w.artwork_type='COVER' AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                            AND EXISTS (
                                SELECT 1 FROM metadata_albums al
                                WHERE al.id=w.entity_id::uuid AND (
                                    al.primary_artist_id=a.id OR EXISTS (
                                        SELECT 1 FROM metadata_album_tracks ax
                                        JOIN tracks t ON t.id=ax.track_id AND t.available
                                        JOIN metadata_track_artists ta ON ta.track_id=t.id AND ta.artist_id=a.id
                                            AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                                        WHERE ax.album_id=al.id
                                    )
                                )
                            )
                        )
                        OR (w.entity_type='TRACK' AND w.artwork_type='COVER' AND (w.manual_lock OR w.provider<>'LATENTJAM_FALLBACK')
                            AND EXISTS (
                                SELECT 1 FROM tracks t
                                JOIN metadata_track_artists ta ON ta.track_id=t.id AND ta.artist_id=a.id
                                    AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                                WHERE t.id=w.entity_id AND t.available
                            )
                        )
                    )
                    UNION ALL
                    SELECT NULL::uuid AS artwork_id, t.id AS local_track_id, 'COVER'::text AS artwork_type, 'LOCAL'::text AS provider,
                           NULL::text AS source_url, NULL::text AS creator, NULL::text AS attribution, NULL::text AS license,
                           NULL::text AS license_url, 'image/jpeg'::text AS mime_type, NULL::integer AS width, NULL::integer AS height,
                           TRUE AS storage_allowed, FALSE AS manual_lock, TRUE AS is_primary, t.updated_at AS fetched_at,
                           5 AS source_priority, 0::bigint AS pixel_area, 2147483647 AS shape_delta, 2 AS entity_priority
                    FROM tracks t
                    WHERE t.available AND t.cover_available AND EXISTS (
                        SELECT 1 FROM metadata_track_artists ta WHERE ta.track_id=t.id AND ta.artist_id=a.id
                            AND ta.role IN ('ARTIST','ALBUM_ARTIST')
                    )
                ) choice
                ORDER BY choice.source_priority, choice.manual_lock DESC, choice.is_primary DESC, choice.pixel_area DESC,
                         choice.shape_delta, choice.entity_priority, choice.fetched_at DESC, choice.artwork_id NULLS LAST,
                         choice.local_track_id
                LIMIT 1
            ) artwork ON TRUE
        """
    }
}

internal data class TrackEnrichment(
    val releaseTrackMbid: String? = null,
    val recordingMbid: String? = null,
    val releaseMbid: String? = null,
    val releaseGroupMbid: String? = null,
    val isrcs: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val composers: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val workMbids: List<String> = emptyList(),
)

internal data class ArtistEnrichment(
    val localIdentityKey: String? = null,
    val sortName: String? = null,
    val artistType: String? = null,
    val country: String? = null,
    val area: String? = null,
    val beginDate: String? = null,
    val endDate: String? = null,
    val description: String? = null,
    val website: String? = null,
    val wikidataId: String? = null,
    val aliases: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val members: List<String> = emptyList(),
)

internal data class AlbumEnrichment(
    val identityKey: String? = null,
    val releaseGroupMbid: String? = null,
    val releaseType: String? = null,
    val artistCredit: String? = null,
    val secondaryTypes: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val country: String? = null,
    val labels: List<String> = emptyList(),
    val barcode: String? = null,
    val catalogNumber: String? = null,
    val genres: List<String> = emptyList(),
    val description: String? = null,
    val mediaCount: Int? = null,
    val officialTrackCount: Int? = null,
)

internal data class ArtworkRecord(
    val entityType: String,
    val entityId: String,
    val artworkType: String,
    val provider: String,
    val externalId: String? = null,
    val sourceUrl: String? = null,
    val imageUrl: String? = null,
    val cachePath: String? = null,
    val mimeType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val sha256: String? = null,
    val creator: String? = null,
    val attribution: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val storageAllowed: Boolean = false,
    val primary: Boolean = false,
    val expiresAt: Instant? = null,
    val paletteId: String? = null,
    val fallbackTitle: String? = null,
    val fallbackSubtitle: String? = null,
    val templateId: String? = null,
)

internal data class SourceRecord(
    val entityType: String,
    val entityId: String,
    val field: String,
    val provider: String,
    val externalId: String? = null,
    val url: String? = null,
    val confidence: Double? = null,
    val license: String? = null,
    val attribution: String? = null,
    val storageAllowed: Boolean? = null,
    val verified: Boolean = false,
)
