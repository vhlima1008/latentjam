/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import kotlinx.serialization.Serializable

@Serializable
internal data class LocalTrackMetadata(
    val releaseTrackMbid: String? = null,
    val recordingMbid: String? = null,
    val releaseMbid: String? = null,
    val releaseGroupMbid: String? = null,
    val artistMbids: List<String> = emptyList(),
    val albumArtistMbids: List<String> = emptyList(),
    val workMbids: List<String> = emptyList(),
    val isrcs: List<String> = emptyList(),
    val acoustidId: String? = null,
    val acoustidFingerprint: String? = null,
    val composer: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val totalTracks: Int? = null,
    val totalDiscs: Int? = null,
    val replaygainTrackGain: String? = null,
    val replaygainTrackPeak: String? = null,
    val codec: String? = null,
    val bitrate: Int? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val rawTags: Map<String, String> = emptyMap(),
)

@Serializable
internal data class ArtistSummaryDto(
    val id: String,
    val name: String,
    val sortName: String? = null,
    val artistType: String? = null,
    val musicbrainzId: String? = null,
    val wikidataId: String? = null,
    val artwork: ArtworkDto? = null,
    val localAlbumCount: Int,
    val localTrackCount: Int,
    val metadataStatus: String,
)

@Serializable
internal data class ArtistDetailsDto(
    val id: String,
    val name: String,
    val sortName: String? = null,
    val aliases: List<String> = emptyList(),
    val members: List<String> = emptyList(),
    val artistType: String? = null,
    val country: String? = null,
    val area: String? = null,
    val beginDate: String? = null,
    val endDate: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val website: String? = null,
    val musicbrainzId: String? = null,
    val wikidataId: String? = null,
    val externalLinks: List<ExternalLinkDto> = emptyList(),
    val artwork: ArtworkDto? = null,
    val albums: List<AlbumSummaryDto> = emptyList(),
    val localTrackCount: Int,
    val metadataStatus: String,
    val updatedAt: String,
    val sources: List<MetadataSourceDto> = emptyList(),
)

@Serializable
internal data class AlbumSummaryDto(
    val id: String,
    val title: String,
    val artistId: String? = null,
    val artistName: String? = null,
    val releaseType: String? = null,
    val releaseDate: String? = null,
    val year: Int? = null,
    val musicbrainzReleaseId: String? = null,
    val musicbrainzReleaseGroupId: String? = null,
    val artwork: ArtworkDto? = null,
    val localTrackCount: Int,
    val officialTrackCount: Int? = null,
    val metadataStatus: String,
)

@Serializable
internal data class AlbumDetailsDto(
    val id: String,
    val title: String,
    val artistId: String? = null,
    val artistName: String? = null,
    val artistCredit: String? = null,
    val credits: List<ArtistCreditDto> = emptyList(),
    val releaseType: String? = null,
    val secondaryTypes: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val country: String? = null,
    val labels: List<String> = emptyList(),
    val barcode: String? = null,
    val catalogNumber: String? = null,
    val genres: List<String> = emptyList(),
    val description: String? = null,
    val musicbrainzReleaseId: String? = null,
    val musicbrainzReleaseGroupId: String? = null,
    val artwork: ArtworkDto? = null,
    val backCover: ArtworkDto? = null,
    val mediumCount: Int? = null,
    val officialTrackCount: Int? = null,
    val localTrackCount: Int,
    val localDurationMs: Long,
    val localTracks: List<TrackDetailsDto> = emptyList(),
    val officialTracks: List<AlbumTrackEntryDto> = emptyList(),
    val metadataStatus: String,
    val updatedAt: String,
    val sources: List<MetadataSourceDto> = emptyList(),
)

@Serializable
internal data class AlbumTrackEntryDto(
    val mediumNumber: Int? = null,
    val trackNumber: Int? = null,
    val position: Int,
    val title: String,
    val durationMs: Long? = null,
    val recordingMbid: String? = null,
    val releaseTrackMbid: String? = null,
    val artistCredit: String? = null,
    val localTrackId: String? = null,
    val availableLocally: Boolean,
)

@Serializable
internal data class TrackDetailsDto(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val genres: List<String> = emptyList(),
    val composers: List<String> = emptyList(),
    val releaseDate: String? = null,
    val originalReleaseDate: String? = null,
    val trackNumber: Int? = null,
    val totalTracks: Int? = null,
    val discNumber: Int? = null,
    val totalDiscs: Int? = null,
    val durationMs: Long? = null,
    val referenceDurationMs: Long? = null,
    val format: String,
    val codec: String? = null,
    val bitrate: Int? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val replaygainTrackGain: String? = null,
    val replaygainTrackPeak: String? = null,
    val musicbrainzReleaseTrackId: String? = null,
    val musicbrainzRecordingId: String? = null,
    val musicbrainzReleaseId: String? = null,
    val musicbrainzReleaseGroupId: String? = null,
    val workMbids: List<String> = emptyList(),
    val isrcs: List<String> = emptyList(),
    val acoustidId: String? = null,
    val embeddingAvailable: Boolean,
    val available: Boolean,
    val artwork: ArtworkDto? = null,
    val metadataStatus: String,
    val matchScore: Double? = null,
    val matchMethod: String? = null,
    val favorite: Boolean = false,
    val credits: List<ArtistCreditDto> = emptyList(),
    val sources: List<MetadataSourceDto> = emptyList(),
)

@Serializable
internal data class ArtworkDto(
    val id: String,
    val url: String,
    val type: String,
    val provider: String,
    val sourceUrl: String? = null,
    val creator: String? = null,
    val attribution: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val mimeType: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val storageAllowed: Boolean,
    val selectedManually: Boolean = false,
    /** Entity whose display slot this resolution belongs to. */
    val entityType: String? = null,
    val entityId: String? = null,
    val representationType: String? = null,
    val state: String = "REAL",
    val inherited: Boolean = false,
    val generated: Boolean = false,
    val sourceEntityType: String? = null,
    val sourceEntityId: String? = null,
    val paletteId: String? = null,
    val palette: ArtworkPaletteDto? = null,
    val templateId: String? = null,
    val artworkRevision: Long = 1,
    val fallback: ArtworkFallbackDto? = null,
    val alternatives: List<ArtworkCandidateDto> = emptyList(),
)

@Serializable
internal data class ArtworkPaletteDto(
    val id: String,
    val primaryColor: String,
    val secondaryColor: String,
    val accentColor: String,
    val textColor: String = "#FFFFFF",
    val shapeColor: String = "#FFFFFF",
    val shapeSecondaryColor: String = "#101014",
    val shapeOpacity: Double = 0.14,
    val secondaryShapeOpacity: Double = 0.20,
)

@Serializable
internal data class ArtworkFallbackDto(
    val title: String,
    val subtitle: String? = null,
    val templateId: String,
    val paletteId: String,
    val palette: ArtworkPaletteDto,
    val monogram: String? = null,
)

@Serializable
internal data class ArtworkCandidateDto(
    val id: String,
    val url: String,
    val type: String,
    val provider: String,
    val state: String,
    val representationType: String,
    val sourceEntityType: String,
    val sourceEntityId: String,
    val inherited: Boolean,
    val generated: Boolean,
    val attribution: String? = null,
    val license: String? = null,
    val licenseUrl: String? = null,
    val paletteId: String? = null,
    val palette: ArtworkPaletteDto? = null,
    val artworkRevision: Long = 1,
    val fallback: ArtworkFallbackDto? = null,
)

internal data class ArtworkFallbackTarget(
    val entityType: String,
    val entityId: String,
    val artworkType: String,
    val title: String,
    val subtitle: String?,
)

@Serializable
internal data class ArtistCreditDto(
    val artistId: String? = null,
    val name: String,
    val role: String = "ARTIST",
    val position: Int,
    val joinPhrase: String? = null,
)

@Serializable
internal data class ExternalLinkDto(val provider: String, val url: String, val label: String? = null)

@Serializable
internal data class MetadataSourceDto(
    val field: String,
    val provider: String,
    val externalId: String? = null,
    val sourceUrl: String? = null,
    val confidence: Double? = null,
    val license: String? = null,
    val attribution: String? = null,
    val storageAllowed: Boolean? = null,
    val verified: Boolean = false,
    val fetchedAt: String,
)

@Serializable
internal data class MetadataStatusDto(
    val tracksTotal: Int,
    val tracksMatched: Int,
    val tracksNeedsReview: Int,
    val tracksUnmatched: Int,
    val artistsTotal: Int,
    val artistsEnriched: Int,
    val artistsWithoutArtwork: Int,
    val albumsTotal: Int,
    val albumsEnriched: Int,
    val albumsWithoutArtwork: Int,
    val queued: Int,
    val running: Int,
    val completed: Int,
    val failed: Int,
    val pendingCandidates: Int,
    val paused: Boolean,
    val lastUpdatedAt: String? = null,
    val lastSyncAt: String? = null,
)

@Serializable
internal data class MetadataProviderStatusDto(
    val provider: String,
    val enabled: Boolean,
    val configured: Boolean,
    val status: String,
    val requestCount: Long,
    val rateLimitCount: Long,
    val lastSuccessAt: String? = null,
    val lastErrorAt: String? = null,
    val lastError: String? = null,
)

@Serializable
internal data class MetadataMatchCandidateDto(
    val id: String,
    val trackId: String,
    val provider: String,
    val externalId: String,
    val score: Double,
    val method: String,
    val evidence: Map<String, String> = emptyMap(),
    val state: String,
)

@Serializable
internal data class MetadataMatchRequest(val candidateId: String)

@Serializable
internal data class MetadataSearchResponse(
    val artists: List<ArtistSummaryDto>,
    val albums: List<AlbumSummaryDto>,
    val tracks: List<TrackDetailsDto>,
)

@Serializable
internal data class DuplicateFileDto(
    val duplicateKey: String,
    val identityType: String,
    val tracks: List<DuplicateTrackDto>,
)

@Serializable
internal data class DuplicateTrackDto(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val available: Boolean,
    val fileSize: Long,
)

@Serializable
internal data class MetadataScanRequest(val limit: Int? = null)

@Serializable
internal data class MetadataRefreshRequest(val trackIds: List<String> = emptyList(), val limit: Int? = null)

@Serializable
internal data class MetadataManualMatchRequest(val candidateId: String)

@Serializable
internal data class MetadataQueueResponse(val queued: Int, val status: MetadataStatusDto)

@Serializable
internal data class MetadataAdminStatusDto(
    val metrics: MetadataStatusDto,
    val providers: List<MetadataProviderStatusDto>,
)
