/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import io.github.nikitasud.latentjam.smart.SmartHistoryEvent
import io.github.nikitasud.latentjam.smart.cluster.LibraryWorld
import java.time.Instant
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Small, deterministic ranking layer over the original SMART listen/model inputs. */
internal object PersonalTasteScorer {
    /** Combines a caller's acoustic seed with their own taste profile without changing the SMART similarity math. */
    fun combineContextualScores(contextScores: Map<String, Float>, tasteScores: Map<String, Float>): Map<String, Float> {
        val context = normalizePositive(contextScores)
        val taste = normalizePositive(tasteScores)
        if (taste.isEmpty()) return contextScores.filterValues { it > 0f }
        if (context.isEmpty()) return tasteScores.filterValues { it > 0f }
        return (context.keys + taste.keys).associateWith { id ->
            CONTEXT_WEIGHT * (context[id] ?: 0f) + PERSONAL_WEIGHT * (taste[id] ?: 0f)
        }.filterValues { it > 0f }
    }

    fun trackScores(
        history: List<SmartHistoryEvent>,
        favorites: Set<String>,
        playlistTracks: Set<String>,
        feedback: Map<String, String>,
        now: Instant = Instant.now(),
    ): Map<String, Float> {
        val result = HashMap<String, Float>()
        val counts = history.groupingBy { it.trackId.value }.eachCount()
        history.forEach { event ->
            val fraction = event.playedFraction.coerceIn(0f, 1f)
            val positive = when {
                event.completed -> 1.2f
                fraction >= MIN_POSITIVE_LISTEN_FRACTION -> 0.25f + fraction
                else -> 0f
            }
            val earlySkip = if (event.skipped && fraction < EARLY_SKIP_FRACTION) EARLY_SKIP_PENALTY else 0f
            if (positive == 0f && earlySkip == 0f) return@forEach
            val days = ((now.toEpochMilli() - event.startedAtMs).coerceAtLeast(0L) / DAY_MS).toFloat()
            val decay = exp(-LN_2 * days / RECENCY_HALF_LIFE_DAYS)
            val frequency = 1f + ln((counts[event.trackId.value] ?: 1).toFloat()).coerceAtLeast(0f) * FREQUENCY_SCALE
            result[event.trackId.value] = (result[event.trackId.value] ?: 0f) + (positive - earlySkip) * decay * frequency
        }
        favorites.forEach { result[it] = (result[it] ?: 0f) + FAVORITE_WEIGHT }
        playlistTracks.forEach { result[it] = (result[it] ?: 0f) + PLAYLIST_TRACK_WEIGHT }
        feedback.filterValues { it == "LIKE" }.keys.forEach { result[it] = (result[it] ?: 0f) + FEEDBACK_LIKE_WEIGHT }
        feedback.filterValues { it == "NOT_INTERESTED" }.keys.forEach { result[it] = minOf(result[it] ?: 0f, -NOT_INTERESTED_WEIGHT) }
        return result.filterValues { it != 0f }
    }

    fun worldAffinities(worlds: List<LibraryWorld>, trackScores: Map<String, Float>): List<Pair<LibraryWorld, Float>> =
        worlds.mapNotNull { world ->
            val evidence = world.tracks.sumOf { trackScores[it.id.value]?.toDouble() ?: 0.0 }.toFloat()
            if (evidence <= 0f) null else world to evidence / sqrt(world.tracks.size.toFloat().coerceAtLeast(1f))
        }.sortedByDescending { it.second }

    private fun normalizePositive(scores: Map<String, Float>): Map<String, Float> {
        val positives = scores.filterValues { it > 0f }
        val maximum = positives.values.maxOrNull() ?: return emptyMap()
        return positives.mapValues { (_, score) -> (score / maximum).coerceIn(0f, 1f) }
    }

    // Relative contribution for contextual recommendations. A user profile can promote its own neighbors while
    // the requested seed remains the dominant source of relevance. These are rank weights, not model parameters.
    private const val CONTEXT_WEIGHT = 0.55f
    private const val PERSONAL_WEIGHT = 0.45f
    private const val MIN_POSITIVE_LISTEN_FRACTION = 0.2f
    private const val EARLY_SKIP_FRACTION = 0.1f
    private const val EARLY_SKIP_PENALTY = 0.25f
    private const val FAVORITE_WEIGHT = 2.5f
    private const val PLAYLIST_TRACK_WEIGHT = 0.75f
    private const val FEEDBACK_LIKE_WEIGHT = 2f
    private const val NOT_INTERESTED_WEIGHT = 3f
    private const val RECENCY_HALF_LIFE_DAYS = 90f
    private const val FREQUENCY_SCALE = 0.25f
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val LN_2 = 0.69314718056f
}
