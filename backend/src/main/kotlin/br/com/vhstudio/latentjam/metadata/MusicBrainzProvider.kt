/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.time.Duration

internal data class MusicBrainzArtist(
    val id: String,
    val name: String,
    val sortName: String?,
    val type: String?,
    val country: String?,
    val area: String?,
    val beginDate: String?,
    val endDate: String?,
    val aliases: List<String>,
    val genres: List<String>,
    val description: String?,
    val website: String?,
    val wikidataId: String?,
    val members: List<String>,
)

internal data class MusicBrainzRelease(
    val id: String,
    val title: String,
    val releaseGroupId: String?,
    val releaseType: String?,
    val secondaryTypes: List<String>,
    val releaseDate: String?,
    val originalReleaseDate: String?,
    val country: String?,
    val labels: List<String>,
    val barcode: String?,
    val catalogNumber: String?,
    val genres: List<String>,
    val mediumCount: Int?,
    val trackCount: Int?,
    val artistCredit: String?,
    val tracks: List<ReleaseTrackMetadata>,
)

internal data class MusicBrainzReleaseGroupCandidate(
    val id: String,
    val title: String,
    val artistCredit: String?,
    val primaryType: String?,
    val searchScore: Int?,
)

internal data class ReleaseTrackMetadata(
    val trackMbid: String?,
    val recordingMbid: String?,
    val mediumNumber: Int?,
    val trackNumber: Int?,
    val position: Int,
    val title: String,
    val durationMs: Long?,
    val artistCredit: String?,
)

internal class MusicBrainzProvider(
    private val http: MetadataHttpClient,
    private val userAgent: String,
) {
    private val limiter = ProviderRateLimiter(Duration.ofSeconds(1))

    suspend fun recordingById(mbid: String): RecordingCandidate? {
        val id = MetadataNormalizer.validMbid(mbid) ?: return null
        val body = get("/recording/$id?inc=artist-credits+artists+releases+isrcs+tags+genres+work-rels+url-rels&fmt=json") ?: return null
        return parseRecording(body, body.obj())
    }

    suspend fun trackById(mbid: String): RecordingCandidate? {
        val id = MetadataNormalizer.validMbid(mbid) ?: return null
        val body = get("/track/$id?inc=artist-credits+artists+recordings+releases&fmt=json") ?: return null
        val value = body.obj()
        val recording = value["recording"].obj()
        val candidate = parseRecording(body, recording) ?: return null
        val releases = value["releases"].array().map { it.obj() }
        return candidate.copy(
            title = MetadataNormalizer.display(value.string("title")) ?: candidate.title,
            durationMs = value.long("length") ?: candidate.durationMs,
            albumTitle = releases.firstOrNull()?.string("title") ?: candidate.albumTitle,
            releaseId = releases.firstOrNull()?.string("id")?.let(MetadataNormalizer::validMbid) ?: candidate.releaseId,
            releaseGroupId = releases.firstOrNull()?.get("release-group").obj().string("id")?.let(MetadataNormalizer::validMbid)
                ?: candidate.releaseGroupId,
            releaseTrackId = id,
            releaseIds = (candidate.releaseIds + releases.mapNotNull { MetadataNormalizer.validMbid(it.string("id")) }).distinct(),
        )
    }

    suspend fun recordingsByIsrc(isrc: String): List<RecordingCandidate> {
        val normalized = MetadataNormalizer.validIsrc(isrc) ?: return emptyList()
        val body = get("/isrc/$normalized?inc=artist-credits+artists+releases+isrcs&fmt=json") ?: return emptyList()
        return body.obj()["recordings"].array().mapNotNull { parseRecording(body, it.obj()) }
    }

    suspend fun searchRecordings(title: String, artist: String?, album: String?, limit: Int = 10): List<RecordingCandidate> {
        val safeTitle = lucene(title)
        val query = buildList {
            add("recording:\"$safeTitle\"")
            artist?.takeIf(String::isNotBlank)?.let { add("artist:\"${lucene(it)}\"") }
            album?.takeIf(String::isNotBlank)?.let { add("release:\"${lucene(it)}\"") }
        }.joinToString(" AND ")
        val body = get("/recording/?query=${encodeQuery(query)}&limit=${limit.coerceIn(1, 20)}&inc=artist-credits+artists+releases+isrcs&fmt=json") ?: return emptyList()
        return body.obj()["recordings"].array().mapNotNull { parseRecording(body, it.obj()) }
    }

    suspend fun searchReleaseGroups(title: String, artist: String?, limit: Int = 10): List<MusicBrainzReleaseGroupCandidate> {
        val query = buildList {
            add("releasegroup:\"${lucene(title)}\"")
            artist?.takeIf(String::isNotBlank)?.let { add("artist:\"${lucene(it)}\"") }
        }.joinToString(" AND ")
        val body = get("/release-group/?query=${encodeQuery(query)}&limit=${limit.coerceIn(1, 20)}&fmt=json") ?: return emptyList()
        return body.obj()["release-groups"].array().mapNotNull { element ->
            val row = element.obj()
            val id = MetadataNormalizer.validMbid(row.string("id")) ?: return@mapNotNull null
            val name = MetadataNormalizer.display(row.string("title")) ?: return@mapNotNull null
            MusicBrainzReleaseGroupCandidate(
                id = id,
                title = name,
                artistCredit = artistCredit(row["artist-credit"]),
                primaryType = MetadataNormalizer.display(row.string("primary-type")),
                searchScore = row.int("score"),
            )
        }
    }

    suspend fun release(id: String): MusicBrainzRelease? {
        val normalized = MetadataNormalizer.validMbid(id) ?: return null
        val body = get("/release/$normalized?inc=artists+artist-credits+labels+recordings+release-groups+tags+genres&fmt=json") ?: return null
        return parseRelease(body.obj())
    }

    suspend fun releaseGroup(id: String): MusicBrainzRelease? {
        val normalized = MetadataNormalizer.validMbid(id) ?: return null
        val body = get("/release-group/$normalized?inc=artists+artist-credits+releases+tags+genres&fmt=json") ?: return null
        val value = body.obj()
        return MusicBrainzRelease(
            id = value.string("id") ?: normalized,
            title = value.string("title").orEmpty(),
            releaseGroupId = value.string("id"),
            releaseType = value.string("primary-type"),
            secondaryTypes = value["secondary-types"].array().mapNotNull { it.primitive() },
            releaseDate = MetadataNormalizer.partialDate(value.string("first-release-date")),
            originalReleaseDate = MetadataNormalizer.partialDate(value.string("first-release-date")),
            country = null,
            labels = emptyList(), barcode = null, catalogNumber = null,
            genres = tags(value), mediumCount = null,
            trackCount = value["releases"].array().sumOf { it.obj().int("track-count") ?: 0 }.takeIf { it > 0 },
            artistCredit = artistCredit(value["artist-credit"]), tracks = emptyList(),
        )
    }

    suspend fun artist(id: String): MusicBrainzArtist? {
        val normalized = MetadataNormalizer.validMbid(id) ?: return null
        val body = get("/artist/$normalized?inc=url-rels+artist-rels+aliases+tags+genres&fmt=json") ?: return null
        return parseArtist(body.obj())
    }

    suspend fun searchArtist(name: String, limit: Int = 5): List<MusicBrainzArtist> {
        val query = "artist:\"${lucene(name)}\""
        val body = get("/artist/?query=${encodeQuery(query)}&limit=${limit.coerceIn(1, 10)}&fmt=json") ?: return emptyList()
        return body.obj()["artists"].array().mapNotNull { parseArtist(it.obj()) }
    }

    private suspend fun get(pathAndQuery: String): JsonElement? = http.getJson(
        "MUSICBRAINZ",
        URI.create("https://musicbrainz.org/ws/2$pathAndQuery"),
        ttlSeconds = 90L * 24 * 3600,
        limiter = limiter,
        userAgent = userAgent,
    )

    private fun parseRecording(root: JsonElement, value: JsonObject): RecordingCandidate? {
        val id = MetadataNormalizer.validMbid(value.string("id")) ?: return null
        val releases = value["releases"].array().map { it.obj() }
        val release = releases.firstOrNull()
        val releaseGroupId = release?.get("release-group").obj().string("id")
        val artistIds = value["artist-credit"].array().mapNotNull { it.obj()["artist"].obj().string("id") }.mapNotNull(MetadataNormalizer::validMbid)
        val isrcs = value["isrcs"].array().mapNotNull { MetadataNormalizer.validIsrc(it.primitive()) }.toSet()
        val duration = value.long("length")
        val title = MetadataNormalizer.display(value.string("title")) ?: return null
        val composers = value["relations"].array().filter { it.obj().string("type").equals("composer", true) }
            .mapNotNull { it.obj()["artist"].obj().string("name") }.distinctBy(MetadataNormalizer::key)
        val works = value["relations"].array().mapNotNull { relation ->
            relation.obj()["work"].obj().string("id")?.let(MetadataNormalizer::validMbid)
        }.distinct()
        return RecordingCandidate(
            id = id,
            title = title,
            artistCredit = artistCredit(value["artist-credit"]),
            albumTitle = release?.string("title"),
            durationMs = duration,
            isrcs = isrcs,
            releaseId = release?.string("id")?.let(MetadataNormalizer::validMbid),
            releaseGroupId = releaseGroupId?.let(MetadataNormalizer::validMbid),
            artistIds = artistIds,
            genres = tags(value), composers = composers,
            releaseDate = release?.string("date")?.let(MetadataNormalizer::partialDate),
            originalReleaseDate = release?.get("release-group")?.obj()?.string("first-release-date")?.let(MetadataNormalizer::partialDate),
            releaseIds = releases.mapNotNull { MetadataNormalizer.validMbid(it.string("id")) },
            workMbids = works,
        )
    }

    private fun parseArtist(value: JsonObject): MusicBrainzArtist? {
        val id = MetadataNormalizer.validMbid(value.string("id")) ?: return null
        val life = value["life-span"].obj()
        val area = value["area"].obj().string("name") ?: value["begin-area"].obj().string("name")
        val relationships = value["relations"].array().map(JsonElement::obj)
        val linkedUrl = relationships.mapNotNull { it["url"].obj().string("resource") }
        val wikidataUrl = linkedUrl.firstOrNull { it.startsWith("https://www.wikidata.org/wiki/Q") || it.startsWith("http://www.wikidata.org/wiki/Q") }
        val qid = wikidataUrl?.substringAfterLast('/')?.let(MetadataNormalizer::validWikidataId)
        val website = linkedUrl.firstOrNull { url ->
            val type = relationships.firstOrNull { it["url"].obj().string("resource") == url }?.string("type")
            type.equals("official homepage", true)
        }?.takeIf { runCatching { URI.create(it).scheme == "https" || URI.create(it).scheme == "http" }.getOrDefault(false) }
        return MusicBrainzArtist(
            id, value.string("name").orEmpty(), value.string("sort-name"), value.string("type"),
            value.string("country"), area, MetadataNormalizer.partialDate(life.string("begin")), MetadataNormalizer.partialDate(life.string("end")),
            value["aliases"].array().mapNotNull { it.obj().string("name") }.distinctBy(MetadataNormalizer::key),
            tags(value), description = null, website = website, wikidataId = qid,
            members = relationships.filter { it.string("type").equals("member of band", true) && it.string("direction").equals("backward", true) }
                .mapNotNull { it["artist"].obj().string("name") }.distinctBy(MetadataNormalizer::key),
        )
    }

    private fun parseRelease(value: JsonObject): MusicBrainzRelease? {
        val id = MetadataNormalizer.validMbid(value.string("id")) ?: return null
        val group = value["release-group"].obj()
        val labels = value["label-info"].array().mapNotNull { it.obj()["label"].obj().string("name") }.distinct()
        val media = value["media"].array().map(JsonElement::obj)
        val releaseTracks = buildList {
            media.forEachIndexed { mediumIndex, medium ->
                medium["tracks"].array().forEachIndexed { trackIndex, track ->
                    val row = track.obj()
                    add(ReleaseTrackMetadata(
                        trackMbid = row.string("id")?.let(MetadataNormalizer::validMbid),
                        recordingMbid = row["recording"].obj().string("id")?.let(MetadataNormalizer::validMbid),
                        mediumNumber = medium.int("position") ?: mediumIndex + 1,
                        trackNumber = row.string("number")?.toIntOrNull() ?: trackIndex + 1,
                        position = row.int("position") ?: (mediumIndex * 100_000 + trackIndex + 1),
                        title = row.string("title") ?: row["recording"].obj().string("title").orEmpty(),
                        durationMs = row.long("length") ?: row["recording"].obj().long("length"),
                        artistCredit = artistCredit(row["artist-credit"] ?: row["recording"].obj()["artist-credit"]),
                    ))
                }
            }
        }
        val date = MetadataNormalizer.partialDate(value.string("date"))
        return MusicBrainzRelease(
            id = id, title = value.string("title").orEmpty(), releaseGroupId = group.string("id")?.let(MetadataNormalizer::validMbid),
            releaseType = group.string("primary-type"), secondaryTypes = group["secondary-types"].array().mapNotNull { it.primitive() },
            releaseDate = date, originalReleaseDate = MetadataNormalizer.partialDate(group.string("first-release-date")),
            country = value.string("country"), labels = labels, barcode = value.string("barcode"),
            catalogNumber = value["label-info"].array().mapNotNull { it.obj().string("catalog-number") }.firstOrNull(),
            genres = tags(value), mediumCount = media.size.takeIf { it > 0 },
            trackCount = media.sumOf { it.int("track-count") ?: it["tracks"].array().size }.takeIf { it > 0 },
            artistCredit = artistCredit(value["artist-credit"]), tracks = releaseTracks,
        )
    }

    private fun tags(value: JsonObject): List<String> = (value["genres"].array() + value["tags"].array())
        .mapNotNull { it.obj().string("name") ?: it.primitive() }.distinctBy(MetadataNormalizer::key)

    private fun artistCredit(value: JsonElement?): String? {
        val items = value.array()
        val result = items.joinToString("") { item ->
            val credit = item.obj()
            (credit.string("name") ?: credit["artist"].obj().string("name").orEmpty()) + credit.string("joinphrase").orEmpty()
        }
        return MetadataNormalizer.display(result)
    }

    private fun lucene(value: String): String = MetadataNormalizer.display(value).orEmpty()
        .replace("\\", "\\\\").replace("\"", "\\\"").take(180)
}

internal fun JsonElement?.obj(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
internal fun JsonElement?.array(): List<JsonElement> = (this as? JsonArray)?.toList().orEmpty()
internal fun JsonElement?.primitive(): String? = (this as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.string(key: String): String? = this[key].primitive()
internal fun JsonObject.int(key: String): Int? = string(key)?.toIntOrNull()
internal fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()
