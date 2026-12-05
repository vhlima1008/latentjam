/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.LibraryScanner
import br.com.vhstudio.latentjam.music.TrackRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

internal class MetadataService(
    private val config: MetadataConfig,
    dataSource: DataSource,
    private val catalog: CatalogRepository,
    private val scanner: LibraryScanner,
    private val scope: CoroutineScope,
) {
    val repository = MetadataRepository(dataSource, catalog)
    val health = ProviderHealth(repository)
    private val http = MetadataHttpClient(config, repository, health)
    private val musicBrainz = MusicBrainzProvider(http, config.musicBrainzUserAgent)
    private val wikidata = WikidataProvider(http, config.language)
    private val commons = WikimediaCommonsProvider(http)
    private val coverArt = CoverArtArchiveProvider(http)
    private val audioDb = TheAudioDbProvider(http, config)
    private val lastFm = LastFmProvider(http, config)
    private val fanart = FanartProvider(http, config)
    private val acoustId = AcoustIdProvider(http, config)
    private val artwork = ArtworkService(config, http, repository)
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        repository.resumeInterrupted()
        if (!config.enabled) return
        repeat(config.workerConcurrency) {
            scope.launch {
                while (true) {
                    try {
                        val job = repository.claimNext()
                        if (job == null) delay(750) else process(job)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        System.err.println("Metadata worker loop failed: ${failure::class.simpleName}")
                        delay(2_000)
                    }
                }
            }
        }
    }

    fun providerStatuses(): List<MetadataProviderStatusDto> {
        fun status(name: String, enabled: Boolean, configured: Boolean): MetadataProviderStatusDto {
            val snapshot = health.snapshot(name, enabled, configured)
            val state = when {
                !enabled -> "DISABLED"
                !configured -> "NEEDS_CONFIGURATION"
                snapshot.lastError != null -> "DEGRADED"
                else -> "AVAILABLE"
            }
            return MetadataProviderStatusDto(name, enabled, configured, state, snapshot.requestCount, snapshot.rateLimitCount,
                snapshot.lastSuccessAt, snapshot.lastErrorAt, snapshot.lastError)
        }
        return listOf(
            status("MUSICBRAINZ", config.enabled && config.musicBrainzEnabled, config.musicBrainzConfigured),
            status("COVER_ART_ARCHIVE", config.enabled && config.coverArtArchiveEnabled, true),
            status("WIKIDATA", config.enabled && config.wikidataEnabled, true),
            status("WIKIMEDIA_COMMONS", config.enabled && config.wikimediaCommonsEnabled, true),
            status("THEAUDIODB", config.enabled && config.audioDbEnabled, config.audioDbConfigured),
            status("LASTFM", config.enabled && config.lastFmEnabled, config.lastFmConfigured),
            status("FANART", config.enabled && config.fanartEnabled, config.fanartConfigured),
            status("ACOUSTID", config.enabled && config.acoustIdEnabled, config.acoustIdConfigured),
        )
    }

    suspend fun artworkBytes(id: UUID): ArtworkAsset? = artwork.load(id)

    private suspend fun process(job: MetadataJob) {
        try {
            val track = catalog.findTrack(job.trackId, availableOnly = false)
                ?: run { repository.complete(job); return }
            if (!trackAvailable(track)) { repository.complete(job); return }
            enrich(track)
            repository.complete(job)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProviderRateLimitException) {
            repository.fail(job, "Provider rate limit; retry scheduled", retry = job.attempts < 8, retryAfterSeconds = failure.retryAfterSeconds)
        } catch (failure: ProviderUnavailableException) {
            repository.fail(job, "Metadata provider unavailable; retry scheduled", retry = job.attempts < 8, retryAfterSeconds = failure.retryAfterSeconds)
        } catch (failure: Throwable) {
            val retry = job.attempts < 4 && failure is IOException
            repository.fail(job, "${failure::class.simpleName ?: "Metadata error"}; ${failure.message.orEmpty()}".take(600), retry)
        }
    }

    private fun trackAvailable(track: TrackRecord): Boolean = catalog.findTrack(track.id)?.let { it.sourceRevision == track.sourceRevision } == true

    private suspend fun enrich(track: TrackRecord) {
        val mbid = repository.confirmedRecording(track.id) ?: MetadataNormalizer.validMbid(track.localMetadata.recordingMbid)
        val trackMbid = MetadataNormalizer.validMbid(track.localMetadata.releaseTrackMbid)
        val releaseMbid = MetadataNormalizer.validMbid(track.localMetadata.releaseMbid)
        var candidates = emptyList<RecordingCandidate>()
        var method = "TEXT"

        if (config.musicBrainzEnabled && config.musicBrainzConfigured) {
            if (mbid != null) {
                method = "RECORDING_MBID"
                candidates = listOfNotNull(musicBrainz.recordingById(mbid))
            } else if (trackMbid != null) {
                method = "RELEASE_TRACK_MBID"
                val release = releaseMbid?.let { musicBrainz.release(it) }
                val releaseTrack = release?.tracks?.firstOrNull { it.trackMbid == trackMbid }
                val releaseTrackCandidate = releaseTrack?.recordingMbid?.let { recordingId -> musicBrainz.recordingById(recordingId) }
                    ?.copy(releaseTrackId = trackMbid, releaseId = releaseMbid, releaseGroupId = release?.releaseGroupId)
                candidates = listOfNotNull(releaseTrackCandidate ?: musicBrainz.trackById(trackMbid))
            }
            if (candidates.isEmpty() && track.localMetadata.isrcs.isNotEmpty()) {
                method = "ISRC"
                candidates = track.localMetadata.isrcs.flatMap { musicBrainz.recordingsByIsrc(it) }.distinctBy { it.id }
            }
            if (candidates.isEmpty()) {
                method = "TEXT"
                candidates = musicBrainz.searchRecordings(track.title, track.artist, track.album).distinctBy { it.id }
            }
        }

        if (candidates.isEmpty() && config.acoustIdEnabled && config.acoustIdConfigured) {
            method = "ACOUSTID"
            val fp = track.localMetadata.acoustidFingerprint?.let { AcousticFingerprint(it, (track.durationMs ?: 0L).div(1000).toInt()) }
                ?.takeIf { it.durationSeconds in 1..86_400 }
                ?: AcoustIdProvider.fingerprint(scanner.securePath(track))
            candidates = acoustId.lookup(fp).take(3).mapNotNull { musicBrainz.recordingById(it) }
        }

        if (candidates.isEmpty()) {
            repository.markUnmatched(track.id, "NO_CANDIDATES")
            return
        }
        var scored = candidates.map { it to MetadataMatchScorer.score(track, it, method) }
            .sortedWith(compareByDescending<Pair<RecordingCandidate, MatchScore>> { it.second.score }.thenBy { it.first.id })
        var top = scored.first()
        var margin = top.second.score - (scored.getOrNull(1)?.second?.score ?: 0.0)
        var ambiguous = scored.size > 1 && margin < 0.06 && top.second.score < 1.0
        if (ambiguous && config.acoustIdEnabled && config.acoustIdConfigured) {
            val fp = track.localMetadata.acoustidFingerprint?.let { AcousticFingerprint(it, (track.durationMs ?: 0L).div(1000).toInt()) }
                ?.takeIf { it.durationSeconds in 1..86_400 }
                ?: AcoustIdProvider.fingerprint(scanner.securePath(track))
            val acousticIds = acoustId.lookup(fp)
            val acousticCandidates = acousticIds.take(3).mapNotNull { musicBrainz.recordingById(it) }.distinctBy { it.id }
            if (acousticCandidates.isNotEmpty()) {
                method = "ACOUSTID"
                candidates = acousticCandidates
                val acousticScored = candidates.map { it to MetadataMatchScorer.score(track, it, method) }
                    .sortedWith(compareByDescending<Pair<RecordingCandidate, MatchScore>> { it.second.score }.thenBy { it.first.id })
                scored = acousticScored
                top = acousticScored.first()
                margin = top.second.score - (acousticScored.getOrNull(1)?.second?.score ?: 0.0)
                ambiguous = acousticScored.size > 1 && margin < 0.06 && top.second.score < 1.0
            }
        }
        if (ambiguous) {
            scored.take(5).forEach { (candidate, score) -> repository.saveCandidate(track, "MUSICBRAINZ", candidate, score.copy(status = "NEEDS_REVIEW")) }
            repository.markNeedsReview(track.id, top.second.score, method, mapOf("reason" to "equivalent_candidates", "candidateCount" to scored.size.toString()))
            return
        }
        val (candidate, score) = top
        repository.saveCandidate(track, "MUSICBRAINZ", candidate, score)
        if (score.status != "MATCHED") return
        val loadedRecording = musicBrainz.recordingById(candidate.id) ?: candidate
        val enrichedRecording = if (releaseMbid != null && releaseMbid in loadedRecording.releaseIds) loadedRecording.copy(releaseId = releaseMbid) else loadedRecording
        val optionalTrack = if (track.localMetadata.genres.isEmpty() && enrichedRecording.genres.isEmpty()) {
            lastFm.track(enrichedRecording.id) ?: audioDb.track(enrichedRecording.id)
        } else null
        repository.updateTrackMetadata(track.id, TrackEnrichment(
            releaseTrackMbid = trackMbid ?: enrichedRecording.releaseTrackId,
            recordingMbid = enrichedRecording.id,
            releaseMbid = enrichedRecording.releaseId ?: releaseMbid,
            releaseGroupMbid = enrichedRecording.releaseGroupId ?: MetadataNormalizer.validMbid(track.localMetadata.releaseGroupMbid),
            isrcs = enrichedRecording.isrcs.toList(),
            releaseDate = enrichedRecording.releaseDate, originalReleaseDate = enrichedRecording.originalReleaseDate,
            composers = enrichedRecording.composers.ifEmpty { optionalTrack?.composers.orEmpty() },
            genres = enrichedRecording.genres.ifEmpty { optionalTrack?.genres.orEmpty() },
            workMbids = enrichedRecording.workMbids,
        ))
        optionalTrack?.let { extra -> repository.saveSource(SourceRecord("TRACK", track.id, "genres", extra.provider, extra.sourceId,
            extra.sourceUrl, 0.75, if (extra.provider == "LASTFM") "Last.fm API Terms of Use" else "TheAudioDB terms", extra.attribution, false, true)) }
        enrichArtists(track, enrichedRecording)
        enrichAlbum(track, enrichedRecording)
    }

    private suspend fun enrichArtists(track: TrackRecord, recording: RecordingCandidate) {
        val localNames = listOfNotNull(track.artist, track.albumArtist).distinctBy(MetadataNormalizer::key)
        val artistMatches = recording.artistIds.mapNotNull { mbid -> musicBrainz.artist(mbid)?.let { it to mbid } }
        val exact = artistMatches.firstNotNullOfOrNull { (artist, mbid) ->
            val localName = localNames.firstOrNull { local ->
                MetadataNormalizer.key(artist.name) == MetadataNormalizer.key(local) ||
                    artist.aliases.any { MetadataNormalizer.key(it) == MetadataNormalizer.key(local) }
            }
            localName?.let { Triple(artist, mbid, it) }
        } ?: return
        val (mbArtist, artistMbid, localArtistName) = exact
        val identityKey = "artist:${MetadataNormalizer.key(localArtistName)}"
        var qid = mbArtist.wikidataId
        if (qid == null && config.wikidataEnabled) qid = wikidata.findArtistByMusicBrainzId(artistMbid)
        var wikidataArtist: WikidataArtist? = qid?.takeIf { config.wikidataEnabled }?.let { wikidata.artist(it) }
        val lastFmInfo = if (wikidataArtist?.description == null && mbArtist.description == null) lastFm.artist(artistMbid) else null
        val existingArtistId = repository.artistIdForIdentity(identityKey)
        val hasPhoto = existingArtistId?.let { repository.artworkForEntity("ARTIST", it.toString(), "PHOTO") != null } == true
        val audioDbInfo = if ((wikidataArtist?.description == null && mbArtist.description == null && lastFmInfo?.description == null) ||
            (!hasPhoto && config.audioDbEnabled)) audioDb.artist(artistMbid) else null
        repository.updateArtist(artistMbid, ArtistEnrichment(
            localIdentityKey = identityKey, sortName = mbArtist.sortName, artistType = mbArtist.type,
            country = wikidataArtist?.country ?: mbArtist.country ?: audioDbInfo?.country, area = wikidataArtist?.area ?: mbArtist.area,
            beginDate = wikidataArtist?.beginDate ?: mbArtist.beginDate, endDate = wikidataArtist?.endDate ?: mbArtist.endDate,
            description = wikidataArtist?.description ?: mbArtist.description ?: lastFmInfo?.description ?: audioDbInfo?.description,
            website = wikidataArtist?.website ?: mbArtist.website ?: audioDbInfo?.website,
            wikidataId = qid, aliases = mbArtist.aliases, members = mbArtist.members,
            genres = (mbArtist.genres + wikidataArtist?.genres.orEmpty() + lastFmInfo?.genres.orEmpty() + audioDbInfo?.genres.orEmpty()).distinctBy(MetadataNormalizer::key),
        ))
        val artistId = repository.artistIdForIdentity(identityKey) ?: return
        val descriptionSource = when {
            wikidataArtist?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "WIKIDATA", qid,
                "https://www.wikidata.org/wiki/${qid.orEmpty()}", 1.0, "CC0", null, true, true)
            mbArtist.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "MUSICBRAINZ", artistMbid,
                "https://musicbrainz.org/artist/$artistMbid", 0.8, "MusicBrainz supplementary data CC BY-NC-SA 3.0", null, true, true)
            lastFmInfo?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "LASTFM", artistMbid,
                lastFmInfo.imageSourceUrl, 0.75, "Last.fm API Terms of Use", lastFmInfo.attribution, false, true)
            audioDbInfo?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "THEAUDIODB", audioDbInfo.sourceId,
                audioDbInfo.imageSourceUrl, 0.7, "TheAudioDB terms", audioDbInfo.attribution, false, true)
            else -> null
        }
        descriptionSource?.let(repository::saveSource)
        if (config.wikimediaCommonsEnabled && wikidataArtist?.imageFilename != null && repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null) {
            commons.image(wikidataArtist.imageFilename)?.let { artwork.saveCommons("ARTIST", artistId.toString(), it) }
        }
        if (repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null) {
            if (audioDbInfo?.imageUrl != null) artwork.saveRemote("ARTIST", artistId.toString(), "PHOTO", "THEAUDIODB", audioDbInfo.sourceId,
                audioDbInfo.imageSourceUrl, audioDbInfo.imageUrl, attribution = audioDbInfo.attribution,
                license = "Third-party artwork; TheAudioDB terms", storageAllowed = false)
            if (repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null && config.fanartEnabled) {
                fanart.artistArtwork(artistMbid).firstOrNull { it.imageUrl != null }?.let { image ->
                    artwork.saveRemote("ARTIST", artistId.toString(), "PHOTO", "FANART", image.sourceId, image.imageSourceUrl,
                        requireNotNull(image.imageUrl), attribution = image.attribution,
                        license = "Contributor copyright; Fanart.tv terms", storageAllowed = false)
                }
            }
        }
        if (lastFmInfo != null) repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "genres", "LASTFM", artistMbid,
            lastFmInfo.imageSourceUrl, 0.7, "Last.fm API Terms of Use", lastFmInfo.attribution, false, true))
        if (audioDbInfo != null) repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "profile", "THEAUDIODB", audioDbInfo.sourceId,
            audioDbInfo.imageSourceUrl, 0.7, "TheAudioDB terms", audioDbInfo.attribution, false, true))
        wikidataArtist?.wikipediaLinks.orEmpty().forEach { link ->
            repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "wikipedia", "WIKIDATA", qid, link.url, 0.95, "CC0", null, true, true))
        }
    }

    private suspend fun enrichAlbum(track: TrackRecord, recording: RecordingCandidate) {
        val releaseId = recording.releaseId ?: MetadataNormalizer.validMbid(track.localMetadata.releaseMbid) ?: return
        val identityKey = MetadataNormalizer.localAlbumKey(track) ?: return
        val release = musicBrainz.release(releaseId) ?: return
        val audioDbAlbum = release.releaseGroupId?.let { audioDb.album(it) }
        val lastFmAlbum = if (audioDbAlbum?.description == null) release.releaseGroupId?.let { lastFm.album(it) } else null
        repository.updateAlbum(release.id, AlbumEnrichment(
            identityKey = identityKey, releaseGroupMbid = release.releaseGroupId, releaseType = release.releaseType,
            artistCredit = release.artistCredit,
            secondaryTypes = release.secondaryTypes, releaseDate = release.releaseDate, originalReleaseDate = release.originalReleaseDate,
            country = release.country, labels = release.labels, barcode = release.barcode, catalogNumber = release.catalogNumber,
            genres = (release.genres + audioDbAlbum?.genres.orEmpty() + lastFmAlbum?.genres.orEmpty()).distinctBy(MetadataNormalizer::key),
            description = audioDbAlbum?.description ?: lastFmAlbum?.description,
            mediaCount = release.mediumCount, officialTrackCount = release.trackCount,
        ))
        val albumId = repository.albumIdForIdentity(identityKey) ?: return
        if (audioDbAlbum?.description != null) repository.saveSource(SourceRecord("ALBUM", albumId.toString(), "description", "THEAUDIODB", audioDbAlbum.sourceId,
            audioDbAlbum.sourceUrl, 0.7, "TheAudioDB terms", audioDbAlbum.attribution, false, true))
        if (lastFmAlbum != null) repository.saveSource(SourceRecord("ALBUM", albumId.toString(), "genres", "LASTFM", lastFmAlbum.sourceId,
            lastFmAlbum.sourceUrl, 0.7, "Last.fm API Terms of Use", lastFmAlbum.attribution, false, true))
        repository.saveReleaseTracks(albumId, release.tracks)
        if (config.coverArtArchiveEnabled && !repository.albumHasLocalCover(albumId) &&
            repository.artworkForEntity("ALBUM", albumId.toString(), "COVER") == null) {
            val releaseArt = coverArt.release(release.id)
            val groupArt = if (releaseArt?.front == null) release.releaseGroupId?.let { coverArt.releaseGroup(it) } else null
            val selected = releaseArt?.front ?: groupArt?.front
            selected?.let { image ->
                val chosen = image.thumbnail ?: image.image
                val fromRelease = releaseArt?.front != null
                val coverId = if (fromRelease) release.id else requireNotNull(release.releaseGroupId)
                val coverUrl = if (fromRelease) "https://coverartarchive.org/release/${release.id}"
                    else "https://coverartarchive.org/release-group/$coverId"
                artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "COVER_ART_ARCHIVE", coverId,
                    coverUrl, chosen.toString(), storageAllowed = false,
                    width = image.width, height = image.height)
            }
            releaseArt?.back?.let { image ->
                artwork.saveRemote("ALBUM", albumId.toString(), "BACK_COVER", "COVER_ART_ARCHIVE", release.id,
                    "https://coverartarchive.org/release/${release.id}", (image.thumbnail ?: image.image).toString(), storageAllowed = false,
                    width = image.width, height = image.height)
            }
            if (repository.artworkForEntity("ALBUM", albumId.toString(), "COVER") == null && audioDbAlbum?.coverUrl != null) {
                artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "THEAUDIODB", audioDbAlbum.sourceId,
                    audioDbAlbum.sourceUrl, audioDbAlbum.coverUrl, attribution = audioDbAlbum.attribution,
                    license = "Third-party artwork; TheAudioDB terms", storageAllowed = false)
            }
        }
    }
}
