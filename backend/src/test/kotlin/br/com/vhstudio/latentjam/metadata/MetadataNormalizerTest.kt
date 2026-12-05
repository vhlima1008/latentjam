/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.music.TrackRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetadataNormalizerTest {
    @Test
    fun `normalizes unicode punctuation and whitespace only for lookup`() {
        assertEquals("bjork featuring sigur ros", MetadataNormalizer.key("  Björk—Featuring   Sigur Rós "))
        assertEquals("Björk—Featuring Sigur Rós", MetadataNormalizer.display("  Björk—Featuring   Sigur Rós "))
    }

    @Test
    fun `accepts only well formed external identifiers`() {
        assertEquals("12345678-1234-1234-1234-123456789abc", MetadataNormalizer.validMbid("12345678-1234-1234-1234-123456789ABC"))
        assertNull(MetadataNormalizer.validMbid("../12345678-1234-1234-1234-123456789abc"))
        assertEquals("USABC1234567", MetadataNormalizer.validIsrc("us-abc-12-34567"))
        assertNull(MetadataNormalizer.validIsrc("not-an-isrc"))
        assertEquals("Q42", MetadataNormalizer.validWikidataId("q42"))
        assertNull(MetadataNormalizer.validWikidataId("Q0"))
    }

    @Test
    fun `preserves partial dates without making up precision`() {
        assertEquals("1987", MetadataNormalizer.partialDate("1987"))
        assertEquals("1987-06", MetadataNormalizer.partialDate("1987-06"))
        assertEquals("1987-06-12", MetadataNormalizer.partialDate("1987-06-12"))
        assertNull(MetadataNormalizer.partialDate("1987-13"))
        assertNull(MetadataNormalizer.partialDate("1987-02-30"))
    }

    @Test
    fun `provider descriptions become plain text and scripts are removed`() {
        assertEquals("Artist & album", MetadataNormalizer.plainText("<p>Artist &amp; album</p><script>alert(1)</script>"))
    }

    @Test
    fun `exact recording id is strong evidence but conflicting release needs review`() {
        val track = track(localMetadata = LocalTrackMetadata(
            recordingMbid = "12345678-1234-1234-1234-123456789abc",
            releaseMbid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
        ))
        val candidate = candidate(
            releaseIds = listOf("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"),
        )

        val score = MetadataMatchScorer.score(track, candidate, "RECORDING_MBID")

        assertEquals(1.0, score.score)
        assertEquals("NEEDS_REVIEW", score.status)
        assertEquals("conflict", score.evidence["releaseMbid"])
    }

    @Test
    fun `exact isrc resolves a recording when title and artist agree`() {
        val track = track(localMetadata = LocalTrackMetadata(isrcs = listOf("US-ABC-12-34567")))
        val score = MetadataMatchScorer.score(track, candidate(isrcs = setOf("USABC1234567")), "ISRC")

        assertEquals("MATCHED", score.status)
        assertEquals("ISRC", score.method)
        assertEquals("exact", score.evidence["isrc"])
    }

    @Test
    fun `version mismatch is never a high confidence textual match`() {
        val score = MetadataMatchScorer.score(track(title = "Song (Live)"), candidate(title = "Song"), "TEXT")

        assertFalse(score.status == "MATCHED")
        assertEquals("0.000", score.evidence["version"])
    }

    @Test
    fun `artist and duration disagreement do not auto resolve homonymous recording`() {
        val score = MetadataMatchScorer.score(
            track(title = "Stay", artist = "Artist A", album = "First Album", durationMs = 180_000),
            candidate(title = "Stay", artist = "Artist B", album = "Second Album", durationMs = 240_000),
            "TEXT",
        )

        assertTrue(score.score < 0.92)
        assertTrue(score.status != "MATCHED")
    }

    private fun track(
        title: String = "Song",
        artist: String? = "Artist",
        album: String? = "Album",
        durationMs: Long? = 180_000,
        localMetadata: LocalTrackMetadata = LocalTrackMetadata(),
    ) = TrackRecord(
        id = "a".repeat(64), relativePath = "album/song.flac", title = title, artist = artist, album = album,
        albumArtist = artist, genre = null, year = null, trackNumber = null, discNumber = null, durationMs = durationMs,
        mimeType = "audio/flac", extension = "flac", fileSize = 1000, modifiedMs = 1,
        sourceRevision = "revision", coverAvailable = false, localMetadata = localMetadata, localMetadataScanned = true,
    )

    private fun candidate(
        title: String = "Song",
        artist: String? = "Artist",
        album: String? = "Album",
        durationMs: Long? = 180_000,
        isrcs: Set<String> = emptySet(),
        releaseIds: List<String> = emptyList(),
    ) = RecordingCandidate(
        id = "12345678-1234-1234-1234-123456789abc", title = title, artistCredit = artist,
        albumTitle = album, durationMs = durationMs, isrcs = isrcs, releaseIds = releaseIds,
    )
}
