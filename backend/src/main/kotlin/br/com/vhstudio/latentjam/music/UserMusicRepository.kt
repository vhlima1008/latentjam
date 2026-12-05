/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import io.github.nikitasud.latentjam.smart.SmartHistoryEvent
import io.github.nikitasud.latentjam.smart.TrackId
import io.github.nikitasud.latentjam.smart.personal.PersonalInputs
import io.github.nikitasud.latentjam.smart.personal.PersonalListen
import io.github.nikitasud.latentjam.smart.personal.PersonalModel
import io.github.nikitasud.latentjam.smart.personal.PersonalStart
import io.github.nikitasud.latentjam.smart.personal.PersonalSurface
import io.github.nikitasud.latentjam.smart.personal.PersonalTrack
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

@Serializable
internal data class HistoryRequest(
    val trackId: String,
    val startedAtMs: Long,
    val playedMs: Long,
    val durationMs: Long? = null,
    val completed: Boolean = false,
    val skipped: Boolean = false,
    val smartSourced: Boolean = false,
    val startKind: String = "UNKNOWN",
    val surface: String? = null,
    val albumParent: Boolean = false,
    val shuffleOff: Boolean = false,
)

@Serializable
internal data class HistoryDto(
    val trackId: String,
    val startedAtMs: Long,
    val playedMs: Long,
    val durationMs: Long?,
    val completed: Boolean,
    val skipped: Boolean,
    val smartSourced: Boolean,
)

@Serializable
internal data class PlaylistDto(
    val id: String,
    val name: String,
    val keepInSmart: Boolean,
    val tracks: List<TrackDto>,
)

@Serializable
internal data class PlaylistRequest(val name: String, val trackIds: List<String> = emptyList(), val keepInSmart: Boolean = false)

@Serializable
internal data class PlaylistUpdateRequest(val name: String, val trackIds: List<String>, val keepInSmart: Boolean)

@Serializable
internal data class PreferencesDto(val crossfadeEnabled: Boolean, val crossfadeSeconds: Int, val learnFromHabits: Boolean)

@Serializable
internal data class PreferencesRequest(val crossfadeEnabled: Boolean, val crossfadeSeconds: Int, val learnFromHabits: Boolean)

internal class UserMusicRepository(private val dataSource: DataSource) {
    fun favorites(userId: UUID): Set<String> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT track_id FROM favorites WHERE user_id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    fun setFavorite(userId: UUID, trackId: String, enabled: Boolean) {
        dataSource.connection.use { connection ->
            if (enabled) connection.prepareStatement("INSERT INTO favorites(user_id, track_id) VALUES (?, ?) ON CONFLICT DO NOTHING").use {
                it.setObject(1, userId)
                it.setString(2, trackId)
                it.executeUpdate()
            } else connection.prepareStatement("DELETE FROM favorites WHERE user_id = ? AND track_id = ?").use {
                it.setObject(1, userId)
                it.setString(2, trackId)
                it.executeUpdate()
            }
        }
    }

    fun recordPlay(userId: UUID, event: HistoryRequest) {
        require(event.startedAtMs in 0..4_102_444_800_000L)
        require(event.playedMs in 0..86_400_000L)
        require(event.durationMs == null || event.durationMs in 1..86_400_000L)
        require(event.startKind in setOf("PICK", "QUEUED", "AUTO", "SKIP_NEXT", "SKIP_PREVIOUS", "REPEAT", "IMPORTED", "UNKNOWN"))
        require(event.surface == null || event.surface in setOf("SEARCH", "QUEUE", "COLLECTION", "FOR_YOU", "EXTERNAL"))
        dataSource.connection.use { connection ->
            if (!connection.prepareStatement("SELECT save_history FROM user_preferences WHERE user_id = ?").use {
                    it.setObject(1, userId)
                    it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
                }) return
            connection.prepareStatement(
                """INSERT INTO play_history(user_id, track_id, started_at_ms, played_ms, duration_ms, completed, skipped,
                   smart_sourced, start_kind, surface, album_parent, shuffle_off) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            ).use {
                it.setObject(1, userId)
                it.setString(2, event.trackId)
                it.setLong(3, event.startedAtMs)
                it.setLong(4, event.playedMs)
                it.setObject(5, event.durationMs)
                it.setBoolean(6, event.completed)
                it.setBoolean(7, event.skipped)
                it.setBoolean(8, event.smartSourced)
                it.setString(9, event.startKind)
                it.setString(10, event.surface)
                it.setBoolean(11, event.albumParent)
                it.setBoolean(12, event.shuffleOff)
                it.executeUpdate()
            }
        }
    }

    fun history(userId: UUID, limit: Int = 100): List<HistoryDto> = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "SELECT track_id, started_at_ms, played_ms, duration_ms, completed, skipped, smart_sourced FROM play_history WHERE user_id = ? ORDER BY started_at_ms DESC LIMIT ?",
        ).use {
            it.setObject(1, userId)
            it.setInt(2, limit.coerceIn(1, 500))
            it.executeQuery().use { rows -> buildList {
                while (rows.next()) add(HistoryDto(rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getObject(4)?.let { rows.getLong(4) }, rows.getBoolean(5), rows.getBoolean(6), rows.getBoolean(7)))
            } }
        }
    }

    fun smartInputs(userId: UUID, library: List<TrackRecord>): SmartInputs {
        dataSource.connection.use { connection ->
            val historyRows = connection.prepareStatement(
                """SELECT track_id, started_at_ms, played_ms, duration_ms, completed, skipped, smart_sourced,
                   start_kind, surface, album_parent, shuffle_off FROM play_history WHERE user_id = ? ORDER BY started_at_ms ASC LIMIT 10000""",
            ).use {
                it.setObject(1, userId)
                it.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(HistoryRow(
                        rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getObject(4)?.let { rows.getLong(4) },
                        rows.getBoolean(5), rows.getBoolean(6), rows.getBoolean(7), rows.getString(8), rows.getString(9),
                        rows.getBoolean(10), rows.getBoolean(11),
                    ))
                } }
            }
            val hearts = connection.prepareStatement("SELECT track_id FROM favorites WHERE user_id = ?").use {
                it.setObject(1, userId)
                it.executeQuery().use { rows -> buildSet { while (rows.next()) add(TrackId(rows.getString(1))) } }
            }
            val playlists = connection.prepareStatement(
                "SELECT pt.playlist_id, pt.track_id FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id WHERE p.user_id = ? ORDER BY p.created_at, pt.position",
            ).use {
                it.setObject(1, userId)
                it.executeQuery().use { rows ->
                    val groups = LinkedHashMap<UUID, MutableSet<TrackId>>()
                    while (rows.next()) groups.getOrPut(rows.getObject(1, UUID::class.java)) { LinkedHashSet() }.add(TrackId(rows.getString(2)))
                    groups.values.filter { group -> group.size > 1 }
                }
            }
            val preferences = connection.prepareStatement("SELECT learn_from_habits FROM user_preferences WHERE user_id = ?").use {
                it.setObject(1, userId)
                it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
            val descriptors = library.map { it.descriptorForPersonal() }
            val listens = historyRows.map { row ->
                PersonalListen(
                    trackId = TrackId(row.trackId), startedAtMs = row.started, listenedMs = row.played,
                    completed = row.completed, skipped = row.skipped, start = runCatching { PersonalStart.valueOf(row.startKind) }.getOrDefault(PersonalStart.UNKNOWN),
                    surface = row.surface?.let { runCatching { PersonalSurface.valueOf(it) }.getOrNull() },
                    smartSourced = row.smart, albumParent = row.albumParent, shuffleOff = row.shuffleOff, playedMs = row.played,
                )
            }
            val model = if (preferences) PersonalModel.build(listens, descriptors, nowMs = System.currentTimeMillis()) else PersonalModel.EMPTY
            return SmartInputs(
                historyRows.map { row ->
                    val duration = row.duration ?: library.firstOrNull { it.id == row.trackId }?.durationMs
                    SmartHistoryEvent(
                        TrackId(row.trackId), row.started,
                        if (duration != null && duration > 0) (row.played.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                        row.completed, row.skipped,
                    )
                },
                PersonalInputs(model, hearts, playlists),
                playlists,
            )
        }
    }

    fun playlists(userId: UUID, catalog: CatalogRepository): List<PlaylistDto> = dataSource.connection.use { connection ->
        val records = catalog.allAvailable().associateBy { it.id }
        connection.prepareStatement("SELECT id, name, keep_in_smart FROM playlists WHERE user_id = ? ORDER BY lower(name)").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows -> buildList {
                while (rows.next()) {
                    val id = rows.getObject(1, UUID::class.java)
                    val tracks = connection.prepareStatement("SELECT track_id FROM playlist_tracks WHERE playlist_id = ? ORDER BY position").use { trackStatement ->
                        trackStatement.setObject(1, id)
                        trackStatement.executeQuery().use { trackRows -> buildList {
                            while (trackRows.next()) records[trackRows.getString(1)]?.let { add(it.dto()) }
                        } }
                    }
                    add(PlaylistDto(id.toString(), rows.getString(2), rows.getBoolean(3), tracks))
                }
            } }
        }
    }

    fun createPlaylist(userId: UUID, request: PlaylistRequest, catalog: CatalogRepository): UUID {
        val id = UUID.randomUUID()
        val name = validatePlaylistName(request.name)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement("INSERT INTO playlists(id, user_id, name, keep_in_smart) VALUES (?, ?, ?, ?)").use {
                    it.setObject(1, id)
                    it.setObject(2, userId)
                    it.setString(3, name)
                    it.setBoolean(4, request.keepInSmart)
                    it.executeUpdate()
                }
                replacePlaylistTracks(connection, id, request.trackIds, catalog)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
        return id
    }

    fun updatePlaylist(userId: UUID, playlistId: UUID, request: PlaylistUpdateRequest, catalog: CatalogRepository) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement("UPDATE playlists SET name = ?, keep_in_smart = ?, updated_at = now() WHERE id = ? AND user_id = ?").use {
                    it.setString(1, validatePlaylistName(request.name))
                    it.setBoolean(2, request.keepInSmart)
                    it.setObject(3, playlistId)
                    it.setObject(4, userId)
                    if (it.executeUpdate() == 0) throw NoSuchElementException("Playlist not found")
                }
                replacePlaylistTracks(connection, playlistId, request.trackIds, catalog)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
    }

    fun deletePlaylist(userId: UUID, playlistId: UUID) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM playlists WHERE id = ? AND user_id = ?").use {
                it.setObject(1, playlistId)
                it.setObject(2, userId)
                if (it.executeUpdate() == 0) throw NoSuchElementException("Playlist not found")
            }
        }
    }

    fun preferences(userId: UUID): PreferencesDto = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT crossfade_enabled, crossfade_seconds, learn_from_habits FROM user_preferences WHERE user_id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows ->
                if (!rows.next()) PreferencesDto(true, 5, true)
                else PreferencesDto(rows.getBoolean(1), rows.getInt(2), rows.getBoolean(3))
            }
        }
    }

    fun savePreferences(userId: UUID, request: PreferencesRequest) {
        require(request.crossfadeSeconds in 0..12)
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE user_preferences SET crossfade_enabled = ?, crossfade_seconds = ?, learn_from_habits = ? WHERE user_id = ?").use {
                it.setBoolean(1, request.crossfadeEnabled)
                it.setInt(2, request.crossfadeSeconds)
                it.setBoolean(3, request.learnFromHabits)
                it.setObject(4, userId)
                it.executeUpdate()
            }
        }
    }

    private fun replacePlaylistTracks(connection: Connection, playlistId: UUID, input: List<String>, catalog: CatalogRepository) {
        if (input.size > 1000 || input.distinct().size != input.size) throw IllegalArgumentException("Invalid playlist track list")
        val available = catalog.allAvailable().mapTo(HashSet()) { it.id }
        if (input.any { it !in available }) throw IllegalArgumentException("Playlist contains an unavailable track")
        connection.prepareStatement("DELETE FROM playlist_tracks WHERE playlist_id = ?").use {
            it.setObject(1, playlistId)
            it.executeUpdate()
        }
        connection.prepareStatement("INSERT INTO playlist_tracks(playlist_id, track_id, position) VALUES (?, ?, ?)").use {
            input.forEachIndexed { index, trackId ->
                it.setObject(1, playlistId)
                it.setString(2, trackId)
                it.setInt(3, index)
                it.addBatch()
            }
            it.executeBatch()
        }
    }

    private fun validatePlaylistName(value: String): String = value.trim().also { require(it.length in 1..120) }

    private fun TrackRecord.descriptorForPersonal(): PersonalTrack {
        val artistKey = artist?.trim()?.lowercase().orEmpty()
        val titleKey = title.trim().lowercase()
        val groupKey = "$artistKey\u0000$titleKey"
        val albumKey = album?.let { "${albumArtist ?: artist.orEmpty()}\u0000$it" }
        return PersonalTrack(TrackId(id), groupKey, listOfNotNull(artistKey.takeIf(String::isNotBlank)), albumKey, trackNumber, discNumber, durationMs)
    }

    private data class HistoryRow(
        val trackId: String, val started: Long, val played: Long, val duration: Long?, val completed: Boolean, val skipped: Boolean,
        val smart: Boolean, val startKind: String, val surface: String?, val albumParent: Boolean, val shuffleOff: Boolean,
    )
}

internal data class SmartInputs(
    val history: List<SmartHistoryEvent>,
    val personal: PersonalInputs,
    val playlists: List<Set<TrackId>>,
)
