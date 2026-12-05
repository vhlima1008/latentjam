/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.TrackRecord
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals

class MetadataRepositoryPostgresTest {
    @Test
    fun `track artwork falls back to artwork from its linked album`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }
        val suffix = UUID.randomUUID().toString()
        val artist = "Artwork Fallback Test $suffix"
        val album = "Album Artwork Fallback Test $suffix"
        val artistKey = "artist:${MetadataNormalizer.key(artist)}"
        val artistId = UUID.nameUUIDFromBytes(artistKey.toByteArray(Charsets.UTF_8))
        val trackId = "${UUID.randomUUID()}${UUID.randomUUID()}".replace("-", "")
        val record = TrackRecord(
            id = trackId,
            relativePath = "metadata-test/artwork-fallback-$suffix.mp3",
            title = "Track without embedded art",
            artist = artist,
            album = album,
            albumArtist = artist,
            genre = null,
            year = null,
            trackNumber = 1,
            discNumber = 1,
            durationMs = 180_000,
            mimeType = "audio/mpeg",
            extension = "mp3",
            fileSize = 10,
            modifiedMs = 1,
            sourceRevision = "fixture-$suffix",
            coverAvailable = false,
            localMetadataScanned = true,
        )
        val repository = MetadataRepository(dataSource, CatalogRepository(dataSource))
        var albumId: UUID? = null

        try {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """INSERT INTO tracks(id, relative_path, title, artist, album, album_artist, mime_type, extension,
                        file_size, modified_ms, source_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ).use {
                    it.setString(1, record.id)
                    it.setString(2, record.relativePath)
                    it.setString(3, record.title)
                    it.setString(4, record.artist)
                    it.setString(5, record.album)
                    it.setString(6, record.albumArtist)
                    it.setString(7, record.mimeType)
                    it.setString(8, record.extension)
                    it.setLong(9, record.fileSize)
                    it.setLong(10, record.modifiedMs)
                    it.setString(11, record.sourceRevision)
                    it.executeUpdate()
                }
            }
            repository.syncLocalCatalog(listOf(record))
            dataSource.connection.use { connection ->
                connection.prepareStatement("SELECT album_id FROM metadata_track_details WHERE track_id=?").use {
                    it.setString(1, trackId)
                    it.executeQuery().use { rows -> check(rows.next()); albumId = rows.getObject(1, UUID::class.java) }
                }
            }
            val artId = repository.saveArtwork(ArtworkRecord(
                entityType = "ALBUM", entityId = requireNotNull(albumId).toString(), artworkType = "COVER", provider = "TEST",
                externalId = suffix, imageUrl = "https://images.example.test/$suffix.jpg", mimeType = "image/jpeg", primary = true,
            ))

            val coverUrls = repository.coverArtworkUrls(listOf(trackId))
            val details = repository.track(trackId)

            assertEquals("/api/artwork/$artId", coverUrls[trackId])
            assertEquals(artId.toString(), details?.artwork?.id)
            assertEquals("COVER", details?.artwork?.type)
        } finally {
            albumId?.let { id ->
                dataSource.connection.use { connection ->
                    connection.prepareStatement("DELETE FROM metadata_artwork WHERE entity_type='ALBUM' AND entity_id=? AND provider='TEST'").use {
                        it.setString(1, id.toString()); it.executeUpdate()
                    }
                }
            }
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM tracks WHERE id=?").use { it.setString(1, trackId); it.executeUpdate() }
                albumId?.let { id -> connection.prepareStatement("DELETE FROM metadata_albums WHERE id=?").use { it.setObject(1, id); it.executeUpdate() } }
                connection.prepareStatement("DELETE FROM metadata_artists WHERE id=?").use { it.setObject(1, artistId); it.executeUpdate() }
            }
        }
    }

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

    @Test
    fun `local catalog preserves two files with the same album track number`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }
        val suffix = UUID.randomUUID().toString()
        val artist = "Duplicate Position Test $suffix"
        val album = "Repeated Track Number $suffix"
        val artistKey = "artist:${MetadataNormalizer.key(artist)}"
        val albumKey = "album:${MetadataNormalizer.key(album)}|${MetadataNormalizer.key(artist)}"
        val artistId = UUID.nameUUIDFromBytes(artistKey.toByteArray(Charsets.UTF_8))
        val albumId = UUID.nameUUIDFromBytes(albumKey.toByteArray(Charsets.UTF_8))
        val trackIds = List(2) { "${UUID.randomUUID()}${UUID.randomUUID()}".replace("-", "") }
        val records = trackIds.mapIndexed { index, id ->
            TrackRecord(
                id = id,
                relativePath = "metadata-test/duplicate-position-$suffix-$index.mp3",
                title = "Same numbered track $index",
                artist = artist,
                album = album,
                albumArtist = artist,
                genre = "Rock",
                year = 2000,
                trackNumber = 5,
                discNumber = 1,
                durationMs = 180_000,
                mimeType = "audio/mpeg",
                extension = "mp3",
                fileSize = 10,
                modifiedMs = 1,
                sourceRevision = "fixture-$suffix-$index",
                coverAvailable = false,
                localMetadataScanned = true,
            )
        }
        val repository = MetadataRepository(dataSource, CatalogRepository(dataSource))

        try {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """INSERT INTO tracks(id, relative_path, title, artist, album, album_artist, mime_type, extension,
                        file_size, modified_ms, source_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ).use { statement ->
                    records.forEach { track ->
                        statement.setString(1, track.id)
                        statement.setString(2, track.relativePath)
                        statement.setString(3, track.title)
                        statement.setString(4, track.artist)
                        statement.setString(5, track.album)
                        statement.setString(6, track.albumArtist)
                        statement.setString(7, track.mimeType)
                        statement.setString(8, track.extension)
                        statement.setLong(9, track.fileSize)
                        statement.setLong(10, track.modifiedMs)
                        statement.setString(11, track.sourceRevision)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
            }

            repository.syncLocalCatalog(records)

            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "SELECT count(*)::int, count(DISTINCT position)::int FROM metadata_album_tracks WHERE album_id = ?",
                ).use { statement ->
                    statement.setObject(1, albumId)
                    statement.executeQuery().use { rows ->
                        check(rows.next())
                        assertEquals(2, rows.getInt(1))
                        assertEquals(1, rows.getInt(2))
                    }
                }
            }
        } finally {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """DELETE FROM metadata_sources WHERE (entity_type='TRACK' AND entity_id=ANY(?::text[]))
                        OR (entity_type='ALBUM' AND entity_id=?) OR (entity_type='ARTIST' AND entity_id=?)""",
                ).use {
                    it.setArray(1, connection.createArrayOf("text", trackIds.toTypedArray()))
                    it.setString(2, albumId.toString())
                    it.setString(3, artistId.toString())
                    it.executeUpdate()
                }
                connection.prepareStatement("DELETE FROM tracks WHERE id = ANY(?::text[])").use {
                    it.setArray(1, connection.createArrayOf("text", trackIds.toTypedArray()))
                    it.executeUpdate()
                }
                connection.prepareStatement("DELETE FROM metadata_albums WHERE id = ?").use {
                    it.setObject(1, albumId)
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
