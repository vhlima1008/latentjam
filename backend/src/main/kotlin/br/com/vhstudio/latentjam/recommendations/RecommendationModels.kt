/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import br.com.vhstudio.latentjam.metadata.ArtworkDto
import br.com.vhstudio.latentjam.music.PlaylistDto
import br.com.vhstudio.latentjam.music.TrackDto
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun profileSummaryPersonalized(summary: String): Boolean = runCatching {
    Json.parseToJsonElement(summary).jsonObject["personalized"]?.jsonPrimitive?.booleanOrNull == true
}.getOrDefault(false)

@Serializable
internal data class HomeDto(
    val generatedAt: String,
    val personalized: Boolean,
    val learningEnabled: Boolean,
    val profileStatus: String,
    val sections: List<HomeSectionDto>,
)

@Serializable
internal data class HomeSectionDto(
    val id: String,
    val type: String,
    val title: String,
    val description: String? = null,
    val personalized: Boolean,
    val items: List<HomeItemDto>,
    val generatedAt: String,
    val refreshAt: String? = null,
    val context: String? = null,
)

@Serializable
internal data class HomeItemDto(
    val id: String,
    val type: String,
    val title: String,
    val description: String? = null,
    val artworkUrl: String? = null,
    val artwork: ArtworkDto? = null,
    val track: TrackDto? = null,
    val trackIds: List<String> = emptyList(),
    val mixId: String? = null,
    val trackCount: Int? = null,
    val durationMs: Long? = null,
    val artistNames: List<String> = emptyList(),
    val artistName: String? = null,
    val albumName: String? = null,
    val available: Boolean = true,
)

@Serializable
internal data class RecommendationMixDto(
    val id: String,
    val title: String,
    val description: String? = null,
    val artworkUrl: String? = null,
    val artwork: ArtworkDto? = null,
    val trackCount: Int,
    val durationMs: Long,
    val artistNames: List<String>,
    val tracks: List<TrackDto>,
    val personalized: Boolean,
    val generatedAt: String,
    val refreshAt: String? = null,
    val context: String? = null,
)

@Serializable
internal data class RecommendationRefreshDto(
    val status: String,
    val profileStatus: String,
    val requestedAt: String,
)

@Serializable
internal data class RecommendationFeedbackRequest(val trackId: String, val feedback: String)

@Serializable
internal data class RecommendationFeedbackDto(val trackId: String, val feedback: String)

@Serializable
internal data class RecommendationSaveDto(val playlist: PlaylistDto)

internal data class RecommendationSetDraft(
    val id: java.util.UUID = java.util.UUID.randomUUID(),
    val kind: String,
    val stableKey: String,
    val title: String,
    val description: String?,
    val personalized: Boolean,
    val context: String?,
    val weekKey: String? = null,
    val trackIds: List<String>,
    val scores: Map<String, Float> = emptyMap(),
    val refreshAt: java.time.Instant?,
)

internal data class StoredRecommendationSet(
    val id: java.util.UUID,
    val kind: String,
    val stableKey: String,
    val title: String,
    val description: String?,
    val personalized: Boolean,
    val context: String?,
    val artworkTrackId: String?,
    val trackCount: Int,
    val durationMs: Long,
    val artistNames: List<String>,
    val generatedAt: java.time.Instant,
    val refreshAt: java.time.Instant?,
    val trackIds: List<String>,
)
