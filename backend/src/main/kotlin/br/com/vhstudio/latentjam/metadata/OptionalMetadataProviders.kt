/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import java.net.URI
import java.time.Duration

internal data class OptionalArtistMetadata(
    val provider: String,
    val sourceId: String?,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val country: String? = null,
    val website: String? = null,
    val imageUrl: String? = null,
    val imageSourceUrl: String? = null,
    val attribution: String? = null,
)

internal data class OptionalAlbumMetadata(
    val provider: String,
    val sourceId: String?,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val coverUrl: String? = null,
    val sourceUrl: String? = null,
    val attribution: String? = null,
    val releaseGroupMbid: String? = null,
)

internal data class OptionalArtworkMetadata(
    val provider: String,
    val sourceId: String?,
    val imageUrl: String,
    val sourceUrl: String?,
    val attribution: String? = null,
    val copyright: String? = null,
)

internal data class OptionalTrackMetadata(
    val provider: String,
    val sourceId: String?,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val composers: List<String> = emptyList(),
    val sourceUrl: String? = null,
    val attribution: String? = null,
)

internal class TheAudioDbProvider(private val http: MetadataHttpClient, private val config: MetadataConfig) {
    private val limiter = ProviderRateLimiter(Duration.ofSeconds(2)) // Free tier: 30 requests/minute.

    suspend fun artist(mbid: String): OptionalArtistMetadata? {
        if (!config.audioDbEnabled || !config.audioDbConfigured) return null
        val key = requireNotNull(config.audioDbApiKey)
        val uri = URI.create("https://www.theaudiodb.com/api/v1/json/$key/artist-mb.php?i=${encodeQuery(mbid)}")
        val body = http.getJson("THEAUDIODB", uri, 30L * 24 * 3600, limiter, cacheKey = "artist:${privateCacheKey(mbid)}") ?: return null
        val row = body.obj()["artists"].array().firstOrNull()?.obj() ?: return null
        val thumb = row.string("strArtistThumb")?.takeIf(String::isNotBlank)
        return OptionalArtistMetadata(
            provider = "THEAUDIODB", sourceId = row.string("idArtist"),
            description = MetadataNormalizer.plainText(row.string("strBiographyPTBR") ?: row.string("strBiographyEN")),
            genres = listOfNotNull(row.string("strGenre"), row.string("strStyle")).flatMap(MetadataNormalizer::splitValues),
            country = row.string("strCountry"), website = safeWebUrl(row.string("strWebsite")),
            imageUrl = thumb, imageSourceUrl = "https://www.theaudiodb.com/artist/${row.string("idArtist").orEmpty()}",
            attribution = "TheAudioDB — ${row.string("strArtist").orEmpty()} (theaudiodb.com)",
        )
    }

    suspend fun album(releaseGroupMbid: String): OptionalAlbumMetadata? {
        if (!config.audioDbEnabled || !config.audioDbConfigured) return null
        val key = requireNotNull(config.audioDbApiKey)
        val valid = MetadataNormalizer.validMbid(releaseGroupMbid) ?: return null
        val uri = URI.create("https://www.theaudiodb.com/api/v1/json/$key/album-mb.php?i=$valid")
        val row = http.getJson("THEAUDIODB", uri, 30L * 24 * 3600, limiter, cacheKey = "album:${privateCacheKey(valid)}")
            ?.obj()?.get("album")?.array()?.firstOrNull()?.obj() ?: return null
        val year = row.string("intYearReleased")
        val title = row.string("strAlbum").orEmpty()
        return OptionalAlbumMetadata("THEAUDIODB", row.string("idAlbum"),
            MetadataNormalizer.plainText(row.string("strDescriptionPT") ?: row.string("strDescriptionEN")),
            listOfNotNull(row.string("strGenre"), row.string("strStyle")).flatMap(MetadataNormalizer::splitValues),
            row.string("strAlbumThumb"), "https://www.theaudiodb.com/album/${row.string("idAlbum").orEmpty()}",
            "TheAudioDB — $title${year?.let { " ($it)" }.orEmpty()} (theaudiodb.com)",
            MetadataNormalizer.validMbid(row.string("strMusicBrainzID")))
    }

    suspend fun searchAlbum(artist: String, album: String): OptionalAlbumMetadata? {
        if (!config.audioDbEnabled || !config.audioDbConfigured) return null
        val normalizedArtist = MetadataNormalizer.display(artist) ?: return null
        val normalizedAlbum = MetadataNormalizer.display(album) ?: return null
        val key = requireNotNull(config.audioDbApiKey)
        val cacheKey = "album-search:${privateCacheKey(MetadataNormalizer.key(normalizedArtist) + "|" + MetadataNormalizer.key(normalizedAlbum))}"
        val uri = URI.create("https://www.theaudiodb.com/api/v1/json/$key/searchalbum.php?s=${encodeQuery(normalizedArtist)}&a=${encodeQuery(normalizedAlbum)}")
        val rows = http.getJson("THEAUDIODB", uri, 14L * 24 * 3600, limiter, cacheKey = cacheKey)
            ?.obj()?.get("album")?.array().orEmpty()
        val matches = rows.mapNotNull { element ->
            val row = element.obj()
            val title = MetadataNormalizer.display(row.string("strAlbum")) ?: return@mapNotNull null
            val creditedArtist = MetadataNormalizer.display(row.string("strArtist")) ?: return@mapNotNull null
            val titleScore = MetadataMatchScorer.similarity(normalizedAlbum, title)
            val artistScore = MetadataMatchScorer.similarity(normalizedArtist, creditedArtist)
            val score = titleScore * 0.65 + artistScore * 0.35
            if (titleScore < 0.96 || artistScore < 0.90) return@mapNotNull null
            row to score
        }.sortedByDescending { it.second }
        val best = matches.firstOrNull() ?: return null
        if (matches.drop(1).any { best.second - it.second < 0.03 }) return null
        val row = best.first
        val id = row.string("idAlbum")
        val title = row.string("strAlbum").orEmpty()
        val year = row.string("intYearReleased")
        return OptionalAlbumMetadata(
            provider = "THEAUDIODB",
            sourceId = id,
            description = MetadataNormalizer.plainText(row.string("strDescriptionPT") ?: row.string("strDescriptionEN")),
            genres = listOfNotNull(row.string("strGenre"), row.string("strStyle")).flatMap(MetadataNormalizer::splitValues),
            coverUrl = row.string("strAlbumThumb"),
            sourceUrl = "https://www.theaudiodb.com/album/${id.orEmpty()}",
            attribution = "TheAudioDB — $title${year?.let { " ($it)" }.orEmpty()} (theaudiodb.com)",
            releaseGroupMbid = MetadataNormalizer.validMbid(row.string("strMusicBrainzID")),
        )
    }

    suspend fun track(recordingMbid: String): OptionalTrackMetadata? {
        if (!config.audioDbEnabled || !config.audioDbConfigured) return null
        val key = requireNotNull(config.audioDbApiKey)
        val valid = MetadataNormalizer.validMbid(recordingMbid) ?: return null
        val uri = URI.create("https://www.theaudiodb.com/api/v1/json/$key/track-mb.php?i=$valid")
        val row = http.getJson("THEAUDIODB", uri, 30L * 24 * 3600, limiter, cacheKey = "track:${privateCacheKey(valid)}")
            ?.obj()?.get("track")?.array()?.firstOrNull()?.obj() ?: return null
        return OptionalTrackMetadata("THEAUDIODB", row.string("idTrack"),
            MetadataNormalizer.plainText(row.string("strDescriptionEN")),
            listOfNotNull(row.string("strGenre"), row.string("strStyle")).flatMap(MetadataNormalizer::splitValues),
            MetadataNormalizer.splitValues(row.string("strComposer")),
            "https://www.theaudiodb.com/track/${row.string("idTrack").orEmpty()}", "TheAudioDB (theaudiodb.com)")
    }
}

internal class LastFmProvider(private val http: MetadataHttpClient, private val config: MetadataConfig) {
    private val limiter = ProviderRateLimiter(Duration.ofMillis(750))

    suspend fun artist(mbid: String): OptionalArtistMetadata? {
        if (!config.lastFmEnabled || !config.lastFmConfigured) return null
        val uri = URI.create("https://ws.audioscrobbler.com/2.0/?method=artist.getinfo&mbid=${encodeQuery(mbid)}&api_key=${encodeQuery(requireNotNull(config.lastFmApiKey))}&format=json")
        val body = http.getJson("LASTFM", uri, 24L * 3600, limiter, cacheKey = "artist:${privateCacheKey(mbid + config.lastFmApiKey)}") ?: return null
        val row = body.obj()["artist"].obj()
        if (row.isEmpty()) return null
        val tags = row["tags"].obj()["tag"].array().mapNotNull { it.obj().string("name") }.distinctBy(MetadataNormalizer::key)
        val bio = row["bio"].obj().string("content") ?: row["bio"].obj().string("summary")
        val url = safeWebUrl(row.string("url"))
        return OptionalArtistMetadata("LASTFM", mbid, MetadataNormalizer.plainText(bio), tags, website = url,
            imageSourceUrl = url, attribution = "Last.fm (${url ?: "last.fm"})")
    }

    suspend fun album(mbid: String): OptionalAlbumMetadata? {
        val row = info("album.getinfo", mbid)?.get("album")?.obj() ?: return null
        val url = safeWebUrl(row.string("url"))
        return OptionalAlbumMetadata("LASTFM", mbid, MetadataNormalizer.plainText(row["wiki"].obj().string("content") ?: row["wiki"].obj().string("summary")),
            tags(row), sourceUrl = url, attribution = "Last.fm (${url ?: "last.fm"})")
    }

    suspend fun track(mbid: String): OptionalTrackMetadata? {
        val row = info("track.getinfo", mbid)?.get("track")?.obj() ?: return null
        val url = safeWebUrl(row.string("url"))
        return OptionalTrackMetadata("LASTFM", mbid, MetadataNormalizer.plainText(row["wiki"].obj().string("content") ?: row["wiki"].obj().string("summary")),
            tags(row), sourceUrl = url, attribution = "Last.fm (${url ?: "last.fm"})")
    }

    private suspend fun info(method: String, mbid: String): kotlinx.serialization.json.JsonObject? {
        if (!config.lastFmEnabled || !config.lastFmConfigured || MetadataNormalizer.validMbid(mbid) == null) return null
        val uri = URI.create("https://ws.audioscrobbler.com/2.0/?method=$method&mbid=${encodeQuery(mbid)}&api_key=${encodeQuery(requireNotNull(config.lastFmApiKey))}&format=json")
        return http.getJson("LASTFM", uri, 24L * 3600, limiter,
            cacheKey = "$method:${privateCacheKey(mbid + config.lastFmApiKey)}")?.obj()
    }

    private fun tags(row: kotlinx.serialization.json.JsonObject): List<String> = row["tags"].obj()["tag"].array()
        .mapNotNull { it.obj().string("name") }.distinctBy(MetadataNormalizer::key)
}

internal class FanartProvider(private val http: MetadataHttpClient, private val config: MetadataConfig) {
    private val limiter = ProviderRateLimiter(Duration.ofSeconds(1))

    suspend fun artistArtwork(mbid: String): List<OptionalArtistMetadata> {
        if (!config.fanartEnabled || !config.fanartConfigured) return emptyList()
        val key = requireNotNull(config.fanartApiKey)
        val uri = URI.create("https://webservice.fanart.tv/v3/music/${MetadataNormalizer.validMbid(mbid) ?: return emptyList()}?api_key=${encodeQuery(key)}")
        val body = http.getJson("FANART", uri, 7L * 24 * 3600, limiter, cacheKey = "artist:${privateCacheKey(mbid + key)}") ?: return emptyList()
        val result = mutableListOf<OptionalArtistMetadata>()
        listOf("artistthumb", "artistbackground", "musicbanner").forEach { field ->
            body.obj()[field].array().firstNotNullOfOrNull { it.obj().string("url") }?.let { image ->
                result += OptionalArtistMetadata("FANART", mbid, imageUrl = image,
                    imageSourceUrl = "https://fanart.tv/artist/${mbid}", attribution = "fanart.tv — artist artwork")
            }
        }
        return result
    }

    suspend fun albumCover(releaseGroupMbid: String): OptionalArtworkMetadata? {
        if (!config.fanartEnabled || !config.fanartConfigured) return null
        val id = MetadataNormalizer.validMbid(releaseGroupMbid) ?: return null
        val key = requireNotNull(config.fanartApiKey)
        val uri = URI.create("https://webservice.fanart.tv/v3/music/$id?api_key=${encodeQuery(key)}")
        val body = http.getJson("FANART", uri, 7L * 24 * 3600, limiter,
            cacheKey = "album:${privateCacheKey(id + key)}") ?: return null
        val albumRows = body.obj()["albums"].obj()[id].obj()["albumcover"].array()
        val selected = albumRows.mapNotNull { element ->
            val row = element.obj()
            val image = row.string("url")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            Triple(row.int("likes") ?: 0, row, image)
        }.maxByOrNull { it.first } ?: return null
        val row = selected.second
        val copyright = row.string("copyright")?.takeIf(String::isNotBlank)
        val copyrightLink = safeWebUrl(row.string("copyright_link"))
        return OptionalArtworkMetadata(
            provider = "FANART",
            sourceId = row.string("id") ?: id,
            imageUrl = selected.third,
            sourceUrl = copyrightLink ?: "https://fanart.tv/",
            attribution = listOfNotNull(copyright, copyrightLink).joinToString(" — ").ifBlank { "Fanart.tv; direitos mantidos por seus titulares" },
            copyright = copyright,
        )
    }
}

private fun safeWebUrl(value: String?): String? = value?.trim()?.takeIf { raw ->
    runCatching { URI.create(raw).let { it.scheme in setOf("https", "http") && it.host != null && it.userInfo == null } }.getOrDefault(false)
}
