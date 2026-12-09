/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.recommendations

import br.com.vhstudio.latentjam.music.CatalogRepository
import br.com.vhstudio.latentjam.music.HistoryDto
import br.com.vhstudio.latentjam.music.TrackDto
import br.com.vhstudio.latentjam.music.TrackRecord
import br.com.vhstudio.latentjam.music.UserMusicRepository
import br.com.vhstudio.latentjam.metadata.MetadataService
import io.github.nikitasud.latentjam.smart.ScoredTrack
import io.github.nikitasud.latentjam.smart.SimilarityEngine
import io.github.nikitasud.latentjam.smart.TrackId
import io.github.nikitasud.latentjam.smart.cluster.LibraryWorld
import io.github.nikitasud.latentjam.smart.cluster.LibraryWorlds
import io.github.nikitasud.latentjam.smart.cluster.WorldNamingGroups
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.WeekFields
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class RecommendationService(
    private val repository: RecommendationRepository,
    private val catalog: CatalogRepository,
    private val userMusic: UserMusicRepository,
    private val metadata: MetadataService,
    private val engine: SimilarityEngine,
    private val musicRoot: Path,
    private val scope: CoroutineScope,
    private val ensureEngine: suspend () -> Unit,
) {
    private val builds = ConcurrentHashMap<UUID, Mutex>()
    private val jobs = ConcurrentHashMap<UUID, Job>()
    private val schedulingLock = Any()
    private val json = Json { encodeDefaults = true; explicitNulls = false }

    init { repository.recoverInterruptedBuilds() }

    suspend fun home(userId: UUID): HomeDto {
        val library = catalog.allAvailable()
        val fingerprint = libraryFingerprint(library)
        val state = repository.profileState(userId)
        val now = Instant.now()
        val retryAllowed = state.status != "FAILED" || state.refreshAfter == null || now >= state.refreshAfter
        val dirty = state.status != "FAILED" && state.status != "BUILDING" && state.builtRevision < state.revision
        val scheduledRefresh = state.status != "FAILED" && state.status != "BUILDING" && state.refreshAfter?.let { now >= it } == true
        val due = state.status == "COLD_START" || state.status == "FAILED" && retryAllowed || dirty || scheduledRefresh ||
            state.libraryFingerprint != fingerprint && retryAllowed
        if (due) scheduleBuild(userId, library, fingerprint)
        return composeHome(userId, library, if (due) state.copy(status = "BUILDING") else state)
    }

    suspend fun refresh(userId: UUID): RecommendationRefreshDto {
        repository.forceRefresh(userId)
        val library = catalog.allAvailable()
        scheduleBuild(userId, library, libraryFingerprint(library))
        return RecommendationRefreshDto("BUILDING", "BUILDING", Instant.now().toString())
    }

    suspend fun mix(userId: UUID, mixId: UUID): RecommendationMixDto? {
        val learningEnabled = userMusic.preferences(userId).learnFromHabits
        val set = repository.set(userId, mixId)?.takeIf {
            it.kind in setOf("SMART_MIX", "WEEKLY_DISCOVERY") && (learningEnabled || !it.personalized)
        } ?: return null
        val tracks = set.trackIds.mapNotNull { catalog.findTrack(it) }
        val trackDtos = decorate(tracks, userMusic.favorites(userId))
        val decoratedById = trackDtos.associateBy(TrackDto::id)
        return RecommendationMixDto(
            id = set.id.toString(), title = set.title, description = set.description,
            artworkUrl = set.artworkTrackId?.let { decoratedById[it]?.coverUrl },
            artwork = set.artworkTrackId?.let { decoratedById[it]?.artwork },
            trackCount = trackDtos.size, durationMs = tracks.sumOf { it.durationMs ?: 0L }, artistNames = tracks.mapNotNull { it.albumArtist ?: it.artist }.distinct().take(4),
            tracks = trackDtos, personalized = set.personalized,
            generatedAt = set.generatedAt.toString(), refreshAt = set.refreshAt?.toString(), context = set.context,
        )
    }

    suspend fun saveMix(userId: UUID, mixId: UUID): Pair<String, List<String>>? {
        val learningEnabled = userMusic.preferences(userId).learnFromHabits
        val set = repository.set(userId, mixId)?.takeIf {
            it.kind in setOf("SMART_MIX", "WEEKLY_DISCOVERY") && (learningEnabled || !it.personalized)
        } ?: return null
        return set.title to set.trackIds.filter { catalog.findTrack(it) != null }
    }

    fun saveFeedback(userId: UUID, trackId: String, feedback: String?) = repository.saveFeedback(userId, trackId, feedback)

    suspend fun sectionItems(userId: UUID, sectionType: String): List<HomeItemDto> =
        home(userId).sections.firstOrNull { it.type == sectionType }?.items.orEmpty()

    suspend fun recommendedTracks(userId: UUID, seedId: String? = null, limit: Int = 30): List<TrackDto> {
        val library = catalog.allAvailable()
        val inputs = userMusic.smartInputs(userId, library)
        if (library.isEmpty()) return emptyList()
        ensureEngine()
        val feedback = if (inputs.learningEnabled) repository.feedback(userId) else emptyMap()
        val contextualScores = acousticScores(library, inputs.history, inputs.favoriteTrackIds, inputs.playlistTrackIds, feedback, seedId)
        val scores = if (seedId != null && inputs.learningEnabled) {
            val tasteScores = acousticScores(library, inputs.history, inputs.favoriteTrackIds, inputs.playlistTrackIds, feedback, null)
            PersonalTasteScorer.combineContextualScores(contextualScores, tasteScores)
        } else contextualScores
        val selected = diversify(scores, library.associateBy { it.id }, limit.coerceIn(1, 100))
        val favorites = inputs.favoriteTrackIds
        return decorate(selected.map { it.first }, favorites)
    }

    private suspend fun scheduleBuild(userId: UUID, library: List<TrackRecord>, fingerprint: String) {
        val mutex = builds.computeIfAbsent(userId) { Mutex() }
        synchronized(schedulingLock) {
            if (jobs[userId]?.isActive == true || mutex.isLocked) return
            repository.markBuilding(userId)
            val job = scope.launch(Dispatchers.IO) {
                mutex.withLock {
                    try {
                        build(userId, library, fingerprint)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        repository.markFailed(userId, failure.message ?: failure::class.simpleName.orEmpty())
                        System.err.println("LatentJam recommendation refresh failed for a user: ${failure::class.simpleName}")
                    }
                }
            }
            jobs[userId] = job
            job.invokeOnCompletion {
                synchronized(schedulingLock) {
                    if (jobs[userId] === job) jobs.remove(userId)
                }
            }
        }
    }

    private suspend fun build(userId: UUID, library: List<TrackRecord>, fingerprint: String) {
        if (library.isEmpty()) {
            val state = repository.profileState(userId)
            repository.persistSnapshot(userId, state.revision, "{}", fingerprint, weekKey(Instant.now()), emptyList())
            return
        }
        ensureEngine()
        val state = repository.profileState(userId)
        val inputs = userMusic.smartInputs(userId, library)
        val feedback = if (inputs.learningEnabled) repository.feedback(userId) else emptyMap()
        val now = Instant.now()
        val byId = library.associateBy { it.id }
        val descriptors = library.map { it.descriptor(musicRoot) }
        val scores = tasteScores(inputs, feedback, now)
        val played = inputs.history.mapTo(HashSet()) { it.trackId.value }
        val worlds = try {
            val vectorSpace = engine.libraryMixVectors(descriptors.map { it.id })
            if (vectorSpace == null) emptyList() else withContext(Dispatchers.Default) {
                val discovered = LibraryWorlds.discover(descriptors, vectorSpace)
                val albumGroups = descriptors.filter { !it.album.isNullOrBlank() }
                    .groupBy { "${it.albumArtist ?: it.artist.orEmpty()}\u0000${it.album}" }
                    .mapNotNull { (_, tracks) -> tracks.firstOrNull()?.album?.let { it to tracks } }
                val names = WorldNamingGroups.of(
                    library = descriptors.mapTo(HashSet()) { it.id },
                    playlists = emptyList(), albums = albumGroups,
                )
                LibraryWorlds.namedAfterGroups(discovered, names)
            }
        } catch (failure: Throwable) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            System.err.println("LatentJam recommendation clustering unavailable: ${failure::class.simpleName}")
            emptyList()
        }

        val drafts = mutableListOf<RecommendationSetDraft>()
        val audioScores = acousticScores(library, inputs.history, inputs.favoriteTrackIds, inputs.playlistTrackIds, feedback, null)
        val worldScores = PersonalTasteScorer.worldAffinities(worlds, scores)

        if (inputs.learningEnabled) {
            val used = HashSet<String>()
            worldScores.asSequence().filter { (_, affinity) -> affinity >= MIN_MIX_AFFINITY }
                .take(MAX_SMART_MIXES).forEachIndexed { index, (world, affinity) ->
                    val worldIds = world.tracks.mapNotNull { byId[it.id.value]?.id }.distinct()
                    if (worldIds.size < MIN_MIX_TRACKS) return@forEachIndexed
                    val seeds = worldIds.filter { (scores[it] ?: 0f) > 0f }.sortedByDescending { scores[it] }
                    val seed = seeds.firstOrNull() ?: return@forEachIndexed
                    val candidates = worldIds.filter { it != seed && it !in used }
                    if (candidates.isEmpty()) return@forEachIndexed
                    val ordered = runSmartQueue(
                        byId.getValue(seed).descriptor(musicRoot), candidates.mapNotNull(byId::get).map { it.descriptor(musicRoot) },
                        MIX_TRACK_LIMIT, inputs,
                    ).map { it.value }.filter { it in byId && it !in used }.distinct().take(MIX_TRACK_LIMIT)
                    val finalIds = if (ordered.size >= MIN_MIX_TRACKS) ordered else {
                        val neighborIds = world.tracks.map { it.id.value }.filter { it != seed && it !in used }
                        (ordered + neighborIds.sortedByDescending { audioScores[it] ?: 0f }).distinct().take(MIX_TRACK_LIMIT)
                    }
                    if (finalIds.size < MIN_MIX_TRACKS) return@forEachIndexed
                    used += finalIds
                    val rep = byId[seed] ?: return@forEachIndexed
                    drafts += RecommendationSetDraft(
                        kind = "SMART_MIX", stableKey = "world:${rep.id}", title = world.name.ifBlank { "Mix ${index + 1}" },
                        description = "Uma seleção acústica ajustada ao que você tem ouvido.", personalized = true,
                        context = "Afinidade musical ${"%.2f".format(java.util.Locale.ROOT, affinity)}; agrupamento acústico da biblioteca.",
                        trackIds = finalIds, scores = audioScores, refreshAt = now.plusSeconds(MIX_REFRESH_SECONDS),
                    )
                }
        }

        val currentWeek = weekKey(now)
        val hasCurrentWeek = repository.sets(userId, setOf("WEEKLY_DISCOVERY")).any { it.stableKey == currentWeek }
        if (!hasCurrentWeek) {
            val unseen = audioScores.entries.asSequence()
                .filter { (id, _) -> id !in played && feedback[id] != "NOT_INTERESTED" }
                .sortedByDescending { it.value }.map { it.key }.toList()
            val chosen = if (unseen.size >= 12) diversifyIds(unseen, byId, WEEKLY_TRACK_LIMIT)
                else diverseWorldDiscovery(worlds, byId, played, feedback, WEEKLY_TRACK_LIMIT)
            if (chosen.isNotEmpty()) drafts += RecommendationSetDraft(
                kind = "WEEKLY_DISCOVERY", stableKey = currentWeek, title = "Descobertas da semana",
                description = if (inputs.learningEnabled && inputs.history.isNotEmpty()) "Faixas inéditas próximas das suas afinidades acústicas." else "Uma descoberta acústica variada do acervo local.",
                personalized = inputs.learningEnabled && inputs.history.isNotEmpty(), context = "Semana $currentWeek; somente faixas disponíveis localmente.",
                weekKey = currentWeek, trackIds = chosen, scores = audioScores, refreshAt = weekEnd(now),
            )
        }

        val refreshed = now.plusSeconds(COLLECTION_REFRESH_SECONDS)
        if (inputs.learningEnabled) {
            val recentIds = inputs.history.asSequence().filter { now.toEpochMilli() - it.startedAtMs < DAYS_30_MS }
                .map { it.trackId.value }.toSet()
            val recommended = diversify(audioScores.entries.asSequence()
                .filter { (id, score) -> id !in recentIds && score > 0f && feedback[id] != "NOT_INTERESTED" }
                .sortedByDescending { it.value }.mapNotNull { (id, score) -> byId[id]?.let { it to score } }
                .toList(), byId, RECOMMENDED_TRACK_LIMIT)
            if (recommended.isNotEmpty()) drafts += RecommendationSetDraft(
                kind = "RECOMMENDED_TRACKS", stableKey = "for-you", title = "Músicas para você",
                description = "Sugestões acústicas calculadas a partir das faixas que você escolheu ouvir.", personalized = true,
                context = "Similaridade acústica combinada com seu histórico, favoritos e feedback.",
                trackIds = recommended.map { it.first.id }, scores = recommended.associate { it.first.id to it.second }, refreshAt = refreshed,
            )

            val rediscored = inputs.history.asSequence().filter { it.trackId.value in byId && now.toEpochMilli() - it.startedAtMs >= DAYS_30_MS }
                .distinctBy { it.trackId.value }.map { it.trackId.value }
                .filter { feedback[it] != "NOT_INTERESTED" }.take(REDISCOVER_TRACK_LIMIT).toList()
            if (rediscored.isNotEmpty()) drafts += RecommendationSetDraft(
                kind = "REDISCOVER", stableKey = "rediscover", title = "Redescubra sua biblioteca",
                description = "Faixas que você ouviu antes e não aparecem há algum tempo.", personalized = true,
                context = "Histórico pessoal anterior aos últimos 30 dias.", trackIds = rediscored,
                scores = rediscored.associateWith { 0.5f }, refreshAt = refreshed,
            )

            val continueIds = userMusic.history(userId, 100).asSequence()
                .filter { !it.completed && !it.skipped && it.durationMs != null && it.playedMs >= CONTINUE_MIN_MS && it.playedMs < it.durationMs * CONTINUE_MAX_FRACTION }
                .map { it.trackId }.filter { it in byId }.distinct().take(CONTINUE_TRACK_LIMIT).toList()
            if (continueIds.isNotEmpty()) drafts += RecommendationSetDraft(
                kind = "CONTINUE_LISTENING", stableKey = "continue", title = "Continue ouvindo",
                description = "Retome as faixas que ficaram pela metade.", personalized = true, context = "Progresso de reprodução salvo localmente.",
                trackIds = continueIds, refreshAt = now.plusSeconds(CONTINUE_REFRESH_SECONDS),
            )
        }

        val summary = ProfileSummary(
            positiveTrackCount = scores.count { it.value > 0f },
            favoriteCount = inputs.favoriteTrackIds.size,
            affinityGroups = worldScores.take(MAX_SMART_MIXES).map { ProfileAffinity(it.first.name, it.second, it.first.tracks.size) },
            learningEnabled = inputs.learningEnabled,
            personalized = inputs.learningEnabled && scores.any { it.value > 0f },
        )
        repository.persistSnapshot(userId, state.revision, json.encodeToString(summary), fingerprint, currentWeek, drafts)
    }

    private suspend fun runSmartQueue(
        seed: io.github.nikitasud.latentjam.smart.TrackDescriptor,
        candidates: List<io.github.nikitasud.latentjam.smart.TrackDescriptor>,
        length: Int,
        inputs: br.com.vhstudio.latentjam.music.SmartInputs,
    ): List<TrackId> {
        val lock = smartQueueLock
        return lock.withLock {
            engine.forgetWalks()
            try { engine.continueSmartQueue(seed, candidates, length, inputs.history, inputs.playlists, emptyList(), inputs.personal) }
            finally { engine.forgetWalks() }
        }
    }

    private suspend fun acousticScores(
        library: List<TrackRecord>,
        history: List<io.github.nikitasud.latentjam.smart.SmartHistoryEvent>,
        favorites: Set<String>,
        playlistTracks: Set<String>,
        feedback: Map<String, String>,
        explicitSeed: String?,
    ): Map<String, Float> {
        val byId = library.associateBy { it.id }
        if (explicitSeed != null && explicitSeed in byId) {
            val hits: List<ScoredTrack> = engine.audioNeighbours(TrackId(explicitSeed), AUDIO_NEIGHBOR_LIMIT)
            return hits.asSequence().filter {
                it.trackId.value in byId && it.trackId.value != explicitSeed && feedback[it.trackId.value] != "NOT_INTERESTED"
            }
                .associate { it.trackId.value to it.score.coerceAtLeast(0f) }
        }
        val seedWeights = tasteScores(history, favorites, playlistTracks, feedback)
        val seeds = seedWeights.entries.asSequence().filter { it.value != 0f && it.key in byId }
            .sortedByDescending { kotlin.math.abs(it.value) }.take(MAX_ACOUSTIC_SEEDS).toList()
        if (seeds.isEmpty()) return emptyMap()
        val scores = HashMap<String, Float>()
        for ((seed, weight) in seeds) {
            val hits: List<ScoredTrack> = engine.audioNeighbours(TrackId(seed), AUDIO_NEIGHBOR_LIMIT)
            hits.forEach { hit ->
                val candidate = hit.trackId.value
                if (candidate in byId && candidate != seed && feedback[candidate] != "NOT_INTERESTED") {
                    scores[candidate] = (scores[candidate] ?: 0f) + hit.score.coerceAtLeast(0f) * weight
                }
            }
        }
        return scores.filterValues { it > 0f }
    }

    private fun tasteScores(
        inputs: br.com.vhstudio.latentjam.music.SmartInputs,
        feedback: Map<String, String>,
        now: Instant,
    ): Map<String, Float> = PersonalTasteScorer.trackScores(inputs.history, inputs.favoriteTrackIds, inputs.playlistTrackIds, feedback, now)

    private fun tasteScores(
        history: List<io.github.nikitasud.latentjam.smart.SmartHistoryEvent>,
        favorites: Set<String>,
        playlistTracks: Set<String>,
        feedback: Map<String, String>,
        now: Instant = Instant.now(),
    ): Map<String, Float> = PersonalTasteScorer.trackScores(history, favorites, playlistTracks, feedback, now)

    private fun diversify(
        scored: List<Pair<TrackRecord, Float>>,
        @Suppress("UNUSED_PARAMETER") byId: Map<String, TrackRecord>,
        limit: Int,
    ): List<Pair<TrackRecord, Float>> {
        val sorted = scored.sortedByDescending { it.second }
        val counts = HashMap<String, Int>()
        val selected = ArrayList<Pair<TrackRecord, Float>>(limit)
        sorted.forEach { (track, score) ->
            if (selected.size >= limit) return@forEach
            val artist = normalize(track.albumArtist ?: track.artist)
            if (artist.isNotEmpty() && (counts[artist] ?: 0) >= MAX_RECOMMENDED_PER_ARTIST) return@forEach
            selected += track to score
            if (artist.isNotEmpty()) counts[artist] = (counts[artist] ?: 0) + 1
        }
        return selected
    }

    private fun diversify(
        scores: Map<String, Float>, byId: Map<String, TrackRecord>, limit: Int,
    ): List<Pair<TrackRecord, Float>> = diversify(scores.entries.mapNotNull { (id, score) -> byId[id]?.let { it to score } }, byId, limit)

    private fun diversifyIds(ids: List<String>, byId: Map<String, TrackRecord>, limit: Int): List<String> =
        diversify(ids.mapNotNull { id -> byId[id]?.let { it to 1f } }, byId, limit).map { it.first.id }

    private fun diverseWorldDiscovery(
        worlds: List<LibraryWorld>, byId: Map<String, TrackRecord>, played: Set<String>, feedback: Map<String, String>, limit: Int,
    ): List<String> {
        val selected = LinkedHashSet<String>()
        for (world in worlds) {
            world.tracks.asSequence().map { it.id.value }
                .filter { it in byId && it !in played && feedback[it] != "NOT_INTERESTED" }
                .take(3).forEach(selected::add)
            if (selected.size >= limit) break
        }
        if (selected.size < limit) worlds.asSequence().flatMap { it.tracks.asSequence() }.map { it.id.value }
            .filter { it in byId && it !in played && feedback[it] != "NOT_INTERESTED" }.forEach { id ->
                selected += id
                if (selected.size >= limit) return@forEach
            }
        return selected.take(limit)
    }

    private suspend fun composeHome(userId: UUID, library: List<TrackRecord>, state: RecommendationProfileState): HomeDto {
        val records = repository.sets(userId)
        val byId = library.associateBy { it.id }
        val favoriteIds = userMusic.favorites(userId)
        val recentlyAdded = if (library.isNotEmpty()) catalog.recentlyAdded(12) else emptyList()
        val decorationTracks = (records.flatMap { it.trackIds }.mapNotNull(byId::get) + recentlyAdded)
            .distinctBy { it.id }
        val decoratedById = decorate(decorationTracks, favoriteIds).associateBy { it.id }
        val sections = mutableListOf<HomeSectionDto>()
        fun section(kind: String, title: String, description: String? = null) {
            val found = records.filter { it.kind == kind && it.trackIds.isNotEmpty() }
            if (found.isEmpty()) return
            val items = if (kind == "SMART_MIX" || kind == "WEEKLY_DISCOVERY") {
                found.mapNotNull { set ->
                    val tracks = set.trackIds.mapNotNull(byId::get)
                    if (tracks.isEmpty()) null else HomeItemDto(
                        id = set.id.toString(), type = "MIX", title = set.title, description = set.description,
                        artworkUrl = set.artworkTrackId?.let { decoratedById[it]?.coverUrl },
                        artwork = set.artworkTrackId?.let { decoratedById[it]?.artwork },
                        trackIds = tracks.map { it.id }, mixId = set.id.toString(), trackCount = tracks.size,
                        durationMs = set.durationMs, artistNames = set.artistNames, available = true,
                    )
                }
            } else {
                found.flatMap { set ->
                    set.trackIds.mapNotNull(byId::get).mapNotNull { track ->
                        val dto = decoratedById[track.id] ?: return@mapNotNull null
                        HomeItemDto(
                            id = track.id, type = "TRACK", title = track.title, description = track.artist,
                            artworkUrl = dto.coverUrl, artwork = dto.artwork, track = dto, trackIds = listOf(track.id),
                            trackCount = 1, durationMs = track.durationMs,
                            artistNames = listOfNotNull(track.albumArtist ?: track.artist), available = track.available,
                        )
                    }
                }
            }
            sections += HomeSectionDto(
                id = kind, type = when (kind) {
                    "SMART_MIX" -> "SMART_MIXES"
                    "WEEKLY_DISCOVERY" -> "WEEKLY_DISCOVERY"
                    "CONTINUE_LISTENING" -> "CONTINUE_LISTENING"
                    "REDISCOVER" -> "REDISCOVER"
                    else -> "RECOMMENDED_TRACKS"
                }, title = title, description = description ?: found.first().description,
                personalized = found.any { it.personalized },
                items = items, generatedAt = found.first().generatedAt.toString(), refreshAt = found.mapNotNull { it.refreshAt }.minOrNull()?.toString(),
                context = found.first().context,
            )
        }
        section("SMART_MIX", "Feito para você", "Mixes formados a partir dos seus grupos de afinidade acústica.")
        section("WEEKLY_DISCOVERY", "Descobertas da semana", "Uma seleção local estável durante esta semana.")
        section("CONTINUE_LISTENING", "Continue ouvindo", "Retome de onde você parou.")
        section("RECOMMENDED_TRACKS", "Músicas para você", "Similaridade acústica e sinais pessoais.")
        section("REDISCOVER", "Redescubra sua biblioteca", "Faixas que você ouviu antes e pode querer revisitar.")

        val topTrackSet = records.firstOrNull { it.kind == "RECOMMENDED_TRACKS" }
        val recommendationsGeneratedAt = topTrackSet?.generatedAt?.toString() ?: Instant.now().toString()
        val recommendationsRefreshAt = topTrackSet?.refreshAt?.toString()
        val recommendedPool = topTrackSet?.trackIds.orEmpty().mapNotNull(byId::get)
        val artistItems = recommendedPool.groupBy { normalize(it.albumArtist ?: it.artist) }
            .filterKeys(String::isNotBlank).mapNotNull { (key, tracks) ->
                val representative = tracks.firstOrNull() ?: return@mapNotNull null
                val trackDto = decoratedById[representative.id]
                HomeItemDto(
                    id = "artist:${key.hashCode()}", type = "ARTIST", title = representative.albumArtist ?: representative.artist ?: return@mapNotNull null,
                    description = "${tracks.distinctBy { it.id }.size} faixas recomendadas", artworkUrl = trackDto?.coverUrl, artwork = trackDto?.artwork,
                    track = trackDto, trackIds = tracks.distinctBy { it.id }.map { it.id }, artistNames = listOf(representative.albumArtist ?: representative.artist.orEmpty()),
                    artistName = representative.albumArtist ?: representative.artist,
                )
            }.take(8)
        if (artistItems.isNotEmpty()) sections += HomeSectionDto(
            id = "recommended-artists", type = "RECOMMENDED_ARTISTS", title = "Artistas que combinam com você",
            description = "Artistas agregados pelas faixas com maior afinidade acústica.", personalized = true,
            items = artistItems, generatedAt = recommendationsGeneratedAt, refreshAt = recommendationsRefreshAt,
            context = "Afinidade agregada somente entre faixas disponíveis localmente.",
        )
        val albumItems = recommendedPool.filter { !it.album.isNullOrBlank() }.groupBy { "${normalize(it.albumArtist ?: it.artist)}\u0000${normalize(it.album)}" }
            .mapNotNull { (_, tracks) ->
                val representative = tracks.firstOrNull() ?: return@mapNotNull null
                val title = representative.album ?: return@mapNotNull null
                val trackDto = decoratedById[representative.id]
                HomeItemDto(
                    id = "album:${representative.id}", type = "ALBUM", title = title,
                    description = representative.albumArtist ?: representative.artist,
                    artworkUrl = trackDto?.coverUrl, artwork = trackDto?.artwork, track = trackDto, trackIds = tracks.distinctBy { it.id }.map { it.id },
                    trackCount = tracks.distinctBy { it.id }.size, artistNames = listOfNotNull(representative.albumArtist ?: representative.artist),
                    albumName = title, artistName = representative.albumArtist ?: representative.artist,
                )
            }.take(8)
        if (albumItems.isNotEmpty()) sections += HomeSectionDto(
            id = "recommended-albums", type = "RECOMMENDED_ALBUMS", title = "Álbuns para explorar",
            description = "Álbuns locais agregados pelas faixas recomendadas.", personalized = true,
            items = albumItems, generatedAt = recommendationsGeneratedAt, refreshAt = recommendationsRefreshAt,
            context = "Somente álbuns com faixas reproduzíveis na biblioteca.",
        )

        if (library.isNotEmpty()) {
            if (recentlyAdded.isNotEmpty()) sections += HomeSectionDto(
                id = "recently-added", type = "RECENTLY_ADDED", title = "Adicionadas recentemente",
                description = "Faixas que entraram há pouco na biblioteca compartilhada.", personalized = false,
                items = recentlyAdded.mapNotNull { track -> decoratedById[track.id]?.let { dto -> HomeItemDto(
                    id = track.id, type = "TRACK", title = track.title, artworkUrl = dto.coverUrl, artwork = dto.artwork, track = dto,
                    trackIds = listOf(track.id), available = track.available,
                ) } }, generatedAt = Instant.now().toString(), context = "Biblioteca compartilhada.",
            )
        }

        val preferenceEnabled = userMusic.preferences(userId).learnFromHabits
        val profilePersonalized = profileSummaryPersonalized(state.summary)
        val learned = preferenceEnabled && profilePersonalized && state.generatedAt != null
        val status = when {
            state.status == "BUILDING" -> "BUILDING"
            state.status == "FAILED" -> "FAILED"
            state.generatedAt != null -> "READY"
            else -> "COLD_START"
        }
        val safeSections = if (!preferenceEnabled) {
            sections.filterNot(HomeSectionDto::personalized)
        } else sections
        return HomeDto(
            generatedAt = state.generatedAt?.toString() ?: Instant.now().toString(), personalized = learned,
            learningEnabled = preferenceEnabled, profileStatus = status, sections = safeSections,
        )
    }

    private fun decorate(tracks: List<TrackRecord>, favorites: Set<String>): List<TrackDto> {
        val dtos = tracks.map { it.dto(it.id in favorites) }
        val artwork = metadata.repository.trackArtworkDescriptors(dtos.map(TrackDto::id))
        return dtos.map { dto -> artwork[dto.id]?.let { dto.copy(coverUrl = it.url, artwork = it) } ?: dto }
    }

    private fun libraryFingerprint(library: List<TrackRecord>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        library.sortedBy { it.id }.forEach { track ->
            digest.update(track.id.toByteArray())
            digest.update(0.toByte())
            digest.update(track.sourceRevision.toByteArray())
            digest.update(0.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun weekKey(instant: Instant): String {
        val date = LocalDate.ofInstant(instant, ZoneOffset.UTC)
        val fields = WeekFields.ISO
        return "${date.get(fields.weekBasedYear())}-W${date.get(fields.weekOfWeekBasedYear()).toString().padStart(2, '0')}"
    }

    private fun weekEnd(instant: Instant): Instant {
        val date = LocalDate.ofInstant(instant, ZoneOffset.UTC)
        val nextMonday = date.with(WeekFields.ISO.dayOfWeek(), 1).plusWeeks(1)
        return nextMonday.atStartOfDay(ZoneOffset.UTC).toInstant()
    }

    private fun normalize(value: String?): String = value.orEmpty().trim().lowercase().replace(Regex("\\s+"), " ")

    @Serializable private data class ProfileSummary(
        val positiveTrackCount: Int,
        val favoriteCount: Int,
        val affinityGroups: List<ProfileAffinity>,
        val learningEnabled: Boolean,
        val personalized: Boolean,
    )
    @Serializable private data class ProfileAffinity(val name: String, val score: Float, val trackCount: Int)

    private companion object {
        const val MAX_SMART_MIXES = 6
        const val MIN_MIX_TRACKS = 5
        const val MIX_TRACK_LIMIT = 25
        const val WEEKLY_TRACK_LIMIT = 25
        const val RECOMMENDED_TRACK_LIMIT = 25
        const val REDISCOVER_TRACK_LIMIT = 20
        const val CONTINUE_TRACK_LIMIT = 12
        const val MAX_ACOUSTIC_SEEDS = 12
        const val AUDIO_NEIGHBOR_LIMIT = 120
        const val MAX_RECOMMENDED_PER_ARTIST = 3
        const val MIN_MIX_AFFINITY = 0.03f
        const val MIX_REFRESH_SECONDS = 86_400L
        const val COLLECTION_REFRESH_SECONDS = 3_600L
        const val CONTINUE_REFRESH_SECONDS = 900L
        const val CONTINUE_MIN_MS = 15_000L
        const val CONTINUE_MAX_FRACTION = 0.9
        const val DAYS_30_MS = 30L * 24 * 60 * 60 * 1000
        val smartQueueLock = Mutex()
    }
}
