/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import io.github.nikitasud.latentjam.smart.SmartHistoryEvent
import io.github.nikitasud.latentjam.smart.TrackDescriptor
import io.github.nikitasud.latentjam.smart.TrackId
import io.github.nikitasud.latentjam.smart.cluster.LibraryWorlds
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalTasteScorerTest {
    @Test
    fun `users with history in different SMART acoustic worlds rank different mixes and cold start has none`() {
        val ids = listOf("a1", "a2", "a3", "b1", "b2", "b3", "c1", "c2", "c3")
        val genres = listOf("Jazz", "Jazz", "Jazz", "Rock", "Rock", "Rock", "Electronic", "Electronic", "Electronic")
        val tracks = ids.mapIndexed { index, id -> TrackDescriptor(id = TrackId(id), title = id, genre = genres[index]) }
        val vectors = linkedMapOf<TrackId, FloatArray>()
        ids.forEachIndexed { index, id ->
            val axis = index / 3
            val vector = FloatArray(3) { dimension -> if (dimension == axis) 1f else 0.005f * (index + dimension + 1) }
            vectors[TrackId(id)] = vector
        }
        val worlds = LibraryWorlds.discover(tracks, vectors, dim = 3, k = 3, minSize = 3)
        assertEquals(3, worlds.size)

        val now = Instant.parse("2026-12-08T12:00:00Z")
        fun events(seed: String) = (0..2).map { repeat ->
            SmartHistoryEvent(TrackId(seed), now.toEpochMilli() - repeat * 60_000, 0.95f, completed = true, skipped = false)
        }
        val userA = PersonalTasteScorer.worldAffinities(worlds, PersonalTasteScorer.trackScores(events("a1"), emptySet(), emptySet(), emptyMap(), now))
        val userB = PersonalTasteScorer.worldAffinities(worlds, PersonalTasteScorer.trackScores(events("b1"), emptySet(), emptySet(), emptyMap(), now))
        val coldStart = PersonalTasteScorer.worldAffinities(worlds, PersonalTasteScorer.trackScores(emptyList(), emptySet(), emptySet(), emptyMap(), now))

        assertTrue(userA.isNotEmpty())
        assertTrue(userB.isNotEmpty())
        assertFalse(userA.first().first.tracks.map { it.id.value }.contains("b1"))
        assertFalse(userB.first().first.tracks.map { it.id.value }.contains("a1"))
        assertFalse(userA.first().first.name == userB.first().first.name)
        assertTrue(coldStart.isEmpty())
    }

    @Test
    fun `short interruptions do not create positive preference and negative feedback removes a candidate`() {
        val now = Instant.parse("2026-12-08T12:00:00Z")
        val brief = SmartHistoryEvent(TrackId("short"), now.toEpochMilli(), 0.05f, completed = false, skipped = false)
        val earlySkip = SmartHistoryEvent(TrackId("skip"), now.toEpochMilli(), 0.03f, completed = false, skipped = true)
        val lowWeight = PersonalTasteScorer.trackScores(listOf(brief, earlySkip), emptySet(), emptySet(), emptyMap(), now)
        assertTrue(lowWeight.isEmpty() || lowWeight.getValue("skip") < 0f)

        val favoriteOnly = PersonalTasteScorer.trackScores(emptyList(), setOf("favorite"), emptySet(), emptyMap(), now)
        assertTrue(favoriteOnly.getValue("favorite") > 0f)
        val playlistOnly = PersonalTasteScorer.trackScores(emptyList(), emptySet(), setOf("playlist"), emptyMap(), now)
        assertTrue(playlistOnly.getValue("playlist") > 0f)
        val rejected = PersonalTasteScorer.trackScores(
            listOf(SmartHistoryEvent(TrackId("liked"), now.toEpochMilli(), 1f, true, false)),
            emptySet(), emptySet(), mapOf("liked" to "NOT_INTERESTED"), now,
        )
        assertTrue(rejected.getValue("liked") < 0f)
    }

    @Test
    fun `same acoustic context can produce different personal recommendations`() {
        val context = mapOf("context-1" to 1f, "context-2" to .8f, "context-3" to .6f, "context-4" to .4f)
        val profileA = mapOf("context-1" to .1f, "a-1" to 1f, "a-2" to .9f)
        val profileB = mapOf("context-1" to .1f, "b-1" to 1f, "b-2" to .9f)

        val recommendationsA = PersonalTasteScorer.combineContextualScores(context, profileA).entries
            .sortedByDescending { it.value }.take(3).map { it.key }
        val recommendationsB = PersonalTasteScorer.combineContextualScores(context, profileB).entries
            .sortedByDescending { it.value }.take(3).map { it.key }

        assertTrue(recommendationsA.contains("a-1"))
        assertTrue(recommendationsB.contains("b-1"))
        assertFalse(recommendationsA.contains("b-1"))
        assertFalse(recommendationsB.contains("a-1"))
        assertEquals(1f, PersonalTasteScorer.combineContextualScores(context, emptyMap()).getValue("context-1"))
    }
}
