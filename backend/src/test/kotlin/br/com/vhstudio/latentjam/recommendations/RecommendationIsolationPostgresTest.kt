/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import br.com.vhstudio.latentjam.AppConfig
import br.com.vhstudio.latentjam.Database
import br.com.vhstudio.latentjam.MetadataConfig
import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.HistoryRequest
import br.com.vhstudio.latentjam.music.PlaylistRequest
import br.com.vhstudio.latentjam.music.PreferencesRequest
import br.com.vhstudio.latentjam.music.UserMusicRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecommendationIsolationPostgresTest {
    @Test
    fun `recommendation snapshots feedback and idempotent playback events remain user scoped`() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")
        assumeTrue(!jdbcUrl.isNullOrBlank(), "Set LATENTJAM_TEST_DATABASE_URL to run PostgreSQL integration tests")
        val cache = Files.createTempDirectory("latentjam-recommendation-test-")
        val config = AppConfig(
            host = "127.0.0.1", port = 0, jdbcUrl = jdbcUrl,
            databaseUser = System.getenv("LATENTJAM_TEST_DATABASE_USER") ?: "postgres",
            databasePassword = System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD") ?: "postgres",
            musicRoot = cache, jwtSecret = ByteArray(32) { 7 }, ownerBootstrapToken = null, secureCookies = false,
            indexBatchSize = 1, webRoot = cache,
            metadata = MetadataConfig(
                enabled = false, musicBrainzEnabled = false,
                musicBrainzUserAgent = "LatentJamWebTest/1.0 (https://example.org/latentjam)",
                coverArtArchiveEnabled = false, wikidataEnabled = false, wikipediaEnabled = false,
                wikipediaLanguage = "en", wikimediaCommonsEnabled = false, wikimediaMaxResults = 1,
                wikimediaMinImageWidth = 1, wikimediaMaxDownloadBytes = 1024, audioDbEnabled = false,
                audioDbApiKey = null, lastFmEnabled = false, lastFmApiKey = null, fanartEnabled = false,
                fanartApiKey = null, acoustIdEnabled = false, acoustIdApiKey = null, acoustIdUserKey = null,
                workerConcurrency = 1, cachePath = cache, language = "en", autoEnrich = false,
                requestTimeoutSeconds = 5,
            ),
        )
        Database(config).use { database ->
            database.migrate()
            val source = database.dataSource
            val catalog = CatalogRepository(source)
            val userMusic = UserMusicRepository(source)
            val repository = RecommendationRepository(source)
            val userA = UUID.randomUUID()
            val userB = UUID.randomUUID()
            val trackA = UUID.randomUUID().toString().replace("-", "").padEnd(64, 'a').take(64)
            val trackB = UUID.randomUUID().toString().replace("-", "").padEnd(64, 'b').take(64)
            insertUser(source, userA, "recommendation-a-${userA.toString().take(8)}")
            insertUser(source, userB, "recommendation-b-${userB.toString().take(8)}")
            insertTrack(source, trackA)
            insertTrack(source, trackB)
            val existingTracks = catalog.allAvailable()
            val legacyTrackIds = setOf(trackA, trackB)
            assertTrue(catalog.recentlyAdded().none { it.id in legacyTrackIds }, "legacy catalog entries without a real catalogued timestamp are not new additions")
            val recentTrackId = UUID.randomUUID().toString().replace("-", "").padEnd(64, 'c').take(64)
            val newTrack = existingTracks.first().copy(
                id = recentTrackId, relativePath = "$recentTrackId.flac", title = "Recently added test track",
                sourceRevision = "recent-test",
            )
            catalog.reconcile(existingTracks + newTrack)
            val recentTrackIds = catalog.recentlyAdded(100).map { it.id }
            assertTrue(recentTrackId in recentTrackIds)
            assertTrue(recentTrackIds.none { it in legacyTrackIds })
            val now = Instant.now().toEpochMilli()
            val eventId = UUID.randomUUID().toString()
            repeat(2) {
                userMusic.recordPlay(userA, HistoryRequest(
                    eventId = eventId, trackId = trackA, startedAtMs = now, playedMs = 190_000, durationMs = 200_000,
                    completed = true, startKind = "PICK", surface = "FOR_YOU",
                ))
            }
            val heartbeatEvent = UUID.randomUUID().toString()
            val heartbeatStart = now + 1_000
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = 0, durationMs = 200_000,
                completed = false, startKind = "PICK", surface = "FOR_YOU",
            ))
            val revisionAfterStart = profileRevision(source, userA)
            listOf(10_000L, 30_000L).forEach { playedMs -> userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = playedMs, durationMs = 200_000,
                completed = false, startKind = "PICK", surface = "FOR_YOU",
            )) }
            assertEquals(revisionAfterStart, profileRevision(source, userA), "playback heartbeats must not reschedule acoustic profile builds")
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = 40_000, durationMs = 200_000,
                completed = false, startKind = "PICK", surface = "FOR_YOU",
            ))
            assertEquals(revisionAfterStart + 1, profileRevision(source, userA), "crossing 20% listened should invalidate once")
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = 50_000, durationMs = 200_000,
                completed = false, startKind = "PICK", surface = "FOR_YOU",
            ))
            assertEquals(revisionAfterStart + 1, profileRevision(source, userA), "later heartbeats above the listening threshold must not invalidate again")
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = 200_000, durationMs = 200_000,
                completed = true, startKind = "PICK", surface = "FOR_YOU",
            ))
            assertEquals(revisionAfterStart + 2, profileRevision(source, userA), "completion should invalidate the profile once")
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = heartbeatEvent, trackId = trackB, startedAtMs = heartbeatStart, playedMs = 200_000, durationMs = 200_000,
                completed = true, startKind = "PICK", surface = "FOR_YOU",
            ))
            assertEquals(revisionAfterStart + 2, profileRevision(source, userA), "replaying an identical terminal event must be idempotent")
            userMusic.setFavorite(userA, trackA, true)
            userMusic.createPlaylist(userA, PlaylistRequest("Private selection", listOf(trackA)), catalog)

            val draft = RecommendationSetDraft(
                kind = "SMART_MIX", stableKey = "world:$trackA", title = "Local Mix", description = "test",
                personalized = true, context = "user-scoped", trackIds = listOf(trackA), refreshAt = Instant.now().plusSeconds(3600),
            )
            val currentWeek = "2026-W50"
            repository.persistSnapshot(userA, repository.profileState(userA).revision, "{\"personalized\":true}", "library-test", currentWeek, listOf(draft))

            assertEquals(1, source.connection.use { connection ->
                connection.prepareStatement("SELECT count(*) FROM play_history WHERE user_id=? AND event_id=?").use {
                    it.setObject(1, userA); it.setObject(2, UUID.fromString(eventId))
                    it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
                }
            })
            assertEquals(1, repository.sets(userA).size)
            assertTrue(repository.sets(userB).isEmpty())
            assertNull(repository.set(userB, draft.id))

            repository.saveFeedback(userA, trackB, "NOT_INTERESTED")
            assertEquals("NOT_INTERESTED", repository.feedback(userA)[trackB])
            assertFalse(trackB in repository.feedback(userB))

            val library = catalog.allAvailable()
            val inputsA = userMusic.smartInputs(userA, library)
            val inputsB = userMusic.smartInputs(userB, library)
            assertTrue(inputsA.learningEnabled)
            assertTrue(inputsA.history.any { it.trackId.value == trackA })
            assertTrue(trackA in inputsA.favoriteTrackIds)
            assertTrue(trackA in inputsA.playlistTrackIds)
            assertTrue(inputsB.history.isEmpty())
            assertTrue(inputsB.favoriteTrackIds.isEmpty())
            assertTrue(inputsB.playlistTrackIds.isEmpty())
            assertEquals(0, RecommendationRepository(source).sets(userB).size)

            val revisionBeforePlaybackPreferences = profileRevision(source, userA)
            userMusic.savePreferences(userA, PreferencesRequest(false, 5, true))
            assertEquals(revisionBeforePlaybackPreferences, profileRevision(source, userA), "crossfade preference changes do not affect musical taste")
            userMusic.savePreferences(userA, PreferencesRequest(true, 5, false))
            assertEquals(revisionBeforePlaybackPreferences + 1, profileRevision(source, userA), "learning preference changes should invalidate the profile")
            val disabled = userMusic.smartInputs(userA, library)
            assertFalse(disabled.learningEnabled)
            assertTrue(disabled.history.isEmpty())
            assertTrue(disabled.favoriteTrackIds.isEmpty())
            assertTrue(disabled.playlists.isEmpty())
            assertTrue(disabled.playlistTrackIds.isEmpty())

            val revisionWithLearningDisabled = profileRevision(source, userA)
            val disabledLearningEvent = UUID.randomUUID().toString()
            userMusic.recordPlay(userA, HistoryRequest(
                eventId = disabledLearningEvent, trackId = trackA, startedAtMs = now + 200_000,
                playedMs = 200_000, durationMs = 200_000, completed = true, startKind = "PICK", surface = "FOR_YOU",
            ))
            assertEquals(
                revisionWithLearningDisabled, profileRevision(source, userA),
                "playback while learning is disabled must not schedule a profile rebuild",
            )
            assertEquals(1, source.connection.use { connection ->
                connection.prepareStatement("SELECT count(*) FROM play_history WHERE user_id=? AND event_id=?").use {
                    it.setObject(1, userA); it.setObject(2, UUID.fromString(disabledLearningEvent))
                    it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
                }
            }, "playback history remains persisted when saving history is enabled")
            userMusic.savePreferences(userA, PreferencesRequest(true, 5, true))
            assertEquals(revisionWithLearningDisabled + 1, profileRevision(source, userA), "reenabling learning should invalidate the profile once")
        }
        Files.deleteIfExists(cache)
    }

    private fun insertUser(source: javax.sql.DataSource, id: UUID, username: String) = source.connection.use { connection ->
        connection.prepareStatement("INSERT INTO users(id,username,password_hash,role) VALUES (?,?,'test-hash','MEMBER')").use {
            it.setObject(1, id); it.setString(2, username); it.executeUpdate()
        }
        connection.prepareStatement("INSERT INTO user_preferences(user_id,learn_from_habits,save_history) VALUES (?,TRUE,TRUE)").use {
            it.setObject(1, id); it.executeUpdate()
        }
    }

    private fun insertTrack(source: javax.sql.DataSource, id: String) = source.connection.use { connection ->
        connection.prepareStatement(
            """INSERT INTO tracks(id,relative_path,title,mime_type,extension,file_size,modified_ms,source_revision,local_metadata,local_metadata_scanned,catalogued_at)
               VALUES (?, ?, 'test track', 'audio/flac', 'flac', 1000, 1, 'test', '{}'::jsonb, TRUE, NULL)""",
        ).use { it.setString(1, id); it.setString(2, "$id.flac"); it.executeUpdate() }
    }

    private fun profileRevision(source: javax.sql.DataSource, userId: UUID): Long = source.connection.use { connection ->
        connection.prepareStatement("SELECT revision FROM user_taste_profiles WHERE user_id=?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
        }
    }
}
