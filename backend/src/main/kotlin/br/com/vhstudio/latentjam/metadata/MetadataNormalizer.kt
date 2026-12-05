/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.music.TrackRecord
import java.text.Normalizer
import java.util.Locale

internal object MetadataNormalizer {
    private val mbidPattern = Regex("(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val isrcPattern = Regex("(?i)^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")
    private val entityIdPattern = Regex("(?i)^Q[1-9][0-9]*$")

    fun display(value: String?): String? = value
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf(String::isNotEmpty)

    fun key(value: String?): String = Normalizer.normalize(display(value).orEmpty(), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    fun validMbid(value: String?): String? = value?.trim()?.lowercase(Locale.ROOT)?.takeIf(mbidPattern::matches)

    fun validIsrc(value: String?): String? = value?.filterNot { it.isWhitespace() || it == '-' }?.uppercase(Locale.ROOT)
        ?.takeIf(isrcPattern::matches)

    fun validWikidataId(value: String?): String? = value?.trim()?.uppercase(Locale.ROOT)?.takeIf(entityIdPattern::matches)

    fun splitValues(value: String?): List<String> = value.orEmpty()
        .split(Regex("[\\u0000;\\n|]+"))
        .mapNotNull(::display)
        .distinctBy(::key)

    fun partialDate(value: String?): String? {
        val normalized = value?.trim()?.replace('/', '-')?.takeIf(String::isNotEmpty) ?: return null
        return when {
            Regex("^\\d{4}$").matches(normalized) -> normalized
            Regex("^\\d{4}-\\d{2}$").matches(normalized) && normalized.substring(5, 7).toInt() in 1..12 -> normalized
            Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(normalized) -> runCatching { java.time.LocalDate.parse(normalized) }.getOrNull()?.toString()
            else -> null
        }
    }

    fun year(value: String?): Int? = partialDate(value)?.take(4)?.toIntOrNull()

    /** The API returns descriptions as plain text so provider markup cannot become stored XSS. */
    fun plainText(value: String?, maxLength: Int = 12_000): String? {
        val text = value.orEmpty()
            .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?i)<br\\s*/?>|</p>|</div>|</li>"), " ")
            .replace(Regex("<[^>]*>"), " ")
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxLength)
        return text.takeIf(String::isNotEmpty)
    }

    fun localArtistKey(track: TrackRecord): String? = display(track.albumArtist ?: track.artist)?.let { "artist:${key(it)}" }

    fun localAlbumKey(track: TrackRecord): String? = display(track.album)?.let { album ->
        val releaseId = validMbid(track.localMetadata.releaseMbid)
        if (releaseId != null) "release:$releaseId" else "album:${key(album)}|${key(track.albumArtist ?: track.artist)}"
    }
}

internal data class RecordingCandidate(
    val id: String,
    val title: String,
    val artistCredit: String?,
    val albumTitle: String?,
    val durationMs: Long?,
    val isrcs: Set<String>,
    val releaseId: String? = null,
    val releaseGroupId: String? = null,
    val releaseTrackId: String? = null,
    val artistIds: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val composers: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val releaseIds: List<String> = emptyList(),
    val workMbids: List<String> = emptyList(),
)

internal data class MatchScore(
    val score: Double,
    val status: String,
    val method: String,
    val evidence: Map<String, String>,
)

internal object MetadataMatchScorer {
    fun score(track: TrackRecord, candidate: RecordingCandidate, method: String): MatchScore {
        val local = track.localMetadata
        val localMbid = MetadataNormalizer.validMbid(local.recordingMbid)
        val localReleaseMbid = MetadataNormalizer.validMbid(local.releaseMbid)
        val localIsrcs = local.isrcs.mapNotNull(MetadataNormalizer::validIsrc).toSet()
        val candidateIsrcs = candidate.isrcs.mapNotNull(MetadataNormalizer::validIsrc).toSet()
        val title = similarity(track.title, candidate.title)
        val artist = similarity(track.artist, candidate.artistCredit)
        val album = similarity(track.album, candidate.albumTitle)
        val duration = durationSimilarity(track.durationMs, candidate.durationMs)
        val version = versionSimilarity(track.title, candidate.title)

        val evidence = linkedMapOf(
            "title" to "%.3f".format(Locale.ROOT, title),
            "artist" to "%.3f".format(Locale.ROOT, artist),
            "album" to "%.3f".format(Locale.ROOT, album),
            "duration" to "%.3f".format(Locale.ROOT, duration),
            "version" to "%.3f".format(Locale.ROOT, version),
        )
        val strongId = localMbid != null && localMbid == MetadataNormalizer.validMbid(candidate.id)
        val isrcMatch = localIsrcs.intersect(candidateIsrcs).isNotEmpty()
        val score = when {
            strongId && title >= 0.72 && (artist >= 0.55 || track.artist == null) -> 1.0
            isrcMatch && title >= 0.72 && (artist >= 0.55 || track.artist == null) -> 0.98
            else -> {
                var weighted = 0.42 * title + 0.06 * version
                var total = 0.48
                if (track.artist != null && candidate.artistCredit != null) { weighted += 0.28 * artist; total += 0.28 }
                if (track.album != null && candidate.albumTitle != null) { weighted += 0.12 * album; total += 0.12 }
                if (track.durationMs != null && candidate.durationMs != null) { weighted += 0.12 * duration; total += 0.12 }
                weighted / total
            }
        }.coerceIn(0.0, 1.0)

        val status = when {
            score >= 0.92 && (strongId || isrcMatch || title >= 0.9 && artist >= 0.85 && version >= 0.8) -> "MATCHED"
            score >= 0.62 -> "NEEDS_REVIEW"
            else -> "UNMATCHED"
        }
        if (strongId) evidence["recordingMbid"] = "exact"
        if (isrcMatch) evidence["isrc"] = "exact"
        val releaseMatch = localReleaseMbid != null && (candidate.releaseId == localReleaseMbid || localReleaseMbid in candidate.releaseIds)
        val releaseConflict = localReleaseMbid != null && candidate.releaseIds.isNotEmpty() && !releaseMatch
        if (releaseMatch) evidence["releaseMbid"] = "exact"
        if (releaseConflict) evidence["releaseMbid"] = "conflict"
        val finalStatus = if (releaseConflict && status == "MATCHED") "NEEDS_REVIEW" else status
        return MatchScore(score, finalStatus, if (strongId) "RECORDING_MBID" else if (isrcMatch) "ISRC" else method, evidence)
    }

    fun similarity(left: String?, right: String?): Double {
        val a = MetadataNormalizer.key(left)
        val b = MetadataNormalizer.key(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val longest = maxOf(a.length, b.length)
        if (longest > 160) return 0.0
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) {
                current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + if (a[i] == b[j]) 0 else 1)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return 1.0 - previous[b.length].toDouble() / longest
    }

    private fun durationSimilarity(left: Long?, right: Long?): Double {
        if (left == null || right == null || left <= 0 || right <= 0) return 0.0
        val seconds = kotlin.math.abs(left - right) / 1000.0
        return when {
            seconds <= 1.5 -> 1.0
            seconds >= 20.0 -> 0.0
            else -> 1.0 - (seconds - 1.5) / 18.5
        }
    }

    private fun versionSimilarity(left: String, right: String): Double {
        val versionTerms = setOf("live", "remix", "remaster", "remastered", "acoustic", "demo", "instrumental", "radio edit", "extended", "deluxe", "mono", "stereo")
        val a = versionTerms.filterTo(mutableSetOf()) { term -> MetadataNormalizer.key(left).contains(term) }
        val b = versionTerms.filterTo(mutableSetOf()) { term -> MetadataNormalizer.key(right).contains(term) }
        return if (a == b) 1.0 else 0.0
    }
}
