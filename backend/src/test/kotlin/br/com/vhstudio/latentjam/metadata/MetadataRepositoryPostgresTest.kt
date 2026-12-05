/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.music.CatalogRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals

class MetadataRepositoryPostgresTest {
    @Test
    fun `artist track list returns a local track once when credit has both artist roles`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }
        val artistId = UUID.randomUUID()
        val trackId = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val identityKey = "test:artist:$artistId"
        val repository = MetadataRepository(dataSource, CatalogRepository(dataSource))

        try {
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    connection.prepareStatement("INSERT INTO metadata_artists(id, identity_key, name) VALUES (?, ?, ?)").use {
                        it.setObject(1, artistId)
                        it.setString(2, identityKey)
                        it.setString(3, "Dual Credit Regression Artist")
                        it.executeUpdate()
                    }
                    connection.prepareStatement(
                        """INSERT INTO tracks(id, relative_path, title, artist, album, album_artist, mime_type, extension,
                            file_size, modified_ms, source_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    ).use {
                        it.setString(1, trackId)
                        it.setString(2, "metadata-test/$trackId.flac")
                        it.setString(3, "Dual Credit Regression Track")
                        it.setString(4, "Dual Credit Regression Artist")
                        it.setString(5, "Metadata Test")
                        it.setString(6, "Dual Credit Regression Artist")
                        it.setString(7, "audio/flac")
                        it.setString(8, "flac")
                        it.setLong(9, 1)
                        it.setLong(10, 1)
                        it.setString(11, "test-revision")
                        it.executeUpdate()
                    }
                    connection.prepareStatement(
                        "INSERT INTO metadata_track_artists(track_id, artist_id, credit, role, position) VALUES (?, ?, ?, ?, 0)",
                    ).use { statement ->
                        listOf("ARTIST", "ALBUM_ARTIST").forEach { role ->
                            statement.setString(1, trackId)
                            statement.setObject(2, artistId)
                            statement.setString(3, "Dual Credit Regression Artist")
                            statement.setString(4, role)
                            statement.addBatch()
                        }
                        statement.executeBatch()
                    }
                    connection.commit()
                } catch (failure: Throwable) {
                    connection.rollback()
                    throw failure
                } finally {
                    connection.autoCommit = true
                }
            }

            val tracks = repository.artistTracks(artistId, limit = 20, offset = 0)

            assertEquals(listOf(trackId), tracks.map { it.id })
            assertEquals(setOf("ARTIST", "ALBUM_ARTIST"), tracks.single().credits.map { it.role }.toSet())
        } finally {
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM tracks WHERE id = ?").use {
                    it.setString(1, trackId)
                    it.executeUpdate()
                }
                connection.prepareStatement("DELETE FROM metadata_artists WHERE id = ?").use {
                    it.setObject(1, artistId)
                    it.executeUpdate()
                }
            }
        }
    }
}
