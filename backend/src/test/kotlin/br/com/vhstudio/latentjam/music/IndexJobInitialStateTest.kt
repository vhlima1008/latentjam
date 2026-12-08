/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.music

import br.com.vhstudio.latentjam.PostgresTestSchema
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IndexJobInitialStateTest {
    @Test
    fun `not started state has no synthetic job and zero metrics`() {
        val state = IndexJobDto.notStarted()

        assertNull(state.id)
        assertEquals("IDLE", state.status)
        assertEquals(0, state.total)
        assertEquals(0, state.processed)
        assertEquals(0, state.metadataProcessed)
        assertEquals(0, state.succeeded)
        assertEquals(0, state.failed)
        assertNull(state.createdAt)
        assertNull(state.updatedAt)
        assertNull(state.finishedAt)
    }

    @Test
    fun `empty analysis table reports idle without inserting a job`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")
        PostgresTestSchema.migrateIfConfigured()

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }

        dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TEMP TABLE analysis_jobs (LIKE public.analysis_jobs INCLUDING ALL)")
            }

            val before = connection.createStatement().use {
                it.executeQuery("SELECT count(*) FROM analysis_jobs").use { rows -> rows.next(); rows.getInt(1) }
            }
            val state = latestAnalysisJobOrIdle(connection)
            val after = connection.createStatement().use {
                it.executeQuery("SELECT count(*) FROM analysis_jobs").use { rows -> rows.next(); rows.getInt(1) }
            }

            assertEquals(0, before)
            assertEquals("IDLE", state.status)
            assertNull(state.id)
            assertEquals(0, state.total)
            assertEquals(0, state.processed)
            assertEquals(0, after)

            val requestedBy = UUID.randomUUID()
            connection.prepareStatement("INSERT INTO analysis_jobs(id, requested_by, status) VALUES (?, ?, 'QUEUED')").use {
                it.setObject(1, UUID.randomUUID())
                it.setObject(2, requestedBy)
                it.executeUpdate()
            }
            assertEquals("QUEUED", latestAnalysisJobOrIdle(connection).status)
        }
    }
}
