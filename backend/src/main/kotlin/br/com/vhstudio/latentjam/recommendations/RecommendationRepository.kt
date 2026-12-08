/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

internal data class RecommendationProfileState(
    val revision: Long,
    val builtRevision: Long,
    val status: String,
    val summary: String,
    val libraryFingerprint: String?,
    val generatedAt: Instant?,
    val refreshAfter: Instant?,
)

internal class RecommendationRepository(private val dataSource: DataSource) {
    fun profileState(userId: UUID): RecommendationProfileState = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "INSERT INTO user_taste_profiles(user_id) VALUES (?) ON CONFLICT(user_id) DO NOTHING",
        ).use { it.setObject(1, userId); it.executeUpdate() }
        connection.prepareStatement(
            "SELECT revision,built_revision,profile_status,profile_summary::text,library_fingerprint,generated_at,refresh_after FROM user_taste_profiles WHERE user_id=?",
        ).use {
            it.setObject(1, userId)
            it.executeQuery().use { rows ->
                check(rows.next())
                RecommendationProfileState(
                    rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4), rows.getString(5),
                    rows.getTimestamp(6)?.toInstant(), rows.getTimestamp(7)?.toInstant(),
                )
            }
        }
    }

    fun markDirty(userId: UUID) = dataSource.connection.use { connection -> markDirty(connection, userId) }

    fun forceRefresh(userId: UUID): RecommendationProfileState = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            markDirty(connection, userId)
            connection.prepareStatement("UPDATE user_taste_profiles SET refresh_after=NULL,updated_at=now() WHERE user_id=?").use {
                it.setObject(1, userId); it.executeUpdate()
            }
            connection.commit()
            profileState(connection, userId)
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally { connection.autoCommit = true }
    }

    fun markBuilding(userId: UUID) = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "UPDATE user_taste_profiles SET profile_status='BUILDING',last_error=NULL,updated_at=now() WHERE user_id=? AND profile_status<>'BUILDING'",
        ).use { it.setObject(1, userId); it.executeUpdate() }
    }

    fun markFailed(userId: UUID, message: String) = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "UPDATE user_taste_profiles SET profile_status='FAILED',last_error=?,refresh_after=now()+interval '30 seconds',updated_at=now() WHERE user_id=?",
        ).use { it.setString(1, message.take(240)); it.setObject(2, userId); it.executeUpdate() }
    }

    fun recoverInterruptedBuilds() = dataSource.connection.use { connection ->
        connection.createStatement().use {
            it.executeUpdate("UPDATE user_taste_profiles SET profile_status=CASE WHEN built_revision < revision THEN 'COLD_START' ELSE 'READY' END,updated_at=now() WHERE profile_status='BUILDING'")
        }
    }

    fun persistSnapshot(
        userId: UUID,
        builtRevision: Long,
        summary: String,
        libraryFingerprint: String,
        currentWeek: String,
        drafts: List<RecommendationSetDraft>,
    ) = dataSource.connection.use { connection ->
        connection.autoCommit = false
        try {
            val now = Instant.now()
            val retainedByKind = drafts.groupBy(RecommendationSetDraft::kind)
            val managedKinds = setOf("SMART_MIX", "REDISCOVER", "CONTINUE_LISTENING", "RECOMMENDED_TRACKS")
            (managedKinds + retainedByKind.keys).forEach { kind ->
                val kindDrafts = retainedByKind[kind].orEmpty()
                kindDrafts.forEach { draft -> upsertSet(connection, userId, draft, now) }
                if (kind != "WEEKLY_DISCOVERY") {
                    val stableKeys = kindDrafts.map { it.stableKey }.toSet()
                    if (stableKeys.isEmpty()) {
                        connection.prepareStatement("DELETE FROM user_recommendation_sets WHERE user_id=? AND kind=?").use {
                            it.setObject(1, userId); it.setString(2, kind); it.executeUpdate()
                        }
                    } else {
                        val keys = connection.createArrayOf("text", stableKeys.toTypedArray())
                        try {
                            connection.prepareStatement("DELETE FROM user_recommendation_sets WHERE user_id=? AND kind=? AND stable_key<>ALL(?)").use {
                                it.setObject(1, userId); it.setString(2, kind); it.setArray(3, keys); it.executeUpdate()
                            }
                        } finally { keys.free() }
                    }
                }
            }
            connection.prepareStatement(
                "DELETE FROM user_recommendation_sets WHERE user_id=? AND kind='WEEKLY_DISCOVERY' AND week_key<>?",
            ).use { it.setObject(1, userId); it.setString(2, currentWeek); it.executeUpdate() }

            connection.prepareStatement(
                "UPDATE user_taste_profiles SET built_revision=?,profile_status='READY',profile_summary=?::jsonb,library_fingerprint=?,generated_at=?,refresh_after=CASE WHEN revision>? THEN now() ELSE ? END,last_error=NULL,updated_at=now() WHERE user_id=?",
            ).use {
                it.setLong(1, builtRevision)
                it.setString(2, summary)
                it.setString(3, libraryFingerprint)
                it.setObject(4, java.sql.Timestamp.from(now))
                it.setLong(5, builtRevision)
                it.setObject(6, java.sql.Timestamp.from(now.plusSeconds(PROFILE_REFRESH_SECONDS)))
                it.setObject(7, userId)
                it.executeUpdate()
            }
            connection.commit()
        } catch (failure: Throwable) {
            runCatching { connection.rollback() }
            throw failure
        } finally { connection.autoCommit = true }
    }

    fun sets(userId: UUID, kinds: Set<String>? = null): List<StoredRecommendationSet> = dataSource.connection.use { connection ->
        querySets(connection, userId, null, kinds)
    }

    fun set(userId: UUID, id: UUID): StoredRecommendationSet? = dataSource.connection.use { connection ->
        querySets(connection, userId, id, null).firstOrNull()
    }

    fun feedback(userId: UUID): Map<String, String> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT track_id,feedback FROM recommendation_feedback WHERE user_id=?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) } }
        }
    }

    fun saveFeedback(userId: UUID, trackId: String, feedback: String?) = dataSource.connection.use { connection ->
        if (feedback == null) connection.prepareStatement("DELETE FROM recommendation_feedback WHERE user_id=? AND track_id=?").use {
            it.setObject(1, userId); it.setString(2, trackId); it.executeUpdate()
        } else connection.prepareStatement(
            "INSERT INTO recommendation_feedback(user_id,track_id,feedback) VALUES (?,?,?) ON CONFLICT(user_id,track_id) DO UPDATE SET feedback=EXCLUDED.feedback,updated_at=now()",
        ).use { it.setObject(1, userId); it.setString(2, trackId); it.setString(3, feedback); it.executeUpdate() }
        markDirty(connection, userId)
    }

    private fun upsertSet(connection: Connection, userId: UUID, draft: RecommendationSetDraft, generatedAt: Instant) {
        val ids = draft.trackIds.distinct()
        val records = if (ids.isEmpty()) emptyList() else connection.prepareStatement(
            "SELECT id,duration_ms,coalesce(album_artist,artist) AS artist FROM tracks WHERE id=ANY(?) AND available",
        ).use { statement ->
            val array = connection.createArrayOf("text", ids.toTypedArray())
            try {
                statement.setArray(1, array)
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(TrackStat(rows.getString(1), rows.getObject(2)?.let { rows.getLong(2) } ?: 0L, rows.getString(3)))
                } }
            } finally { array.free() }
        }
        val validIds = records.map { it.id }.toSet()
        val ordered = ids.filter { it in validIds }
        val artworkId = ordered.firstOrNull()
        val duration = records.sumOf(TrackStat::durationMs)
        val artists = records.mapNotNull { it.artist?.trim()?.takeIf(String::isNotBlank) }.distinct().take(4)
        val id = connection.prepareStatement(
            """INSERT INTO user_recommendation_sets(id,user_id,kind,stable_key,title,description,personalized,context,week_key,artwork_track_id,track_count,duration_ms,artist_names,generated_at,refresh_at)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(user_id,kind,stable_key) DO UPDATE SET title=EXCLUDED.title,description=EXCLUDED.description,
               personalized=EXCLUDED.personalized,context=EXCLUDED.context,week_key=EXCLUDED.week_key,artwork_track_id=EXCLUDED.artwork_track_id,
               track_count=EXCLUDED.track_count,duration_ms=EXCLUDED.duration_ms,artist_names=EXCLUDED.artist_names,generated_at=EXCLUDED.generated_at,refresh_at=EXCLUDED.refresh_at
               RETURNING id""",
        ).use {
            it.setObject(1, draft.id); it.setObject(2, userId); it.setString(3, draft.kind); it.setString(4, draft.stableKey)
            it.setString(5, draft.title); it.setString(6, draft.description); it.setBoolean(7, draft.personalized)
            it.setString(8, draft.context); it.setString(9, draft.weekKey); it.setString(10, artworkId)
            it.setInt(11, ordered.size); it.setLong(12, duration)
            val artistArray = connection.createArrayOf("text", artists.toTypedArray())
            try {
                it.setArray(13, artistArray); it.setObject(14, java.sql.Timestamp.from(generatedAt)); it.setObject(15, draft.refreshAt?.let(java.sql.Timestamp::from))
                it.executeQuery().use { rows -> check(rows.next()); rows.getObject(1, UUID::class.java) }
            } finally { artistArray.free() }
        }
        connection.prepareStatement("DELETE FROM user_recommendation_items WHERE set_id=?").use { it.setObject(1, id); it.executeUpdate() }
        if (ordered.isNotEmpty()) connection.prepareStatement(
            "INSERT INTO user_recommendation_items(set_id,track_id,position,score) VALUES (?,?,?,?)",
        ).use { statement ->
            ordered.forEachIndexed { index, trackId ->
                statement.setObject(1, id); statement.setString(2, trackId); statement.setInt(3, index)
                statement.setFloat(4, draft.scores[trackId] ?: 0f); statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun querySets(connection: Connection, userId: UUID, setId: UUID?, kinds: Set<String>?): List<StoredRecommendationSet> {
        val rows = mutableListOf<StoredRecommendationSet>()
        val kindArray = kinds?.let { connection.createArrayOf("text", it.toTypedArray()) }
        try {
            connection.prepareStatement(
                """SELECT id,kind,stable_key,title,description,personalized,context,artwork_track_id,track_count,duration_ms,artist_names,generated_at,refresh_at
                   FROM user_recommendation_sets WHERE user_id=? AND (?::uuid IS NULL OR id=?) AND (?::text[] IS NULL OR kind=ANY(?))
                   ORDER BY CASE kind WHEN 'SMART_MIX' THEN 0 WHEN 'WEEKLY_DISCOVERY' THEN 1 WHEN 'CONTINUE_LISTENING' THEN 2 WHEN 'RECOMMENDED_TRACKS' THEN 3 ELSE 4 END,title""",
            ).use { statement ->
                statement.setObject(1, userId); statement.setObject(2, setId); statement.setObject(3, setId)
                statement.setArray(4, kindArray); statement.setArray(5, kindArray)
                statement.executeQuery().use { result -> while (result.next()) {
                    val names = (result.getArray(11)?.array as? Array<*>)?.mapNotNull { it as? String }.orEmpty()
                    rows += StoredRecommendationSet(
                        result.getObject(1, UUID::class.java), result.getString(2), result.getString(3), result.getString(4), result.getString(5),
                        result.getBoolean(6), result.getString(7), result.getString(8), result.getInt(9), result.getLong(10), names,
                        result.getTimestamp(12).toInstant(), result.getTimestamp(13)?.toInstant(), emptyList(),
                    )
                } }
            }
        } finally { kindArray?.free() }
        if (rows.isEmpty()) return rows
        val ids = connection.createArrayOf("uuid", rows.map { it.id }.toTypedArray())
        val tracksBySet = HashMap<UUID, MutableList<String>>()
        try {
            connection.prepareStatement("SELECT set_id,track_id FROM user_recommendation_items WHERE set_id=ANY(?) ORDER BY set_id,position").use {
                it.setArray(1, ids)
                it.executeQuery().use { items -> while (items.next()) tracksBySet.getOrPut(items.getObject(1, UUID::class.java)) { mutableListOf() } += items.getString(2) }
            }
        } finally { ids.free() }
        return rows.map { it.copy(trackIds = tracksBySet[it.id].orEmpty()) }
    }

    private fun markDirty(connection: Connection, userId: UUID) {
        connection.prepareStatement(
            "INSERT INTO user_taste_profiles(user_id,revision) VALUES (?,1) ON CONFLICT(user_id) DO UPDATE SET revision=user_taste_profiles.revision+1,updated_at=now()",
        ).use { it.setObject(1, userId); it.executeUpdate() }
    }

    private fun profileState(connection: Connection, userId: UUID): RecommendationProfileState = connection.prepareStatement(
        "SELECT revision,built_revision,profile_status,profile_summary::text,library_fingerprint,generated_at,refresh_after FROM user_taste_profiles WHERE user_id=?",
    ).use {
        it.setObject(1, userId)
        it.executeQuery().use { rows -> check(rows.next()); RecommendationProfileState(
            rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4), rows.getString(5),
            rows.getTimestamp(6)?.toInstant(), rows.getTimestamp(7)?.toInstant(),
        ) }
    }

    private data class TrackStat(val id: String, val durationMs: Long, val artist: String?)

    private companion object { const val PROFILE_REFRESH_SECONDS = 86_400L }
}
