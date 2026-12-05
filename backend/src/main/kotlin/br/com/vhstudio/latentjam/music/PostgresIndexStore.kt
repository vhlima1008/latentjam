/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import io.github.nikitasud.latentjam.smart.IndexStore
import io.github.nikitasud.latentjam.smart.StoredIndexSnapshot
import io.github.nikitasud.latentjam.smart.TrackId
import javax.sql.DataSource

/** PostgreSQL persistence for the original engine's exact in-memory vector index. */
internal class PostgresIndexStore(
    private val dataSource: DataSource,
    private val kind: String,
) : IndexStore {
    init {
        require(kind in setOf("audio", "text", "semantic_text", "energy"))
    }

    override suspend fun load(modelVersion: String): Map<TrackId, FloatArray>? =
        loadSnapshot(modelVersion)?.entries

    override suspend fun loadSnapshot(modelVersion: String): StoredIndexSnapshot? = dataSource.connection.use { connection ->
        val entries = LinkedHashMap<TrackId, FloatArray>()
        val identities = LinkedHashMap<TrackId, String>()
        connection.prepareStatement(
            "SELECT track_id, embedding::text, identity FROM smart_vectors WHERE index_kind = ? AND model_version = ? ORDER BY track_id",
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, modelVersion)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val id = TrackId(rows.getString(1))
                    entries[id] = parseVector(rows.getString(2))
                    identities[id] = rows.getString(3)
                }
            }
        }
        val failures = LinkedHashMap<TrackId, String>()
        connection.prepareStatement(
            "SELECT track_id, identity FROM smart_failed_tracks WHERE index_kind = ? AND model_version = ? ORDER BY track_id",
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, modelVersion)
            statement.executeQuery().use { rows ->
                while (rows.next()) failures[TrackId(rows.getString(1))] = rows.getString(2)
            }
        }
        if (entries.isEmpty() && failures.isEmpty()) null else StoredIndexSnapshot(entries, identities, failures)
    }

    override suspend fun loadRows(
        modelVersion: String,
        row: (id: TrackId, vector: FloatArray, identity: String?) -> Unit,
    ): Map<TrackId, String>? = dataSource.connection.use { connection ->
        var delivered = 0
        connection.prepareStatement(
            "SELECT track_id, embedding::text, identity FROM smart_vectors WHERE index_kind = ? AND model_version = ? ORDER BY track_id",
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, modelVersion)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    delivered++
                    row(TrackId(rows.getString(1)), parseVector(rows.getString(2)), rows.getString(3))
                }
            }
        }
        val failures = LinkedHashMap<TrackId, String>()
        connection.prepareStatement(
            "SELECT track_id, identity FROM smart_failed_tracks WHERE index_kind = ? AND model_version = ? ORDER BY track_id",
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, modelVersion)
            statement.executeQuery().use { rows ->
                while (rows.next()) failures[TrackId(rows.getString(1))] = rows.getString(2)
            }
        }
        if (delivered == 0 && failures.isEmpty()) null else failures
    }

    override suspend fun save(modelVersion: String, entries: Map<TrackId, FloatArray>) =
        saveSnapshot(modelVersion, StoredIndexSnapshot(entries))

    override suspend fun saveSnapshot(modelVersion: String, snapshot: StoredIndexSnapshot) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val vectorIds = connection.createArrayOf("text", snapshot.entries.keys.map { it.value }.toTypedArray())
                connection.prepareStatement("DELETE FROM smart_vectors WHERE index_kind = ? AND model_version = ? AND NOT (track_id = ANY (?))").use {
                    it.setString(1, kind)
                    it.setString(2, modelVersion)
                    it.setArray(3, vectorIds)
                    it.executeUpdate()
                }
                connection.prepareStatement(
                    """INSERT INTO smart_vectors(index_kind, track_id, model_version, embedding, identity) VALUES (?, ?, ?, ?::vector, ?)
                       ON CONFLICT(index_kind, model_version, track_id) DO UPDATE SET embedding = EXCLUDED.embedding, identity = EXCLUDED.identity
                       WHERE smart_vectors.identity IS DISTINCT FROM EXCLUDED.identity OR smart_vectors.embedding IS DISTINCT FROM EXCLUDED.embedding""",
                ).use { statement ->
                    snapshot.entries.forEach { (id, vector) ->
                        statement.setString(1, kind)
                        statement.setString(2, id.value)
                        statement.setString(3, modelVersion)
                        statement.setString(4, vectorLiteral(vector))
                        statement.setString(5, snapshot.identities[id].orEmpty())
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                val failedIds = connection.createArrayOf("text", snapshot.failedIdentities.keys.map { it.value }.toTypedArray())
                connection.prepareStatement("DELETE FROM smart_failed_tracks WHERE index_kind = ? AND model_version = ? AND NOT (track_id = ANY (?))").use {
                    it.setString(1, kind)
                    it.setString(2, modelVersion)
                    it.setArray(3, failedIds)
                    it.executeUpdate()
                }
                connection.prepareStatement(
                    """INSERT INTO smart_failed_tracks(index_kind, track_id, model_version, identity) VALUES (?, ?, ?, ?)
                       ON CONFLICT(index_kind, model_version, track_id) DO UPDATE SET identity = EXCLUDED.identity
                       WHERE smart_failed_tracks.identity IS DISTINCT FROM EXCLUDED.identity""",
                ).use { statement ->
                    snapshot.failedIdentities.forEach { (id, identity) ->
                        statement.setString(1, kind)
                        statement.setString(2, id.value)
                        statement.setString(3, modelVersion)
                        statement.setString(4, identity)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                vectorIds.free()
                failedIds.free()
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override suspend fun clear() {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM smart_vectors WHERE index_kind = ?").use {
                it.setString(1, kind)
                it.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM smart_failed_tracks WHERE index_kind = ?").use {
                it.setString(1, kind)
                it.executeUpdate()
            }
        }
    }

    override suspend fun retire() = clear()

    private fun vectorLiteral(vector: FloatArray): String {
        require(vector.isNotEmpty() && vector.size <= 960 && vector.all(Float::isFinite))
        return vector.joinToString(prefix = "[", postfix = "]") { it.toString() }
    }

    private fun parseVector(raw: String): FloatArray {
        require(raw.startsWith('[') && raw.endsWith(']')) { "Malformed pgvector value" }
        val body = raw.substring(1, raw.length - 1)
        if (body.isEmpty()) return FloatArray(0)
        return body.split(',').map { it.trim().toFloat().also { value -> require(value.isFinite()) } }.toFloatArray()
    }
}
