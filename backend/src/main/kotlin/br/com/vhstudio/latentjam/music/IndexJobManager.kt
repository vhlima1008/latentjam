/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import br.com.vhstudio.latentjam.AppConfig
import br.com.vhstudio.latentjam.metadata.MetadataRepository
import io.github.nikitasud.latentjam.smart.SimilarityEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

@Serializable
internal data class IndexJobDto(
    val id: String?,
    val status: String,
    val total: Int,
    val processed: Int,
    val metadataProcessed: Int,
    val succeeded: Int,
    val failed: Int,
    val pauseRequested: Boolean,
    val error: String?,
    val createdAt: String?,
    val updatedAt: String?,
    val finishedAt: String?,
) {
    companion object {
        fun notStarted() = IndexJobDto(
            id = null,
            status = "IDLE",
            total = 0,
            processed = 0,
            metadataProcessed = 0,
            succeeded = 0,
            failed = 0,
            pauseRequested = false,
            error = null,
            createdAt = null,
            updatedAt = null,
            finishedAt = null,
        )
    }
}

internal class IndexJobManager(
    private val config: AppConfig,
    private val dataSource: DataSource,
    private val catalog: CatalogRepository,
    private val scanner: LibraryScanner,
    private val engine: SimilarityEngine,
    private val scope: CoroutineScope,
    private val metadataRepository: MetadataRepository,
) {
    private val running = AtomicBoolean(false)

    init {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """UPDATE analysis_jobs
                   SET status = 'FAILED', error_summary = 'Interrupted by application restart',
                       updated_at = now(), finished_at = now()
                   WHERE status IN ('QUEUED', 'SCANNING', 'RUNNING')""",
            ).use { it.executeUpdate() }
        }
    }

    fun latest(): IndexJobDto? = dataSource.connection.use(::latestAnalysisJob)

    fun latestOrIdle(): IndexJobDto = dataSource.connection.use(::latestAnalysisJobOrIdle)

    fun start(requestedBy: UUID, refreshMetadata: Boolean = false): IndexJobDto {
        if (!running.compareAndSet(false, true)) throw IllegalStateException("An analysis job is already running")
        val id = UUID.randomUUID()
        try {
            dataSource.connection.use { connection ->
                connection.prepareStatement("INSERT INTO analysis_jobs(id, requested_by, status) VALUES (?, ?, 'QUEUED')").use {
                    it.setObject(1, id)
                    it.setObject(2, requestedBy)
                    it.executeUpdate()
                }
            }
        } catch (failure: Throwable) {
            running.set(false)
            throw failure
        }
        scope.launch {
            try {
                run(id, refreshMetadata)
            } catch (failure: Throwable) {
                update(id, "FAILED", error = "Analysis stopped after an internal failure")
                System.err.println("LatentJam analysis job failed: ${failure::class.simpleName}")
            } finally {
                running.set(false)
            }
        }
        return requireNotNull(find(id))
    }

    fun requestPause(): IndexJobDto? {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE analysis_jobs SET pause_requested = TRUE, updated_at = now() WHERE id = (SELECT id FROM analysis_jobs WHERE status IN ('QUEUED','SCANNING','RUNNING') ORDER BY created_at DESC LIMIT 1)",
            ).use { it.executeUpdate() }
        }
        return latest()
    }

    private suspend fun run(id: UUID, refreshMetadata: Boolean) {
        update(id, "SCANNING")
        if (pauseRequested(id)) return pause(id)
        val scan = scanner.scan()
        val library = catalog.allAvailable()
        metadataRepository.syncLocalCatalog(library)
        if (config.metadata.enabled) {
            when {
                refreshMetadata -> metadataRepository.enqueue("REFRESH_TRACK")
                config.metadata.autoEnrich -> metadataRepository.enqueue("ENRICH_TRACK")
            }
        }
        engine.initialize().getOrThrow()
        val descriptors = library.map { it.descriptor(config.musicRoot) }
        engine.synchronizeLibrary(descriptors, pruneMissing = true)
        update(id, "RUNNING", total = library.size, metadataProcessed = 0)

        var metadataDone = 0
        for (chunk in descriptors.chunked(config.indexBatchSize)) {
            if (pauseRequested(id)) return pause(id, metadataProcessed = metadataDone)
            engine.stageMetadataVectors(chunk)
            engine.persistPendingAnalysis()
            metadataDone += chunk.size
            update(id, "RUNNING", metadataProcessed = metadataDone)
        }

        var processed = 0
        var succeeded = 0
        var failed = 0
        var stoppedEarly = false
        for (chunk in descriptors.chunked(config.indexBatchSize)) {
            if (pauseRequested(id)) return pause(id, processed, succeeded, failed, metadataDone)
            val report = engine.indexLibrary(chunk)
            processed += report.indexed + report.failed + report.skipped
            succeeded += report.indexed + report.skipped
            failed += report.failed
            update(id, "RUNNING", processed = processed, succeeded = succeeded, failed = failed)
            if (report.stalled) {
                stoppedEarly = true
                break
            }
        }
        engine.persistPendingAnalysis()
        if (stoppedEarly) {
            update(id, "FAILED", processed = processed, succeeded = succeeded, failed = failed, metadataProcessed = metadataDone, error = "Analysis paused because the audio decoder stalled")
        } else {
            val summary = if (failed > 0 || scan.unreadable > 0) "Some files could not be read or analyzed" else null
            update(id, "COMPLETED", processed = processed, succeeded = succeeded, failed = failed, metadataProcessed = metadataDone, error = summary)
        }
    }

    private fun pause(
        id: UUID,
        processed: Int = 0,
        succeeded: Int = 0,
        failed: Int = 0,
        metadataProcessed: Int = 0,
    ) {
        update(id, "PAUSED", processed = processed, succeeded = succeeded, failed = failed, metadataProcessed = metadataProcessed)
    }

    private fun pauseRequested(id: UUID): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT pause_requested FROM analysis_jobs WHERE id = ?").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    private fun update(
        id: UUID,
        status: String,
        total: Int? = null,
        processed: Int? = null,
        succeeded: Int? = null,
        failed: Int? = null,
        metadataProcessed: Int? = null,
        error: String? = null,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """UPDATE analysis_jobs SET status = ?, total = coalesce(?, total), processed = coalesce(?, processed),
                   succeeded = coalesce(?, succeeded), failed = coalesce(?, failed), metadata_processed = coalesce(?, metadata_processed),
                   error_summary = ?, updated_at = now(), finished_at = CASE WHEN ? IN ('COMPLETED','FAILED','PAUSED') THEN now() ELSE NULL END
                   WHERE id = ?""",
            ).use {
                it.setString(1, status)
                it.setObject(2, total)
                it.setObject(3, processed)
                it.setObject(4, succeeded)
                it.setObject(5, failed)
                it.setObject(6, metadataProcessed)
                it.setString(7, error)
                it.setString(8, status)
                it.setObject(9, id)
                it.executeUpdate()
            }
        }
    }

    private fun find(id: UUID): IndexJobDto? = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT * FROM analysis_jobs WHERE id = ?").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> if (rows.next()) rows.job() else null }
        }
    }
}

internal fun latestAnalysisJobOrIdle(connection: Connection): IndexJobDto =
    latestAnalysisJob(connection) ?: IndexJobDto.notStarted()

private fun latestAnalysisJob(connection: Connection): IndexJobDto? = connection.prepareStatement(
    "SELECT * FROM analysis_jobs ORDER BY created_at DESC LIMIT 1",
).use { statement ->
    statement.executeQuery().use { rows -> if (rows.next()) rows.job() else null }
}

private fun ResultSet.job(): IndexJobDto = IndexJobDto(
    id = getObject("id", UUID::class.java).toString(), status = getString("status"), total = getInt("total"),
    processed = getInt("processed"), metadataProcessed = getInt("metadata_processed"), succeeded = getInt("succeeded"),
    failed = getInt("failed"), pauseRequested = getBoolean("pause_requested"), error = getString("error_summary"),
    createdAt = getTimestamp("created_at").toInstant().toString(), updatedAt = getTimestamp("updated_at").toInstant().toString(),
    finishedAt = getTimestamp("finished_at")?.toInstant()?.let(Instant::toString),
)
