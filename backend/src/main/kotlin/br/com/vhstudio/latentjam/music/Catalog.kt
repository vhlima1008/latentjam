/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import br.com.vhstudio.latentjam.AppConfig
import br.com.vhstudio.latentjam.metadata.LocalTrackMetadata
import br.com.vhstudio.latentjam.metadata.MetadataNormalizer
import br.com.vhstudio.latentjam.metadata.ArtworkDto
import io.github.nikitasud.latentjam.smart.TrackDescriptor
import io.github.nikitasud.latentjam.smart.TrackId
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.sql.Connection
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@Serializable
internal data class TrackDto(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val genre: String? = null,
    val year: Int? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val durationMs: Long? = null,
    val mimeType: String,
    val coverUrl: String?,
    val audioUrl: String,
    val favorite: Boolean = false,
    val available: Boolean = true,
    val artwork: ArtworkDto? = null,
)

@Serializable
internal data class ArtistDto(val name: String, val trackCount: Int, val coverTrackId: String?)

@Serializable
internal data class AlbumDto(
    val name: String,
    val artist: String?,
    val year: Int?,
    val trackCount: Int,
    val coverTrackId: String?,
)

internal data class TrackRecord(
    val id: String,
    val relativePath: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val albumArtist: String?,
    val genre: String?,
    val year: Int?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val durationMs: Long?,
    val mimeType: String,
    val extension: String,
    val fileSize: Long,
    val modifiedMs: Long,
    val sourceRevision: String,
    val coverAvailable: Boolean,
    val localMetadata: LocalTrackMetadata = LocalTrackMetadata(),
    val localMetadataScanned: Boolean = false,
    val available: Boolean = true,
) {
    fun descriptor(root: Path): TrackDescriptor = TrackDescriptor(
        id = TrackId(id),
        title = title,
        artist = artist,
        album = album,
        genre = genre,
        durationMs = durationMs,
        audioUri = root.resolve(relativePath).normalize().toAbsolutePath().toString(),
        artworkUri = null,
        year = year,
        sourceRevision = sourceRevision,
        sizeBytes = fileSize,
        fileName = relativePath.substringAfterLast('/'),
        trackNumber = trackNumber,
        discNumber = discNumber,
        albumArtist = albumArtist,
    )

    fun dto(favorite: Boolean = false, artworkFallbackUrl: String? = null): TrackDto = TrackDto(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        genre = genre,
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        durationMs = durationMs,
        mimeType = mimeType,
        coverUrl = if (coverAvailable) "/api/tracks/$id/cover" else artworkFallbackUrl,
        audioUrl = "/api/tracks/$id/audio",
        favorite = favorite,
        available = available,
    )
}

internal data class LibraryScanReport(val discovered: Int, val changed: Int, val unreadable: Int)

internal class CatalogRepository(private val dataSource: DataSource) {
    private val metadataJson = Json { ignoreUnknownKeys = true; explicitNulls = false }
    fun allAvailable(): List<TrackRecord> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM tracks WHERE available ORDER BY lower(title), id").use { statement ->
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    fun recentlyAdded(limit: Int = 12): List<TrackRecord> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM tracks WHERE available AND catalogued_at IS NOT NULL ORDER BY catalogued_at DESC, lower(title), id LIMIT ?").use { statement ->
            statement.setInt(1, limit.coerceIn(1, 100))
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    fun findTrack(id: String, availableOnly: Boolean = true): TrackRecord? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM tracks WHERE id = ? AND (? = FALSE OR available = TRUE)").use { statement ->
            statement.setString(1, id)
            statement.setBoolean(2, availableOnly)
            statement.executeQuery().use { rows -> if (rows.next()) rows.track() else null }
        }
    }

    fun search(query: String?, limit: Int = 200, offset: Int = 0): List<TrackRecord> = dataSource.connection.use { connection ->
        val pattern = query?.trim()?.take(200)?.takeIf(String::isNotEmpty)?.let(::likePattern)
        val sql = if (pattern == null) {
            "SELECT * FROM tracks WHERE available ORDER BY lower(title), id LIMIT ? OFFSET ?"
        } else {
            "SELECT * FROM tracks WHERE available AND (lower(title) LIKE ? ESCAPE '\\' OR lower(coalesce(artist,'')) LIKE ? ESCAPE '\\' OR lower(coalesce(album,'')) LIKE ? ESCAPE '\\') ORDER BY lower(title), id LIMIT ? OFFSET ?"
        }
        connection.prepareStatement(sql).use { statement ->
            if (pattern == null) {
                statement.setInt(1, limit.coerceIn(1, 1000))
                statement.setInt(2, offset.coerceAtLeast(0))
            } else {
                statement.setString(1, pattern)
                statement.setString(2, pattern)
                statement.setString(3, pattern)
                statement.setInt(4, limit.coerceIn(1, 1000))
                statement.setInt(5, offset.coerceAtLeast(0))
            }
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    fun byIds(ids: Collection<String>): List<TrackRecord> {
        val requested = ids.asSequence().map(String::trim).filter(String::isNotEmpty).distinct().toList()
        require(requested.size <= 500) { "Too many track IDs" }
        if (requested.isEmpty()) return emptyList()
        return dataSource.connection.use { connection ->
            val values = connection.createArrayOf("text", requested.toTypedArray())
            try {
                connection.prepareStatement("SELECT * FROM tracks WHERE id = ANY (?) ORDER BY lower(title), id").use { statement ->
                    statement.setArray(1, values)
                    statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
                }
            } finally { values.free() }
        }
    }

    fun favorites(userId: java.util.UUID, limit: Int = 500, offset: Int = 0): List<TrackRecord> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT t.* FROM tracks t JOIN favorites f ON f.track_id = t.id WHERE f.user_id = ? AND t.available ORDER BY f.created_at DESC, lower(t.title) LIMIT ? OFFSET ?",
        ).use {
            it.setObject(1, userId)
            it.setInt(2, limit.coerceIn(1, 1000))
            it.setInt(3, offset.coerceAtLeast(0))
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    fun byRelativePaths(paths: Collection<String>): Map<String, TrackRecord> {
        if (paths.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, TrackRecord>()
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT * FROM tracks WHERE relative_path = ?").use { statement ->
                paths.forEach { path ->
                    statement.setString(1, path)
                    statement.executeQuery().use { rows -> if (rows.next()) result[path] = rows.track() }
                }
            }
        }
        return result
    }

    fun reconcile(records: List<TrackRecord>) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { it.executeUpdate("UPDATE tracks SET available = FALSE WHERE available = TRUE") }
                connection.prepareStatement(
                    """INSERT INTO tracks(id, relative_path, title, artist, album, album_artist, genre, year, track_number,
                       disc_number, duration_ms, mime_type, extension, file_size, modified_ms, source_revision, cover_available,
                       local_metadata, local_metadata_scanned, available, updated_at, catalogued_at)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, TRUE, now(), now())
                       ON CONFLICT(id) DO UPDATE SET relative_path = EXCLUDED.relative_path, title = EXCLUDED.title,
                       artist = EXCLUDED.artist, album = EXCLUDED.album, album_artist = EXCLUDED.album_artist,
                       genre = EXCLUDED.genre, year = EXCLUDED.year, track_number = EXCLUDED.track_number,
                       disc_number = EXCLUDED.disc_number, duration_ms = EXCLUDED.duration_ms, mime_type = EXCLUDED.mime_type,
                       extension = EXCLUDED.extension, file_size = EXCLUDED.file_size, modified_ms = EXCLUDED.modified_ms,
                       source_revision = EXCLUDED.source_revision, cover_available = EXCLUDED.cover_available,
                       local_metadata = EXCLUDED.local_metadata, local_metadata_scanned = EXCLUDED.local_metadata_scanned,
                       available = TRUE, updated_at = now()""",
                ).use { statement ->
                    records.forEach { track ->
                        statement.setString(1, track.id)
                        statement.setString(2, track.relativePath)
                        statement.setString(3, track.title)
                        statement.setString(4, track.artist)
                        statement.setString(5, track.album)
                        statement.setString(6, track.albumArtist)
                        statement.setString(7, track.genre)
                        statement.setObject(8, track.year)
                        statement.setObject(9, track.trackNumber)
                        statement.setObject(10, track.discNumber)
                        statement.setObject(11, track.durationMs)
                        statement.setString(12, track.mimeType)
                        statement.setString(13, track.extension)
                        statement.setLong(14, track.fileSize)
                        statement.setLong(15, track.modifiedMs)
                        statement.setString(16, track.sourceRevision)
                        statement.setBoolean(17, track.coverAvailable)
                        statement.setString(18, metadataJson.encodeToString(LocalTrackMetadata.serializer(), track.localMetadata))
                        statement.setBoolean(19, track.localMetadataScanned)
                        statement.addBatch()
                    }
                    statement.executeBatch()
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

    fun artists(limit: Int? = null, offset: Int = 0): List<ArtistDto> = dataSource.connection.use { connection ->
        val query = "SELECT artist, count(*) AS tracks, (array_agg(id ORDER BY lower(title)) FILTER (WHERE cover_available))[1] AS cover_id FROM tracks WHERE available AND artist IS NOT NULL AND artist <> '' GROUP BY artist ORDER BY lower(artist)" +
            if (limit == null) "" else " LIMIT ? OFFSET ?"
        connection.prepareStatement(query).use { statement ->
            if (limit != null) {
                statement.setInt(1, limit.coerceIn(1, 100))
                statement.setInt(2, offset.coerceAtLeast(0))
            }
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(ArtistDto(rows.getString("artist"), rows.getInt("tracks"), rows.getString("cover_id")))
            } }
        }
    }

    fun albums(limit: Int? = null, offset: Int = 0): List<AlbumDto> = dataSource.connection.use { connection ->
        val query = "SELECT album, coalesce(album_artist, artist) AS display_artist, max(year) AS year, count(*) AS tracks, (array_agg(id ORDER BY lower(title)) FILTER (WHERE cover_available))[1] AS cover_id FROM tracks WHERE available AND album IS NOT NULL AND album <> '' GROUP BY album, coalesce(album_artist, artist) ORDER BY lower(album), lower(coalesce(album_artist, artist))" +
            if (limit == null) "" else " LIMIT ? OFFSET ?"
        connection.prepareStatement(query).use { statement ->
            if (limit != null) {
                statement.setInt(1, limit.coerceIn(1, 100))
                statement.setInt(2, offset.coerceAtLeast(0))
            }
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(
                    AlbumDto(rows.getString("album"), rows.getString("display_artist"), rows.getObject("year")?.let { rows.getInt("year") }, rows.getInt("tracks"), rows.getString("cover_id")),
                )
            } }
        }
    }

    fun tracksForArtist(artist: String): List<TrackRecord> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM tracks WHERE available AND (artist = ? OR album_artist = ?) ORDER BY lower(album), disc_number NULLS FIRST, track_number NULLS FIRST, lower(title)").use {
            it.setString(1, artist)
            it.setString(2, artist)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    fun tracksForAlbum(album: String, artist: String?): List<TrackRecord> = dataSource.connection.use { connection ->
        val sql = if (artist == null) "SELECT * FROM tracks WHERE available AND album = ? ORDER BY disc_number NULLS FIRST, track_number NULLS FIRST, lower(title)"
        else "SELECT * FROM tracks WHERE available AND album = ? AND coalesce(album_artist, artist) = ? ORDER BY disc_number NULLS FIRST, track_number NULLS FIRST, lower(title)"
        connection.prepareStatement(sql).use {
            it.setString(1, album)
            if (artist != null) it.setString(2, artist)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.track()) } }
        }
    }

    private fun java.sql.ResultSet.track(): TrackRecord = TrackRecord(
        id = getString("id"), relativePath = getString("relative_path"), title = getString("title"),
        artist = getString("artist"), album = getString("album"), albumArtist = getString("album_artist"),
        genre = getString("genre"), year = getObject("year")?.let { getInt("year") },
        trackNumber = getObject("track_number")?.let { getInt("track_number") },
        discNumber = getObject("disc_number")?.let { getInt("disc_number") },
        durationMs = getObject("duration_ms")?.let { getLong("duration_ms") }, mimeType = getString("mime_type"),
        extension = getString("extension"), fileSize = getLong("file_size"), modifiedMs = getLong("modified_ms"),
        sourceRevision = getString("source_revision"), coverAvailable = getBoolean("cover_available"),
        localMetadata = runCatching { metadataJson.decodeFromString(LocalTrackMetadata.serializer(), getString("local_metadata")) }
            .getOrDefault(LocalTrackMetadata()),
        localMetadataScanned = getBoolean("local_metadata_scanned"),
        available = getBoolean("available"),
    )

    private fun likePattern(text: String): String = "%" + text.lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
}

internal class LibraryScanner(
    private val config: AppConfig,
    private val catalog: CatalogRepository,
) {
    fun scan(): LibraryScanReport {
        val root = config.musicRoot
        val files = Files.walk(root).use { paths ->
            paths.filter { path ->
                path != root && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.extensionLower() in SUPPORTED_EXTENSIONS
            }.toList()
        }
        val relativePaths = files.map { relativePath(root, it) }
        val existing = catalog.byRelativePaths(relativePaths)
        var changed = 0
        var unreadable = 0
        val records = ArrayList<TrackRecord>(files.size)
        for (file in files) {
            try {
                val relative = relativePath(root, file)
                val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val size = attributes.size()
                val modified = attributes.lastModifiedTime().toMillis()
                val previous = existing[relative]
                if (previous != null && previous.fileSize == size && previous.modifiedMs == modified && previous.localMetadataScanned) {
                    records += previous.copy(sourceRevision = revision(size, modified))
                } else {
                    changed++
                    val metadata = runCatching { Ffprobe.inspect(file) }.getOrElse {
                        unreadable++
                        null
                    }
                    records += metadata?.toRecord(relative, size, modified) ?: previous?.copy(
                        fileSize = size,
                        modifiedMs = modified,
                        sourceRevision = revision(size, modified),
                        coverAvailable = false,
                        localMetadataScanned = false,
                    ) ?: fallbackRecord(file, relative, size, modified)
                }
            } catch (_: Exception) {
                unreadable++
            }
        }
        catalog.reconcile(records)
        return LibraryScanReport(files.size, changed, unreadable)
    }

    fun securePath(track: TrackRecord): Path {
        return resolveMediaPath(config.musicRoot, track.relativePath)
    }

    private fun relativePath(root: Path, path: Path): String {
        val normalized = path.toRealPath(LinkOption.NOFOLLOW_LINKS)
        require(normalized.startsWith(root))
        return root.relativize(normalized).joinToString("/") { it.toString() }
    }

    private fun revision(size: Long, modified: Long): String = "$size:$modified"

    private fun fallbackRecord(path: Path, relative: String, size: Long, modified: Long): TrackRecord {
        val extension = path.extensionLower()
        val title = path.fileName.toString().substringBeforeLast('.', path.fileName.toString())
        return TrackRecord(
            id = trackId(relative), relativePath = relative, title = title, artist = null, album = null, albumArtist = null,
            genre = null, year = null, trackNumber = null, discNumber = null, durationMs = null,
            mimeType = mimeType(extension), extension = extension, fileSize = size, modifiedMs = modified,
            sourceRevision = revision(size, modified), coverAvailable = false,
        )
    }

    private fun Ffprobe.Metadata.toRecord(relative: String, size: Long, modified: Long): TrackRecord {
        val extension = relative.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return TrackRecord(
            id = trackId(relative), relativePath = relative, title = title?.take(512)?.ifBlank { null }
                ?: relative.substringAfterLast('/').substringBeforeLast('.'),
            artist = artist?.take(512)?.ifBlank { null }, album = album?.take(512)?.ifBlank { null },
            albumArtist = albumArtist?.take(512)?.ifBlank { null }, genre = genre?.take(256)?.ifBlank { null },
            year = year?.takeIf { it in 1000..3000 }, trackNumber = trackNumber?.takeIf { it > 0 },
            discNumber = discNumber?.takeIf { it > 0 }, durationMs = durationMs?.takeIf { it > 0 },
            mimeType = mimeType(extension), extension = extension, fileSize = size, modifiedMs = modified,
            sourceRevision = revision(size, modified), coverAvailable = hasCover,
            localMetadata = localMetadata,
            localMetadataScanned = true,
        )
    }

    companion object {
        private val SUPPORTED_EXTENSIONS = setOf("mp3", "flac", "m4a", "mp4", "aac", "ogg", "opus", "wav", "aiff", "aif", "alac", "wma")
    }
}

internal fun resolveMediaPath(root: Path, relativePath: String): Path {
    val candidate = root.resolve(relativePath).normalize()
    require(candidate.startsWith(root)) { "Stored media path is outside the library" }
    var parent = root
    for (segment in root.relativize(candidate)) {
        parent = parent.resolve(segment)
        require(!Files.isSymbolicLink(parent)) { "Symbolic links are not served from the library" }
    }
    require(Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
        "Stored media path is not a regular file"
    }
    val real = candidate.toRealPath()
    require(real.startsWith(root) && Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) {
        "Stored media path no longer resolves to a regular file in the library"
    }
    return real
}

internal fun mimeType(extension: String): String = when (extension.lowercase(Locale.ROOT)) {
    "mp3" -> "audio/mpeg"
    "flac" -> "audio/flac"
    "m4a", "mp4", "alac" -> "audio/mp4"
    "aac" -> "audio/aac"
    "ogg", "opus" -> "audio/ogg"
    "wav" -> "audio/wav"
    "aif", "aiff" -> "audio/aiff"
    "wma" -> "audio/x-ms-wma"
    else -> "application/octet-stream"
}

private fun Path.extensionLower(): String = fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)

private fun trackId(relativePath: String): String = MessageDigest.getInstance("SHA-256")
    .digest(relativePath.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal object Ffprobe {
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024

    data class Metadata(
        val title: String?, val artist: String?, val album: String?, val albumArtist: String?, val genre: String?,
        val year: Int?, val trackNumber: Int?, val discNumber: Int?, val durationMs: Long?, val hasCover: Boolean,
        val localMetadata: LocalTrackMetadata,
    )

    fun inspect(path: Path): Metadata {
        val output = Files.createTempFile("latentjam-probe-", ".json")
        val process = ProcessBuilder(
            System.getenv("FFPROBE_BIN")?.takeIf(String::isNotBlank) ?: "ffprobe",
            "-v", "error", "-show_entries",
            "format=duration,bit_rate:format_tags:stream=codec_type,codec_name,bit_rate,sample_rate,bits_per_raw_sample,bits_per_sample,channels,duration:stream_tags:stream_disposition=attached_pic",
            "-of", "json", path.toString(),
        ).redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("ffprobe timed out")
            }
            require(process.exitValue() == 0 && Files.size(output) <= MAX_OUTPUT_BYTES) { "ffprobe could not inspect audio" }
            val root = json.parseToJsonElement(Files.readString(output)).jsonObject
            val format = root["format"]?.jsonObject
            val formatTags = format?.get("tags")?.jsonObject
            val streams = root["streams"]?.let { it as? kotlinx.serialization.json.JsonArray }.orEmpty()
            val audioStream = streams.firstOrNull { it.jsonObject["codec_type"]?.jsonPrimitive?.content == "audio" }?.jsonObject
            val streamTags = audioStream?.get("tags")?.jsonObject
            fun string(element: JsonElement?): String? = when (element) {
                null, JsonNull -> null
                is JsonArray -> element.joinToString(";") { it.jsonPrimitive.content }
                else -> runCatching { element.jsonPrimitive.content }.getOrElse { element.toString() }
            }
            fun lookup(tags: kotlinx.serialization.json.JsonObject?, key: String): String? = tags?.entries
                ?.firstOrNull { it.key.equals(key, true) }?.value?.let(::string)
            val rawTags = linkedMapOf<String, String>()
            (formatTags.orEmpty().entries + streamTags.orEmpty().entries).forEach { (key, value) ->
                string(value)?.let { rawTags.putIfAbsent(key.trim().lowercase(Locale.ROOT), it.trim()) }
            }
            fun tag(vararg keys: String): String? = keys.asSequence().mapNotNull { key -> lookup(formatTags, key) ?: lookup(streamTags, key) }
                .firstOrNull()?.trim()?.takeIf(String::isNotEmpty)
            fun multi(vararg keys: String): List<String> = keys.asSequence().mapNotNull { key -> tag(key) }.flatMap { MetadataNormalizer.splitValues(it).asSequence() }.distinct().toList()
            val trackValue = tag("track", "tracknumber", "track_number")
            val discValue = tag("disc", "discnumber", "disc_number")
            val date = tag("date", "year", "originaldate", "original_date")
            val streamBitrate = audioStream?.get("bit_rate")?.let(::string)?.toIntOrNull()
            val formatBitrate = format?.get("bit_rate")?.let(::string)?.toIntOrNull()
            val local = LocalTrackMetadata(
                releaseTrackMbid = MetadataNormalizer.validMbid(tag("musicbrainz_releasetrackid", "musicbrainz_release_track_id", "musicbrainz_trackid")),
                recordingMbid = MetadataNormalizer.validMbid(tag("musicbrainz_recordingid", "musicbrainz_recording_id")),
                releaseMbid = MetadataNormalizer.validMbid(tag("musicbrainz_albumid", "musicbrainz_releaseid", "musicbrainz_release_id")),
                releaseGroupMbid = MetadataNormalizer.validMbid(tag("musicbrainz_releasegroupid", "musicbrainz_releasegroup_id", "musicbrainz_release_group_id")),
                artistMbids = multi("musicbrainz_artistid", "musicbrainz_artist_id").mapNotNull(MetadataNormalizer::validMbid),
                albumArtistMbids = multi("musicbrainz_albumartistid", "musicbrainz_album_artist_id").mapNotNull(MetadataNormalizer::validMbid),
                workMbids = multi("musicbrainz_workid", "musicbrainz_work_id").mapNotNull(MetadataNormalizer::validMbid),
                isrcs = multi("isrc", "isrcs", "tsrc").mapNotNull(MetadataNormalizer::validIsrc),
                acoustidId = tag("acoustid_id", "acoustidid"),
                acoustidFingerprint = tag("acoustid_fingerprint", "acoustidfingerprint"),
                composer = multi("composer", "composers", "tcom"),
                genres = multi("genre", "genres").distinctBy(MetadataNormalizer::key),
                releaseDate = MetadataNormalizer.partialDate(date),
                originalReleaseDate = MetadataNormalizer.partialDate(tag("originaldate", "original_date", "originalyear")),
                totalTracks = trackValue?.substringAfter('/', "")?.toIntOrNull()?.takeIf { it > 0 },
                totalDiscs = discValue?.substringAfter('/', "")?.toIntOrNull()?.takeIf { it > 0 },
                replaygainTrackGain = tag("replaygain_track_gain", "replaygain_trackgain"),
                replaygainTrackPeak = tag("replaygain_track_peak", "replaygain_trackpeak"),
                codec = audioStream?.get("codec_name")?.let(::string),
                bitrate = (streamBitrate ?: formatBitrate)?.takeIf { it > 0 },
                sampleRate = audioStream?.get("sample_rate")?.let(::string)?.toIntOrNull()?.takeIf { it > 0 },
                bitDepth = (audioStream?.get("bits_per_raw_sample")?.let(::string)?.toIntOrNull()
                    ?: audioStream?.get("bits_per_sample")?.let(::string)?.toIntOrNull())?.takeIf { it > 0 },
                channels = audioStream?.get("channels")?.let(::string)?.toIntOrNull()?.takeIf { it > 0 },
                rawTags = rawTags.toMap(),
            )
            val duration = format?.get("duration")?.jsonPrimitive?.content?.toDoubleOrNull()
            val attached = streams.any { stream ->
                stream.jsonObject["disposition"]?.jsonObject?.entries?.firstOrNull { it.key == "attached_pic" }
                    ?.value?.jsonPrimitive?.content == "1"
            }
            return Metadata(
                title = tag("title"), artist = tag("artist"), album = tag("album"),
                albumArtist = tag("album_artist", "albumartist", "album artist"), genre = tag("genre"),
                year = MetadataNormalizer.year(date),
                trackNumber = trackValue?.substringBefore('/')?.toIntOrNull(),
                discNumber = discValue?.substringBefore('/')?.toIntOrNull(),
                durationMs = duration?.takeIf(Double::isFinite)?.let { (it * 1000).toLong() },
                hasCover = attached,
                localMetadata = local,
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
            Files.deleteIfExists(output)
        }
    }

}
