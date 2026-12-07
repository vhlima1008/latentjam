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
    private val wikipedia = WikipediaProvider(http, config.wikipediaLanguage)
    private val commons = WikimediaCommonsProvider(http, config.wikimediaMaxResults, config.wikimediaMinImageWidth,
        config.wikimediaMaxDownloadBytes, config.wikipediaLanguage)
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
        scope.launch {
            val targets = runCatching { repository.missingArtworkFallbackTargets() }
                .onFailure { System.err.println("metadata local artwork bootstrap failed error=${it::class.simpleName}") }
                .getOrDefault(emptyList())
            var stored = 0
            targets.forEach { target ->
                runCatching {
                    val background = when (target.entityType) {
                        "ARTIST" -> GenericFallbackBackgrounds.choose(target.entityType, target.entityId)
                        "ALBUM", "TRACK" -> artistPhotoBackground(target.subtitle)
                            ?: GenericFallbackBackgrounds.choose(target.entityType, target.entityId)
                        else -> null
                    }
                    artwork.saveFallback(
                        target.entityType, target.entityId, target.artworkType, target.title, target.subtitle, background,
                        includeText = target.entityType != "ARTIST",
                    )
                    stored++
                }.onFailure { System.err.println("metadata local artwork fallback failed kind=${target.entityType} error=${it::class.simpleName}") }
            }
            if (stored > 0) println("metadata local artwork placeholders ensured count=$stored")
        }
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
            status("WIKIPEDIA", config.enabled && config.wikipediaEnabled, true),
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
            val retryAfter = enrich(track)
            if (retryAfter != null) throw ProviderUnavailableException("A metadata provider request failed temporarily", retryAfter)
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

    private suspend fun enrich(track: TrackRecord): Long? {
        val retryTracker = ProviderRetryTracker()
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
            enrichLocalArtwork(track, retryTracker)
            return retryTracker.retryAfterSeconds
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
            enrichLocalArtwork(track, retryTracker)
            return retryTracker.retryAfterSeconds
        }
        val (candidate, score) = top
        repository.saveCandidate(track, "MUSICBRAINZ", candidate, score)
        if (score.status != "MATCHED") {
            enrichLocalArtwork(track, retryTracker)
            return retryTracker.retryAfterSeconds
        }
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
        enrichArtists(track, enrichedRecording, retryTracker)
        enrichLocalArtistArtwork(track, retryTracker)
        enrichAlbum(track, enrichedRecording, retryTracker)
        return retryTracker.retryAfterSeconds
    }

    private suspend fun enrichArtists(track: TrackRecord, recording: RecordingCandidate, retryTracker: ProviderRetryTracker) {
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
        if (qid == null && config.wikidataEnabled) qid = providerResult("WIKIDATA", retryTracker) { wikidata.findArtistByMusicBrainzId(artistMbid) }
        var wikidataArtist: WikidataArtist? = qid?.takeIf { config.wikidataEnabled }?.let { id ->
            providerResult("WIKIDATA", retryTracker) { wikidata.artist(id) }
        }
        val existingArtistId = repository.artistIdForIdentity(identityKey)
        val existingDescription = repository.artistDescriptionForIdentity(identityKey)
        val hasPhoto = existingArtistId?.let { repository.artworkForEntity("ARTIST", it.toString(), "PHOTO") != null } == true
        val lastFmInfo = if (config.lastFmEnabled && config.lastFmConfigured && existingDescription == null && wikidataArtist?.description == null && mbArtist.description == null)
            providerResult("LASTFM", retryTracker) { lastFm.artist(artistMbid) } else null
        val audioDbInfo = if (config.audioDbEnabled && config.audioDbConfigured &&
            ((wikidataArtist?.description == null && mbArtist.description == null && lastFmInfo?.description == null) || !hasPhoto))
            providerResult("THEAUDIODB", retryTracker) { audioDb.artist(artistMbid) } else null
        val wikiNames = (listOf(mbArtist.name, localArtistName) + mbArtist.aliases).distinctBy(MetadataNormalizer::key)
        val needWikipedia = config.wikipediaEnabled &&
            ((!hasPhoto && config.wikimediaCommonsEnabled) || (existingDescription == null && wikidataArtist?.description == null &&
                mbArtist.description == null && lastFmInfo?.description == null && audioDbInfo?.description == null))
        val wikipediaArticle = if (needWikipedia) providerResult("WIKIPEDIA", retryTracker) {
            wikipedia.artist(wikiNames, qid, wikidataArtist?.wikipediaLinks.orEmpty())
        } else null
        repository.updateArtist(artistMbid, ArtistEnrichment(
            localIdentityKey = identityKey, sortName = mbArtist.sortName, artistType = mbArtist.type,
            country = wikidataArtist?.country ?: mbArtist.country ?: audioDbInfo?.country, area = wikidataArtist?.area ?: mbArtist.area,
            beginDate = wikidataArtist?.beginDate ?: mbArtist.beginDate, endDate = wikidataArtist?.endDate ?: mbArtist.endDate,
            description = wikidataArtist?.description ?: mbArtist.description ?: lastFmInfo?.description ?: audioDbInfo?.description ?: wikipediaArticle?.extract,
            website = wikidataArtist?.website ?: mbArtist.website ?: audioDbInfo?.website,
            wikidataId = qid, aliases = mbArtist.aliases, members = mbArtist.members,
            genres = (mbArtist.genres + wikidataArtist?.genres.orEmpty() + lastFmInfo?.genres.orEmpty() + audioDbInfo?.genres.orEmpty()).distinctBy(MetadataNormalizer::key),
        ))
        val artistId = repository.artistIdForIdentity(identityKey) ?: return
        val descriptionSource = if (existingDescription != null) null else when {
            wikidataArtist?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "WIKIDATA", qid,
                "https://www.wikidata.org/wiki/${qid.orEmpty()}", 1.0, "CC0", null, true, true)
            mbArtist.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "MUSICBRAINZ", artistMbid,
                "https://musicbrainz.org/artist/$artistMbid", 0.8, "MusicBrainz supplementary data CC BY-NC-SA 3.0", null, true, true)
            lastFmInfo?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "LASTFM", artistMbid,
                lastFmInfo.imageSourceUrl, 0.75, "Last.fm API Terms of Use", lastFmInfo.attribution, false, true)
            audioDbInfo?.description != null -> SourceRecord("ARTIST", artistId.toString(), "description", "THEAUDIODB", audioDbInfo.sourceId,
                audioDbInfo.imageSourceUrl, 0.7, "TheAudioDB terms", audioDbInfo.attribution, false, true)
            wikipediaArticle?.extract != null -> SourceRecord("ARTIST", artistId.toString(), "description", "WIKIPEDIA", wikipediaArticle.pageId.toString(),
                wikipediaArticle.url, 0.78, "CC BY-SA 4.0", "Wikipedia contributors", true, true)
            else -> null
        }
        descriptionSource?.let(repository::saveSource)
        wikipediaArticle?.let { article ->
            repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "article", "WIKIPEDIA", article.pageId.toString(),
                article.url, if (qid != null && article.wikidataId == qid) 1.0 else 0.88, "CC BY-SA 4.0", "Wikipedia contributors", true, true))
        }
        var commonsArtworkSaved = false
        if (config.wikimediaCommonsEnabled && repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null) {
            val preferredFiles = listOfNotNull(wikidataArtist?.imageFilename, wikipediaArticle?.pageImage).distinctBy(MetadataNormalizer::key)
            for (filename in preferredFiles) {
                val image = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.image(filename) } ?: continue
                val saved = saveCommons("ARTIST", artistId.toString(), "PHOTO", image,
                    CommonsArtworkScorer.evaluate(CommonsArtworkContext(CommonsArtworkKind.ARTIST, mbArtist.name,
                        identifiers = setOf(artistMbid, qid.orEmpty()), artistAliases = localNames.toSet() + mbArtist.aliases,
                        trustedAssociation = true), image, config.wikimediaMinImageWidth)?.score ?: continue, retryTracker)
                if (saved) { commonsArtworkSaved = true; break }
            }
            if (!commonsArtworkSaved) {
                val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, mbArtist.name,
                    identifiers = setOf(artistMbid, qid.orEmpty()), artistAliases = localNames.toSet() + mbArtist.aliases)
                val results = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.search("\"${mbArtist.name}\"") }.orEmpty()
                val selected = CommonsArtworkScorer.select(context, results, config.wikimediaMinImageWidth)
                if (selected != null) commonsArtworkSaved = saveCommons("ARTIST", artistId.toString(), "PHOTO", selected.image, selected.score, retryTracker)
            }
        }
        if (!commonsArtworkSaved && repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null) {
            if (audioDbInfo?.imageUrl != null) artwork.saveRemote("ARTIST", artistId.toString(), "PHOTO", "THEAUDIODB", audioDbInfo.sourceId,
                audioDbInfo.imageSourceUrl, audioDbInfo.imageUrl, attribution = audioDbInfo.attribution,
                license = "Third-party artwork; TheAudioDB terms", storageAllowed = false)
            if (repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") == null && config.fanartEnabled) {
                providerResult("FANART", retryTracker) { fanart.artistArtwork(artistMbid) }.orEmpty().firstOrNull { it.imageUrl != null }?.let { image ->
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
        wikidataArtist?.wikipediaLinks.orEmpty().filter { link -> wikipediaArticle == null || link.url != wikipediaArticle.url }.forEach { link ->
            repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "wikipedia", "WIKIDATA", qid, link.url, 0.95, "CC0", null, true, true))
        }
    }

    private suspend fun enrichAlbum(track: TrackRecord, recording: RecordingCandidate, retryTracker: ProviderRetryTracker) {
        val identityKey = MetadataNormalizer.localAlbumKey(track) ?: return
        val albumId = repository.albumIdForIdentity(identityKey) ?: return
        val releaseId = recording.releaseId ?: MetadataNormalizer.validMbid(track.localMetadata.releaseMbid)
        val release = releaseId?.let { id -> providerResult("MUSICBRAINZ", retryTracker) { musicBrainz.release(id) } }
        val audioDbAlbum = release?.releaseGroupId?.takeIf { config.audioDbEnabled && config.audioDbConfigured }
            ?.let { providerResult("THEAUDIODB", retryTracker) { audioDb.album(it) } }
        val lastFmAlbum = if (audioDbAlbum?.description == null && config.lastFmEnabled && config.lastFmConfigured)
            release?.releaseGroupId?.let { providerResult("LASTFM", retryTracker) { lastFm.album(it) } } else null
        if (release != null) {
            repository.updateAlbum(release.id, AlbumEnrichment(
                identityKey = identityKey, releaseGroupMbid = release.releaseGroupId, releaseType = release.releaseType,
                artistCredit = release.artistCredit, secondaryTypes = release.secondaryTypes, releaseDate = release.releaseDate,
                originalReleaseDate = release.originalReleaseDate, country = release.country, labels = release.labels,
                barcode = release.barcode, catalogNumber = release.catalogNumber,
                genres = (release.genres + audioDbAlbum?.genres.orEmpty() + lastFmAlbum?.genres.orEmpty()).distinctBy(MetadataNormalizer::key),
                description = audioDbAlbum?.description ?: lastFmAlbum?.description,
                mediaCount = release.mediumCount, officialTrackCount = release.trackCount,
            ))
        }
        if (audioDbAlbum?.description != null) repository.saveSource(SourceRecord("ALBUM", albumId.toString(), "description", "THEAUDIODB", audioDbAlbum.sourceId,
            audioDbAlbum.sourceUrl, 0.7, "TheAudioDB terms", audioDbAlbum.attribution, false, true))
        if (lastFmAlbum != null) repository.saveSource(SourceRecord("ALBUM", albumId.toString(), "genres", "LASTFM", lastFmAlbum.sourceId,
            lastFmAlbum.sourceUrl, 0.7, "Last.fm API Terms of Use", lastFmAlbum.attribution, false, true))
        release?.let { repository.saveReleaseTracks(albumId, it.tracks) }
        resolveAlbumArtwork(track, albumId, recording, release, audioDbAlbum, retryTracker)
        enrichSingleArtwork(track, recording, release, albumId, retryTracker)
    }

    private suspend fun enrichLocalArtwork(track: TrackRecord, retryTracker: ProviderRetryTracker) {
        enrichLocalArtistArtwork(track, retryTracker)
        val albumIdentity = MetadataNormalizer.localAlbumKey(track)
        val albumId = albumIdentity?.let(repository::albumIdForIdentity)
        if (albumId != null && MetadataNormalizer.display(track.album) != null) {
            resolveAlbumArtwork(track, albumId, recording = null, knownRelease = null, knownAudioDbAlbum = null, retryTracker)
        } else {
            resolveTrackArtwork(track, retryTracker)
        }
    }

    /** Resolve album art in source order. A miss advances to the next source; an ambiguous match never does. */
    private suspend fun resolveAlbumArtwork(
        track: TrackRecord,
        albumId: UUID,
        recording: RecordingCandidate?,
        knownRelease: MusicBrainzRelease?,
        knownAudioDbAlbum: OptionalAlbumMetadata?,
        retryTracker: ProviderRetryTracker,
    ) {
        if (repository.albumHasLocalCover(albumId)) return
        val albumTitle = MetadataNormalizer.display(track.album) ?: knownRelease?.title ?: return
        val artistNames = listOfNotNull(track.albumArtist, track.artist, recording?.artistCredit, knownRelease?.artistCredit)
            .mapNotNull(MetadataNormalizer::display).distinctBy(MetadataNormalizer::key)
        if (artistNames.isEmpty()) return
        val current = repository.artworkForEntity("ALBUM", albumId.toString(), "COVER")
        if (current != null && current.provider != FALLBACK_PROVIDER) return
        val background = artistPhotoBackground(track) ?: GenericFallbackBackgrounds.choose("ALBUM", albumId.toString())

        // Keep the catalog visually complete while source lookups are pending or retrying.
        // This non-primary card never short-circuits the ordered provider queue.
        if (current == null || background != null) {
            artwork.saveFallback("ALBUM", albumId.toString(), "COVER", albumTitle, artistNames.first(), background)
        }

        val release = knownRelease?.takeIf { matchesAlbumIdentity(albumTitle, artistNames, it.title, it.artistCredit) }
            ?: localRelease(track, albumTitle, artistNames, retryTracker)
        if (retryTracker.retryAfterSeconds != null) return
        var releaseGroupId = release?.releaseGroupId
        if (releaseGroupId == null) {
            val localGroupId = MetadataNormalizer.validMbid(track.localMetadata.releaseGroupMbid)
                ?: recording?.releaseGroupId
            if (localGroupId != null && config.musicBrainzEnabled && config.musicBrainzConfigured) {
                val group = providerResult("MUSICBRAINZ", retryTracker) { musicBrainz.releaseGroup(localGroupId) }
                if (group != null && matchesAlbumIdentity(albumTitle, artistNames, group.title, group.artistCredit)) {
                    releaseGroupId = localGroupId
                }
            }
        }
        if (releaseGroupId == null && config.musicBrainzEnabled && config.musicBrainzConfigured) {
            releaseGroupId = searchLocalReleaseGroup(albumTitle, artistNames, retryTracker)
        }
        if (retryTracker.retryAfterSeconds != null) return

        // 1. The exact local edition, when verified against its album and artist tags.
        if (config.coverArtArchiveEnabled && release != null) {
            val response = providerResult("COVER_ART_ARCHIVE", retryTracker) { coverArt.release(release.id) }
            saveCoverArtBack(albumId, release.id, response?.back)
            val image = response?.front
            if (image != null) {
                val saved = artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "COVER_ART_ARCHIVE", release.id,
                    "https://coverartarchive.org/release/${release.id}", secureArchiveImage(image.thumbnail ?: image.image),
                    storageAllowed = false, width = image.width, height = image.height)
                if (saved != null) return
            }
            if (retryTracker.retryAfterSeconds != null) return
        }

        // 2. The release-group cover handles local copies with unknown edition IDs.
        if (config.coverArtArchiveEnabled && releaseGroupId != null) {
            val response = providerResult("COVER_ART_ARCHIVE", retryTracker) { coverArt.releaseGroup(releaseGroupId) }
            val image = response?.front
            if (image != null) {
                val saved = artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "COVER_ART_ARCHIVE", releaseGroupId,
                    "https://coverartarchive.org/release-group/$releaseGroupId", secureArchiveImage(image.thumbnail ?: image.image),
                    storageAllowed = false, width = image.width, height = image.height)
                if (saved != null) return
            }
            if (retryTracker.retryAfterSeconds != null) return
        }

        // 3. Commons is queried by local artist + album and only accepted when both match.
        if (config.wikimediaCommonsEnabled) {
            val context = CommonsArtworkContext(CommonsArtworkKind.ALBUM, artistNames.first(), albumTitle,
                identifiers = setOfNotNull(release?.id, releaseGroupId), artistAliases = artistNames.toSet())
            for (artist in artistNames) {
                val results = providerResult("WIKIMEDIA_COMMONS", retryTracker) {
                    commons.search("\"$artist\" \"$albumTitle\"")
                }.orEmpty()
                val selected = CommonsArtworkScorer.select(context.copy(artistName = artist), results, config.wikimediaMinImageWidth)
                if (selected != null && saveCommons("ALBUM", albumId.toString(), "COVER", selected.image, selected.score, retryTracker)) return
                if (retryTracker.retryAfterSeconds != null) return
            }
        }

        // 4. TheAudioDB is optional; exact text matches are required when no MBID exists.
        if (config.audioDbEnabled && config.audioDbConfigured) {
            var albumInfo = knownAudioDbAlbum
            if (albumInfo == null && releaseGroupId != null) {
                albumInfo = providerResult("THEAUDIODB", retryTracker) { audioDb.album(releaseGroupId) }
            }
            if (albumInfo == null) {
                for (artist in artistNames) {
                    albumInfo = providerResult("THEAUDIODB", retryTracker) { audioDb.searchAlbum(artist, albumTitle) }
                    if (albumInfo?.coverUrl != null) break
                    if (retryTracker.retryAfterSeconds != null) return
                }
            }
            if (albumInfo?.coverUrl != null) {
                val saved = artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "THEAUDIODB", albumInfo.sourceId,
                    albumInfo.sourceUrl, albumInfo.coverUrl, attribution = albumInfo.attribution,
                    license = "Third-party artwork; TheAudioDB terms", storageAllowed = false)
                if (saved != null) return
            }
            if (retryTracker.retryAfterSeconds != null) return
        }

        // 5. Fanart.tv is a final optional release-group source; its copyright is preserved.
        if (config.fanartEnabled && config.fanartConfigured && releaseGroupId != null) {
            val image = providerResult("FANART", retryTracker) { fanart.albumCover(releaseGroupId) }
            if (image != null) {
                val saved = artwork.saveRemote("ALBUM", albumId.toString(), "COVER", "FANART", image.sourceId,
                    image.sourceUrl, image.imageUrl, creator = image.copyright, attribution = image.attribution,
                    license = "Contributor copyright; Fanart.tv terms", storageAllowed = false)
                if (saved != null) return
            }
            if (retryTracker.retryAfterSeconds != null) return
        }

        if (retryTracker.retryAfterSeconds == null) {
            val finalBackground = artistPhotoBackground(track) ?: GenericFallbackBackgrounds.choose("ALBUM", albumId.toString())
            artwork.saveFallback("ALBUM", albumId.toString(), "COVER", albumTitle, artistNames.first(), finalBackground)
        }
    }

    private suspend fun localRelease(
        track: TrackRecord,
        albumTitle: String,
        artistNames: List<String>,
        retryTracker: ProviderRetryTracker,
    ): MusicBrainzRelease? {
        if (!config.musicBrainzEnabled || !config.musicBrainzConfigured) return null
        val id = MetadataNormalizer.validMbid(track.localMetadata.releaseMbid) ?: return null
        val candidate = providerResult("MUSICBRAINZ", retryTracker) { musicBrainz.release(id) } ?: return null
        return candidate.takeIf { matchesAlbumIdentity(albumTitle, artistNames, it.title, it.artistCredit) }
    }

    private suspend fun searchLocalReleaseGroup(
        albumTitle: String,
        artistNames: List<String>,
        retryTracker: ProviderRetryTracker,
    ): String? {
        for (artist in artistNames) {
            val candidates = providerResult("MUSICBRAINZ", retryTracker) {
                musicBrainz.searchReleaseGroups(albumTitle, artist)
            }.orEmpty()
            val matching = candidates.filter { matchesAlbumIdentity(albumTitle, artistNames, it.title, it.artistCredit) }
                .map { it.id }.distinct()
            if (matching.size == 1) return matching.single()
            if (retryTracker.retryAfterSeconds != null) return null
        }
        return null
    }

    private fun matchesAlbumIdentity(localTitle: String, localArtists: List<String>, candidateTitle: String, candidateArtist: String?): Boolean {
        if (MetadataMatchScorer.similarity(localTitle, candidateTitle) < 0.94) return false
        if (releaseVersionSignature(localTitle) != releaseVersionSignature(candidateTitle)) return false
        val candidateKey = MetadataNormalizer.key(candidateArtist)
        return localArtists.any { local ->
            val localKey = MetadataNormalizer.key(local)
            localKey.isNotBlank() && (MetadataMatchScorer.similarity(local, candidateArtist) >= 0.90 ||
                candidateKey == localKey || candidateKey.startsWith("$localKey ") || candidateKey.endsWith(" $localKey") || candidateKey.contains(" $localKey "))
        }
    }

    private fun releaseVersionSignature(value: String): Set<String> {
        val key = " ${MetadataNormalizer.key(value)} "
        return RELEASE_VERSION_MARKERS.filterTo(linkedSetOf()) { marker -> " ${MetadataNormalizer.key(marker)} " in key }
            .mapTo(linkedSetOf()) { marker -> when (marker) {
                "ao vivo", "live" -> "live"
                "remaster", "remastered" -> "remaster"
                else -> marker
            } }
    }

    private suspend fun saveCoverArtBack(albumId: UUID, releaseId: String, image: CoverArtImage?) {
        image ?: return
        artwork.saveRemote("ALBUM", albumId.toString(), "BACK_COVER", "COVER_ART_ARCHIVE", releaseId,
            "https://coverartarchive.org/release/$releaseId", secureArchiveImage(image.thumbnail ?: image.image),
            storageAllowed = false, width = image.width, height = image.height)
    }

    private fun secureArchiveImage(uri: URI): String = if (uri.scheme.equals("http", true))
        URI("https", uri.userInfo, uri.host, uri.port, uri.path, uri.query, uri.fragment).toString()
    else uri.toString()

    private suspend fun resolveTrackArtwork(track: TrackRecord, retryTracker: ProviderRetryTracker) {
        if (track.coverAvailable) return
        val current = repository.artworkForEntity("TRACK", track.id, "COVER")
        if (current != null && current.provider != FALLBACK_PROVIDER) return
        val title = MetadataNormalizer.display(track.title) ?: return
        val artist = MetadataNormalizer.display(track.artist ?: track.albumArtist) ?: return
        val background = artistPhotoBackground(track) ?: GenericFallbackBackgrounds.choose("TRACK", track.id)
        if (current == null || background != null) artwork.saveFallback("TRACK", track.id, "COVER", title, artist, background)
        if (config.wikimediaCommonsEnabled) {
            val images = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.search("\"$artist\" \"$title\"") }.orEmpty()
            val context = CommonsArtworkContext(CommonsArtworkKind.TRACK, artist, title)
            val selected = CommonsArtworkScorer.select(context, images, config.wikimediaMinImageWidth)
            if (selected != null && saveCommons("TRACK", track.id, "COVER", selected.image, selected.score, retryTracker)) return
        }
        if (retryTracker.retryAfterSeconds == null) {
            val finalBackground = artistPhotoBackground(track) ?: GenericFallbackBackgrounds.choose("TRACK", track.id)
            artwork.saveFallback("TRACK", track.id, "COVER", title, artist, finalBackground)
        }
    }

    /** Only a locally stored, reusable Commons portrait may be composited into a persistent card. */
    private suspend fun artistPhotoBackground(track: TrackRecord): FallbackArtworkBackground? {
        val artistNames = listOfNotNull(track.artist, track.albumArtist)
            .mapNotNull(MetadataNormalizer::display).distinctBy(MetadataNormalizer::key)
        return artistPhotoBackground(artistNames)
    }

    private suspend fun artistPhotoBackground(name: String?): FallbackArtworkBackground? =
        artistPhotoBackground(listOfNotNull(MetadataNormalizer.display(name)))

    private suspend fun artistPhotoBackground(names: List<String>): FallbackArtworkBackground? {
        for (name in names) {
            val identity = "artist:${MetadataNormalizer.key(name)}"
            val artistId = repository.artistIdForIdentity(identity) ?: continue
            val photo = repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO") ?: continue
            if (!photo.provider.equals("WIKIMEDIA_COMMONS", ignoreCase = true) || !photo.storageAllowed) continue
            if (photo.sourceUrl?.startsWith("https://commons.wikimedia.org/") != true ||
                photo.license.isNullOrBlank() || photo.attribution.isNullOrBlank()) continue
            val photoId = runCatching { UUID.fromString(photo.id) }.getOrNull() ?: continue
            val asset = runCatching { artwork.load(photoId) }.getOrNull() ?: continue
            if (!asset.storageAllowed) continue
            return FallbackArtworkBackground(asset, photo)
        }
        return null
    }

    private suspend fun enrichLocalArtistArtwork(track: TrackRecord, retryTracker: ProviderRetryTracker) {
        val localNames = listOfNotNull(track.artist, track.albumArtist).mapNotNull(MetadataNormalizer::display).distinctBy(MetadataNormalizer::key)
        for (name in localNames) {
            val identity = "artist:${MetadataNormalizer.key(name)}"
            val artistId = repository.artistIdForIdentity(identity) ?: continue
            val existing = repository.artworkForEntity("ARTIST", artistId.toString(), "PHOTO")
            if (existing != null) continue
            artwork.saveFallback("ARTIST", artistId.toString(), "AVATAR", name, null,
                GenericFallbackBackgrounds.choose("ARTIST", artistId.toString()), includeText = false)
            val names = listOf(name)
            var saved = false
            if (config.wikipediaEnabled && config.wikimediaCommonsEnabled) {
                val article = providerResult("WIKIPEDIA", retryTracker) { wikipedia.artist(names, null, emptyList()) }
                val filename = article?.pageImage
                if (filename != null) {
                    val image = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.image(filename) }
                    if (image != null) {
                        val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, name, identifiers = emptySet(), trustedAssociation = true)
                        val confidence = CommonsArtworkScorer.evaluate(context, image, config.wikimediaMinImageWidth)?.score
                        if (confidence != null) saved = saveCommons("ARTIST", artistId.toString(), "PHOTO", image, confidence, retryTracker)
                    }
                }
                if (article != null) repository.saveSource(SourceRecord("ARTIST", artistId.toString(), "article", "WIKIPEDIA",
                    article.pageId.toString(), article.url, 0.88, "CC BY-SA 4.0", "Wikipedia contributors", true, true))
            }
            if (!saved && config.wikimediaCommonsEnabled && retryTracker.retryAfterSeconds == null) {
                val images = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.search("\"$name\"") }.orEmpty()
                val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, name, artistAliases = names.toSet())
                val selected = CommonsArtworkScorer.select(context, images, config.wikimediaMinImageWidth)
                if (selected != null) saved = saveCommons("ARTIST", artistId.toString(), "PHOTO", selected.image, selected.score, retryTracker)
            }
            if (!saved && retryTracker.retryAfterSeconds == null) {
                artwork.saveFallback("ARTIST", artistId.toString(), "AVATAR", name, null,
                    GenericFallbackBackgrounds.choose("ARTIST", artistId.toString()), includeText = false)
            }
            if (retryTracker.retryAfterSeconds != null) return
        }
    }

    private suspend fun enrichSingleArtwork(
        track: TrackRecord,
        recording: RecordingCandidate,
        release: MusicBrainzRelease?,
        albumId: UUID,
        retryTracker: ProviderRetryTracker,
    ) {
        if (!config.wikimediaCommonsEnabled || !release?.releaseType.equals("Single", ignoreCase = true)) return
        val trackArtwork = repository.artworkForEntity("TRACK", track.id, "COVER")
        val albumArtwork = repository.artworkForEntity("ALBUM", albumId.toString(), "COVER")
        if (track.coverAvailable || (trackArtwork != null && trackArtwork.provider != FALLBACK_PROVIDER) ||
            repository.albumHasLocalCover(albumId) || (albumArtwork != null && albumArtwork.provider != FALLBACK_PROVIDER)) return

        val artistName = listOfNotNull(track.artist, track.albumArtist, recording.artistCredit).firstOrNull() ?: return
        val context = CommonsArtworkContext(
            CommonsArtworkKind.TRACK,
            artistName,
            track.title,
            setOfNotNull(recording.id, recording.releaseTrackId, release?.id),
        )
        val results = providerResult("WIKIMEDIA_COMMONS", retryTracker) {
            commons.search("\"$artistName\" \"${track.title}\"")
        }.orEmpty()
        val selected = CommonsArtworkScorer.select(context, results, config.wikimediaMinImageWidth) ?: return
        saveCommons("TRACK", track.id, "COVER", selected.image, selected.score, retryTracker)
    }

    private suspend fun saveCommons(
        entityType: String,
        entityId: String,
        artworkType: String,
        image: CommonsImage,
        confidence: Double,
        retryTracker: ProviderRetryTracker,
    ): Boolean {
        if (!image.reusable) {
            repository.saveSource(SourceRecord(entityType, entityId, "artworkLicense", "WIKIMEDIA_COMMONS", image.filename,
                image.pageUrl, license = image.license, attribution = image.attribution, storageAllowed = false, verified = true))
            return false
        }
        val payload = providerResult("WIKIMEDIA_COMMONS", retryTracker) { commons.download(image) } ?: return false
        val stored = try {
            artwork.saveCommons(entityType, entityId, artworkType, image, payload, confidence)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            System.err.println("metadata artwork store failed provider=WIKIMEDIA_COMMONS kind=$entityType error=${failure::class.simpleName}")
            null
        }
        if (stored != null) println("metadata artwork stored provider=WIKIMEDIA_COMMONS kind=$entityType entity=$entityId source=${image.filename}")
        return stored != null
    }

    private suspend fun <T> providerResult(provider: String, retryTracker: ProviderRetryTracker? = null, request: suspend () -> T): T? {
        val startedAt = System.nanoTime()
        return try {
            request()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ProviderRateLimitException) {
            retryTracker?.schedule(failure.retryAfterSeconds)
            System.err.println("metadata provider failed provider=$provider error=rate_limit retryAfterSeconds=${failure.retryAfterSeconds} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            null
        } catch (failure: ProviderUnavailableException) {
            retryTracker?.schedule(failure.retryAfterSeconds)
            System.err.println("metadata provider failed provider=$provider error=unavailable elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            null
        } catch (failure: Exception) {
            if (isTransientNetworkFailure(failure)) retryTracker?.schedule(null)
            System.err.println("metadata provider failed provider=$provider error=${failure::class.simpleName} elapsedMs=${(System.nanoTime() - startedAt) / 1_000_000}")
            null
        }
    }

    private fun isTransientNetworkFailure(failure: Throwable): Boolean = generateSequence(failure) { it.cause }
        .any { it is java.net.http.HttpTimeoutException || it is java.net.ConnectException || it is java.net.SocketException }

    private companion object {
        const val FALLBACK_PROVIDER = "LATENTJAM_FALLBACK"
        val RELEASE_VERSION_MARKERS = setOf("live", "ao vivo", "remaster", "remastered", "deluxe", "anniversary", "acoustic", "unplugged", "demo", "soundtrack", "greatest hits", "japan tour")
    }

    private class ProviderRetryTracker {
        var retryAfterSeconds: Long? = null
            private set

        fun schedule(delaySeconds: Long?) {
            retryAfterSeconds = maxOf(retryAfterSeconds ?: 0, delaySeconds ?: 1).coerceAtLeast(1)
        }
    }
}
