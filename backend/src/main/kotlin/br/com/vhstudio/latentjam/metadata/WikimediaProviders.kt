/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.time.Duration

internal data class WikidataArtist(
    val id: String,
    val isHuman: Boolean,
    val description: String?,
    val country: String?,
    val area: String?,
    val beginDate: String?,
    val endDate: String?,
    val genres: List<String>,
    val website: String?,
    val imageFilename: String?,
    val wikipediaLinks: List<ExternalLinkDto>,
)

internal class WikidataProvider(private val http: MetadataHttpClient, language: String) {
    private val limiter = ProviderRateLimiter(Duration.ofMillis(300))
    private val qidPropertyPattern = Regex("/wiki/(Q[1-9][0-9]*)$")
    private val languages = buildList {
        val preferred = language.lowercase().replace('_', '-')
        add(preferred)
        if (preferred == "pt-br") add("pt")
        if ("en" !in this) add("en")
    }

    suspend fun findArtistByMusicBrainzId(mbid: String): String? {
        val valid = MetadataNormalizer.validMbid(mbid) ?: return null
        val query = "SELECT ?item WHERE { ?item wdt:P434 \"$valid\" . } LIMIT 2"
        val uri = URI.create("https://query-next.wikidata.org/sparql?query=${encodeQuery(query)}&format=json")
        val body = http.getJson("WIKIDATA", uri, 30L * 24 * 3600, limiter, headers = mapOf("Accept" to "application/sparql-results+json")) ?: return null
        val bindings = body.obj()["results"].obj()["bindings"].array()
        if (bindings.size != 1) return null
        return bindings.single().obj()["item"].obj().string("value")?.let { qidPropertyPattern.find(it)?.groupValues?.get(1) }
            ?.let(MetadataNormalizer::validWikidataId)
    }

    suspend fun artist(qid: String): WikidataArtist? {
        val id = MetadataNormalizer.validWikidataId(qid) ?: return null
        val body = http.getJson("WIKIDATA", URI.create("https://www.wikidata.org/wiki/Special:EntityData/$id.json"), 30L * 24 * 3600, limiter) ?: return null
        val entity = body.obj()["entities"].obj()[id].obj()
        if (entity.isEmpty()) return null
        val claims = entity["claims"].obj()
        val instanceIds = claims.ids("P31")
        val isHuman = "Q5" in instanceIds
        val description = localizedValue(entity["descriptions"].obj())
        val countryIds = if (isHuman) claims.ids("P27") else claims.ids("P495")
        val areaIds = claims.ids("P131") + claims.ids("P276")
        val genreIds = claims.ids("P136").distinct().take(10)
        val labels = labelsFor(countryIds + areaIds + genreIds)
        val lifeStartProperty = if (isHuman) "P569" else "P571"
        val lifeEndProperty = if (isHuman) "P570" else "P576"
        val start = claims.firstTime(lifeStartProperty)
        val end = claims.firstTime(lifeEndProperty)
        val website = claims.firstString("P856")?.takeIf { value ->
            runCatching { URI.create(value).let { it.scheme in setOf("http", "https") && it.host != null && it.userInfo == null } }.getOrDefault(false)
        }
        val image = claims.firstString("P18")?.takeIf(String::isNotBlank)
        val sitelinks = entity["sitelinks"].obj()
        val wikipedia = listOf("ptwiki", "enwiki").mapNotNull { key ->
            val title = sitelinks[key].obj().string("title") ?: return@mapNotNull null
            val lang = key.removeSuffix("wiki")
            ExternalLinkDto("WIKIPEDIA", "https://$lang.wikipedia.org/wiki/${encodeQuery(title).replace("+", "_")}", title)
        }
        return WikidataArtist(
            id = id,
            isHuman = isHuman,
            description = description,
            country = countryIds.firstNotNullOfOrNull { labels[it] },
            area = areaIds.firstNotNullOfOrNull { labels[it] },
            beginDate = start,
            endDate = end,
            genres = genreIds.mapNotNull(labels::get),
            website = website,
            imageFilename = image,
            wikipediaLinks = wikipedia,
        )
    }

    private suspend fun labelsFor(ids: List<String>): Map<String, String> {
        val valid = ids.mapNotNull(MetadataNormalizer::validWikidataId).distinct().take(30)
        if (valid.isEmpty()) return emptyMap()
        val uri = URI.create("https://www.wikidata.org/w/api.php?action=wbgetentities&ids=${valid.joinToString("%7C")}&props=labels&languages=${languages.joinToString("%7C") { encodeQuery(it) }}&format=json")
        val body = http.getJson("WIKIDATA", uri, 30L * 24 * 3600, limiter) ?: return emptyMap()
        return body.obj()["entities"].obj().mapValues { (_, entity) -> localizedValue(entity.obj()["labels"].obj()).orEmpty() }
    }

    private fun localizedValue(values: JsonObject): String? = languages.firstNotNullOfOrNull { values[it].obj().string("value") }
        ?: values.values.firstNotNullOfOrNull { it.obj().string("value") }

    private fun JsonObject.ids(property: String): List<String> = this[property].array().mapNotNull { claim ->
        claim.obj()["mainsnak"].obj()["datavalue"].obj()["value"].obj().string("id")
    }.mapNotNull(MetadataNormalizer::validWikidataId)

    private fun JsonObject.firstString(property: String): String? = this[property].array().firstNotNullOfOrNull { claim ->
        claim.obj()["mainsnak"].obj()["datavalue"].obj().string("value")
            ?: claim.obj()["mainsnak"].obj()["datavalue"].primitive()
    }

    private fun JsonObject.firstTime(property: String): String? {
        val claim = this[property].array().firstOrNull()?.obj() ?: return null
        val value = claim["mainsnak"].obj()["datavalue"].obj()["value"].obj()
        val raw = value.string("time")?.removePrefix("+") ?: return null
        val date = raw.substringBefore('T')
        val precision = value.int("precision") ?: 11
        val result = when {
            precision <= 9 -> date.take(4)
            precision == 10 -> date.take(7)
            else -> date.take(10)
        }
        return MetadataNormalizer.partialDate(result)
    }
}

internal data class CommonsImage(
    val filename: String,
    val imageUrl: URI,
    val pageUrl: String,
    val thumbnailUrl: String?,
    val mimeType: String,
    val width: Int?,
    val height: Int?,
    val creator: String?,
    val credit: String?,
    val license: String?,
    val licenseUrl: String?,
    val attribution: String?,
    val reusable: Boolean,
)

internal class WikimediaCommonsProvider(private val http: MetadataHttpClient) {
    private val limiter = ProviderRateLimiter(Duration.ofMillis(500))

    suspend fun image(filename: String): CommonsImage? {
        val cleanName = MetadataNormalizer.display(filename)?.take(512)?.takeIf { !it.contains('\u0000') } ?: return null
        val title = "File:$cleanName"
        val query = "action=query&prop=imageinfo&iiprop=url%7Csize%7Cmime%7Cextmetadata&iiurlwidth=640&titles=${encodeQuery(title)}&format=json&formatversion=2"
        val body = http.getJson("WIKIMEDIA_COMMONS", URI.create("https://commons.wikimedia.org/w/api.php?$query"), 30L * 24 * 3600, limiter) ?: return null
        val page = body.obj()["query"].obj()["pages"].array().firstOrNull()?.obj() ?: return null
        val info = page["imageinfo"].array().firstOrNull()?.obj() ?: return null
        val imageUrl = info.string("thumburl") ?: info.string("url") ?: return null
        val uri = runCatching { URI.create(imageUrl) }.getOrNull() ?: return null
        val mime = (info.string("thumbmime") ?: info.string("mime") ?: "").lowercase()
        if (mime !in setOf("image/jpeg", "image/png", "image/gif")) return null
        val metadata = info["extmetadata"].obj()
        val license = metadata.metaValue("LicenseShortName")
        val restrictions = metadata.metaValue("Restrictions")
        val creator = metadata.metaValue("Artist")?.let(MetadataNormalizer::plainText)
        val credit = metadata.metaValue("Credit")?.let(MetadataNormalizer::plainText)
        val customAttribution = metadata.metaValue("Attribution")?.let(MetadataNormalizer::plainText)
        val attribution = customAttribution ?: listOfNotNull(creator, credit).distinct().joinToString("; ").ifBlank { null }
        val reusable = isReusableLicense(license) && restrictions.isNullOrBlank() &&
            (!requiresAttribution(license) || !attribution.isNullOrBlank())
        val ext = URI.create("https://commons.wikimedia.org/wiki/${encodeQuery(title).replace("+", "_")}").toString()
        return CommonsImage(cleanName, uri, ext, info.string("thumburl"), mime,
            info.int("thumbwidth") ?: info.int("width"), info.int("thumbheight") ?: info.int("height"), creator, credit, license,
            metadata.metaValue("LicenseUrl"), attribution, reusable)
    }

    private fun JsonObject.metaValue(key: String): String? = this[key].obj().string("value")

    private fun isReusableLicense(value: String?): Boolean {
        val normalized = value?.lowercase()?.replace("-", " ")?.replace("_", " ")?.trim().orEmpty()
        return normalized.contains("cc0") || normalized.contains("public domain") ||
            (normalized.contains("cc by") && normalized.contains("sa").not() && normalized.contains("nc").not() && normalized.contains("nd").not()) ||
            (normalized.contains("cc by sa") && !normalized.contains("nc") && !normalized.contains("nd"))
    }

    private fun requiresAttribution(value: String?): Boolean = value?.lowercase()?.let { "cc by" in it && "cc0" !in it && "public domain" !in it } == true
}
