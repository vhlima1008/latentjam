/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import br.com.vhstudio.latentjam.PostgresTestSchema
import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.TrackRecord
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import javax.imageio.ImageIO
import java.awt.image.BufferedImage
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataRepositoryPostgresTest {
    @Test
    fun `Commons artwork is validated stored locally and retains source attribution`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")
        PostgresTestSchema.migrateIfConfigured()

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }
        val cachePath = Files.createTempDirectory("latentjam-commons-artwork-test-")
        val repository = MetadataRepository(dataSource, CatalogRepository(dataSource))
        val config = MetadataConfig(
            enabled = true,
            musicBrainzEnabled = true,
            musicBrainzUserAgent = "LatentJamWebTest/1.0 (https://example.org/latentjam)",
            coverArtArchiveEnabled = true,
            wikidataEnabled = true,
            wikipediaEnabled = true,
            wikipediaLanguage = "en",
            wikimediaCommonsEnabled = true,
            wikimediaMaxResults = 20,
            wikimediaMinImageWidth = 500,
            wikimediaMaxDownloadBytes = 15 * 1024 * 1024,
            audioDbEnabled = false,
            audioDbApiKey = null,
            lastFmEnabled = false,
            lastFmApiKey = null,
            fanartEnabled = false,
            fanartApiKey = null,
            acoustIdEnabled = false,
            acoustIdApiKey = null,
            acoustIdUserKey = null,
            workerConcurrency = 1,
            cachePath = cachePath,
            language = "en",
            autoEnrich = false,
            requestTimeoutSeconds = 5,
        )
        val artworkService = ArtworkService(config, MetadataHttpClient(config, repository, ProviderHealth(repository)), repository)
        val entityId = UUID.randomUUID().toString()
        val invalidEntityId = UUID.randomUUID().toString()
        val pngBytes = ByteArrayOutputStream().use { output ->
            ImageIO.write(BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", output)
            output.toByteArray()
        }
        val image = CommonsImage(
            filename = "LatentJam Test Artist portrait.png",
            imageUrl = URI.create("https://upload.wikimedia.org/wikipedia/commons/test.png"),
            pageUrl = "https://commons.wikimedia.org/wiki/File:LatentJam_Test_Artist_portrait.png",
            thumbnailUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/test.png",
            mimeType = "image/png",
            width = 32,
            height = 32,
            creator = "Test Photographer",
            credit = "Test credit",
            license = "CC BY 4.0",
            licenseUrl = "https://creativecommons.org/licenses/by/4.0/",
            attribution = "Test Photographer; Test credit",
            reusable = true,
        )

        try {
            val saved = assertNotNull(artworkService.saveCommons(
                "ARTIST", entityId, "PHOTO", image,
                ImagePayload(pngBytes, "image/png", URI.create("https://upload.wikimedia.org/wikipedia/commons/test.png")),
                0.91,
            ))
            assertEquals("WIKIMEDIA_COMMONS", saved.provider)
            assertEquals("CC BY 4.0", saved.license)
            assertEquals("Test Photographer; Test credit", saved.attribution)
            assertTrue(saved.storageAllowed)

            val stored = assertNotNull(repository.artworkAsset(UUID.fromString(saved.id)))
            val relativePath = assertNotNull(stored.relativePath)
            assertTrue(stored.storageAllowed)
            assertContentEquals(pngBytes, Files.readAllBytes(cachePath.resolve(relativePath)))
            assertEquals(
                MessageDigest.getInstance("SHA-256").digest(pngBytes).joinToString("") { "%02x".format(it) },
                stored.sha256,
            )
            dataSource.connection.use { connection ->
                connection.prepareStatement("SELECT source_url, license, attribution, storage_allowed FROM metadata_sources WHERE entity_type='ARTIST' AND entity_id=? AND field_name='artwork'").use {
                    it.setString(1, entityId)
                    it.executeQuery().use { rows ->
                        assertTrue(rows.next())
                        assertEquals(image.pageUrl, rows.getString(1))
                        assertEquals("CC BY 4.0", rows.getString(2))
                        assertEquals(image.attribution, rows.getString(3))
                        assertTrue(rows.getBoolean(4))
                    }
                }
            }

            assertFailsWith<IOException> {
                artworkService.saveCommons(
                    "ARTIST", invalidEntityId, "PHOTO", image.copy(filename = "invalid.png"),
                    ImagePayload(byteArrayOf(1, 2, 3), "image/png", URI.create("https://upload.wikimedia.org/wikipedia/commons/test.png")),
                    0.91,
                )
            }
            assertNull(repository.artworkForEntity("ARTIST", invalidEntityId, "PHOTO"))
        } finally {
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM metadata_sources WHERE entity_type='ARTIST' AND entity_id IN (?,?)").use {
                    it.setString(1, entityId); it.setString(2, invalidEntityId); it.executeUpdate()
                }
                connection.prepareStatement("DELETE FROM metadata_artwork WHERE entity_type='ARTIST' AND entity_id IN (?,?)").use {
                    it.setString(1, entityId); it.setString(2, invalidEntityId); it.executeUpdate()
                }
            }
            Files.walk(cachePath).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun `track artwork falls back to its linked album before artist photo`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")
        PostgresTestSchema.migrateIfConfigured()

        val dataSource = PGSimpleDataSource().apply {
            setURL(jdbcUrl)
            System.getenv("LATENTJAM_TEST_DATABASE_USER")?.let(::setUser)
            System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD")?.let(::setPassword)
        }
        // Keep the query fixture punctuation-free: the repository's current SQL search
        // folds accents but does not yet fold punctuation like MetadataNormalizer.key.
        val suffix = UUID.randomUUID().toString().replace("-", "")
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
        var albumArtId: UUID? = null
        var artistArtId: UUID? = null
        var trackArtId: UUID? = null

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
            albumArtId = repository.saveArtwork(ArtworkRecord(
                entityType = "ALBUM", entityId = requireNotNull(albumId).toString(), artworkType = "COVER", provider = "TEST",
                externalId = suffix, imageUrl = "https://images.example.test/$suffix.jpg", mimeType = "image/jpeg", primary = true,
            ))
            artistArtId = repository.saveArtwork(ArtworkRecord(
                entityType = "ARTIST", entityId = artistId.toString(), artworkType = "PHOTO", provider = "TEST",
                externalId = suffix, imageUrl = "https://images.example.test/$suffix-artist.jpg", mimeType = "image/jpeg", primary = true,
            ))
            assertTrue(repository.trackHasAlbum(trackId))
            assertTrue(repository.hasResolvedRealArtwork("ARTIST", artistId.toString()))
            assertTrue(repository.hasResolvedRealArtwork("ALBUM", requireNotNull(albumId).toString()))
            assertTrue(repository.missingArtworkFallbackTargets().none {
                (it.entityType == "ARTIST" && it.entityId == artistId.toString()) ||
                    (it.entityType == "ALBUM" && it.entityId == albumId.toString())
            })

            val coverUrls = repository.coverArtworkUrls(listOf(trackId))
            val details = repository.track(trackId)

            assertTrue(coverUrls[trackId]?.startsWith("/api/artwork/$albumArtId?rev=") == true)
            assertEquals(albumArtId.toString(), details?.artwork?.id)
            assertEquals("COVER", details?.artwork?.type)
            assertEquals("INHERITED", details?.artwork?.state)
            assertEquals("ALBUM", details?.artwork?.sourceEntityType)
            assertTrue(!details?.artwork?.alternatives.isNullOrEmpty())
            val artistPhoto = repository.artists(artist, 10, 0).single().artwork
            assertEquals("REAL", artistPhoto?.state)
            assertEquals("ARTIST", artistPhoto?.sourceEntityType)

            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, artistArtId); it.executeUpdate() }
            }
            artistArtId = null
            val artistAlbumArt = repository.artists(artist, 10, 0).single().artwork
            assertEquals("INHERITED", artistAlbumArt?.state)
            assertEquals("ALBUM", artistAlbumArt?.sourceEntityType)
            assertEquals(albumArtId.toString(), repository.track(trackId)?.artwork?.id)
            assertTrue(repository.missingArtworkFallbackTargets().none { it.entityType == "ARTIST" && it.entityId == artistId.toString() })

            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, albumArtId); it.executeUpdate() }
            }
            albumArtId = null
            val emptyTargets = repository.missingArtworkFallbackTargets().filter { it.entityId == artistId.toString() || it.entityId == albumId.toString() || it.entityId == trackId }
            assertTrue(emptyTargets.any { it.entityType == "ARTIST" && it.entityId == artistId.toString() })
            assertTrue(emptyTargets.any { it.entityType == "ALBUM" && it.entityId == albumId.toString() })
            assertTrue(emptyTargets.none { it.entityType == "TRACK" && it.entityId == trackId }, "Album tracks reuse the album fallback")
            artistArtId = repository.saveArtwork(ArtworkRecord(
                entityType = "ARTIST", entityId = artistId.toString(), artworkType = "PHOTO", provider = "TEST",
                externalId = "$suffix-artist-refresh", imageUrl = "https://images.example.test/$suffix-artist-refresh.jpg", mimeType = "image/jpeg", primary = true,
            ))
            assertEquals("INHERITED", repository.track(trackId)?.artwork?.state)
            assertEquals("ARTIST", repository.track(trackId)?.artwork?.sourceEntityType)
            assertEquals("INHERITED", repository.albums(album, null, 10, 0).single().artwork?.state)

            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, artistArtId); it.executeUpdate() }
            }
            artistArtId = null
            assertTrue(!repository.hasResolvedRealArtwork("TRACK", trackId))
            assertTrue(!repository.hasResolvedRealArtwork("ALBUM", requireNotNull(albumId).toString()))
            assertEquals("GENERATED", repository.track(trackId)?.artwork?.state)
            trackArtId = repository.saveArtwork(ArtworkRecord(
                entityType = "TRACK", entityId = trackId, artworkType = "COVER", provider = "TEST",
                externalId = "$suffix-track", imageUrl = "https://images.example.test/$suffix-track.jpg", mimeType = "image/jpeg", primary = true,
            ))
            assertTrue(repository.hasResolvedRealArtwork("ARTIST", artistId.toString()))
            assertTrue(repository.hasResolvedRealArtwork("ALBUM", requireNotNull(albumId).toString()))
            assertEquals("TRACK", repository.track(trackId)?.artwork?.sourceEntityType)
            assertEquals("INHERITED", repository.albums(album, null, 10, 0).single().artwork?.state)
            assertEquals("TRACK", repository.artists(artist, 10, 0).single().artwork?.sourceEntityType)

            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, trackArtId); it.executeUpdate() }
            }
            trackArtId = null
            val artistSummary = repository.artists(artist, 10, 0).single()
            assertEquals("GENERATED", artistSummary.artwork?.state)
            assertEquals("artist-monogram-v4", artistSummary.artwork?.fallback?.templateId)
            assertTrue(!artistSummary.artwork?.fallback?.monogram.isNullOrBlank())
            val albumSummary = repository.albums(album, null, 10, 0).single()
            assertEquals("GENERATED", albumSummary.artwork?.state)
            val standaloneFallback = repository.trackArtworkDescriptors(listOf(trackId)).getValue(trackId)
            assertEquals("GENERATED", standaloneFallback.state)
            assertEquals(album, standaloneFallback.fallback?.title)
            assertEquals(albumSummary.artwork?.paletteId, standaloneFallback.paletteId)
        } finally {
            albumId?.let { id ->
                dataSource.connection.use { connection ->
                    connection.prepareStatement("DELETE FROM metadata_artwork WHERE entity_type='ALBUM' AND entity_id=? AND provider='TEST'").use {
                        it.setString(1, id.toString()); it.executeUpdate()
                    }
                }
            }
            artistArtId?.let { id ->
                dataSource.connection.use { connection ->
                    connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, id); it.executeUpdate() }
                }
            }
            trackArtId?.let { id ->
                dataSource.connection.use { connection ->
                    connection.prepareStatement("DELETE FROM metadata_artwork WHERE id=?").use { it.setObject(1, id); it.executeUpdate() }
                }
            }
            dataSource.connection.use { connection ->
                connection.prepareStatement("DELETE FROM tracks WHERE id=?").use { it.setString(1, trackId); it.executeUpdate() }
                albumId?.let { id -> connection.prepareStatement("DELETE FROM metadata_albums WHERE id=?").use { it.setObject(1, id); it.executeUpdate() } }
                connection.prepareStatement("DELETE FROM metadata_artists WHERE id=?").use { it.setObject(1, artistId); it.executeUpdate() }
                connection.prepareStatement("DELETE FROM metadata_artwork_identity WHERE (entity_type='TRACK' AND entity_id=?) OR (entity_type='ALBUM' AND entity_id=?) OR (entity_type='ARTIST' AND entity_id=?)").use {
                    it.setString(1, trackId); it.setString(2, albumId?.toString()); it.setString(3, artistId.toString()); it.executeUpdate()
                }
            }
        }
    }

    @Test
    fun `artist track list returns a local track once when credit has both artist roles`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")
        PostgresTestSchema.migrateIfConfigured()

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
        PostgresTestSchema.migrateIfConfigured()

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
