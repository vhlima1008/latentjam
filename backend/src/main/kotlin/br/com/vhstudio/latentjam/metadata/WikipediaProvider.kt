/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import java.net.URI
import java.time.Duration

internal data class WikipediaArticle(
    val pageId: Long,
    val title: String,
    val url: String,
    val extract: String?,
    val pageImage: String?,
    val categories: List<String>,
    val wikidataId: String?,
    val language: String,
)

internal data class WikipediaSearchHit(val pageId: Long, val title: String)

internal class WikipediaProvider(
    private val http: MetadataHttpClient,
    language: String,
) {
    private val limiter = ProviderRateLimiter(Duration.ofSeconds(1))
    private val languages = buildList {
        add(normalizeLanguage(language))
        if ("en" !in this) add("en")
        if ("pt" !in this) add("pt")
    }.distinct()

    suspend fun artist(
        names: List<String>,
        expectedWikidataId: String?,
        sitelinks: List<ExternalLinkDto>,
    ): WikipediaArticle? {
        val normalizedNames = names.mapNotNull(MetadataNormalizer::display).distinctBy(MetadataNormalizer::key).take(12)
        if (normalizedNames.isEmpty()) return null
        val qid = MetadataNormalizer.validWikidataId(expectedWikidataId)

        val linkedPages = sitelinks.mapNotNull { link ->
            if (link.provider != "WIKIPEDIA") return@mapNotNull null
            val language = languageFromUrl(link.url) ?: return@mapNotNull null
            if (language !in languages) return@mapNotNull null
            val title = link.label?.takeIf(String::isNotBlank) ?: titleFromUrl(link.url) ?: return@mapNotNull null
            language to title
        }.distinct()
        for ((language, title) in linkedPages.sortedBy { languages.indexOf(it.first) }) {
            val pages = pagesByTitles(language, listOf(title), cacheSeconds = MONTH_SECONDS)
            WikipediaArticleMatcher.selectLinked(pages, qid)?.let { return it }
        }

        for (language in languages) {
            for (name in normalizedNames.take(4)) {
                val hits = search(language, name)
                val relevant = hits.filter { WikipediaArticleMatcher.titleMatchScore(it.title, normalizedNames) > 0.0 }.take(10)
                if (relevant.isEmpty()) continue
                val pages = pagesByIds(language, relevant.map { it.pageId }, cacheSeconds = WEEK_SECONDS)
                WikipediaArticleMatcher.selectSearch(pages, normalizedNames, qid)?.let { return it }
            }
        }
        return null
    }

    private suspend fun search(language: String, name: String): List<WikipediaSearchHit> {
        val query = "action=query&list=search&srnamespace=0&srlimit=10&srsearch=${encodeQuery(name)}&format=json&formatversion=2"
        val body = request(language, query, WEEK_SECONDS) ?: return emptyList()
        if (body.obj().containsKey("error")) return emptyList()
        return body.obj()["query"].obj()["search"].array().mapNotNull { item ->
            val hit = item.obj()
            val pageId = hit.long("pageid") ?: return@mapNotNull null
            val title = MetadataNormalizer.display(hit.string("title")) ?: return@mapNotNull null
            WikipediaSearchHit(pageId, title)
        }
    }

    private suspend fun pagesByTitles(language: String, titles: List<String>, cacheSeconds: Long): List<WikipediaArticle> {
        if (titles.isEmpty()) return emptyList()
        val query = "action=query&prop=$PAGE_PROPERTIES&titles=${encodeQuery(titles.joinToString("|"))}&redirects=1&inprop=url&exintro=1&explaintext=1&exchars=1100&piprop=name%7Cthumbnail%7Coriginal&pithumbsize=640&cllimit=30&clshow=%21hidden&format=json&formatversion=2"
        return parsePages(language, request(language, query, cacheSeconds))
    }

    private suspend fun pagesByIds(language: String, pageIds: List<Long>, cacheSeconds: Long): List<WikipediaArticle> {
        val validIds = pageIds.filter { it > 0 }.distinct().take(10)
        if (validIds.isEmpty()) return emptyList()
        val query = "action=query&prop=$PAGE_PROPERTIES&pageids=${validIds.joinToString("%7C")}&redirects=1&inprop=url&exintro=1&explaintext=1&exchars=1100&piprop=name%7Cthumbnail%7Coriginal&pithumbsize=640&cllimit=30&clshow=%21hidden&format=json&formatversion=2"
        return parsePages(language, request(language, query, cacheSeconds))
    }

    private suspend fun request(language: String, query: String, cacheSeconds: Long) =
        http.getJson("WIKIPEDIA", URI.create("https://$language.wikipedia.org/w/api.php?$query&maxlag=5"), cacheSeconds, limiter)

    private fun parsePages(language: String, response: JsonElement?): List<WikipediaArticle> {
        val body = response?.obj() ?: return emptyList()
        if (body.containsKey("error")) return emptyList()
        return body["query"].obj()["pages"].array().mapNotNull { element ->
            val page = element.obj()
            if (page.containsKey("missing") || page.containsKey("invalid")) return@mapNotNull null
            val pageId = page.long("pageid")?.takeIf { it > 0 } ?: return@mapNotNull null
            val title = MetadataNormalizer.display(page.string("title")) ?: return@mapNotNull null
            val url = page.string("fullurl")?.takeIf(::isWikipediaUrl)
                ?: "https://$language.wikipedia.org/wiki/${encodeQuery(title).replace("+", "_")}"
            val extract = page.string("extract")?.let(MetadataNormalizer::plainText)?.take(5000)?.takeIf(String::isNotBlank)
            val pageImage = page.string("pageimage")?.let(MetadataNormalizer::display)?.take(512)
            val categories = page["categories"].array().mapNotNull { it.obj().string("title") }
                .mapNotNull(MetadataNormalizer::display).distinctBy(MetadataNormalizer::key).take(30)
            val wikidataId = MetadataNormalizer.validWikidataId(page["pageprops"].obj().string("wikibase_item"))
            WikipediaArticle(pageId, title, url, extract, pageImage, categories, wikidataId, language)
        }
    }

    private fun titleFromUrl(value: String): String? = runCatching {
        URI.create(value).rawPath?.substringAfter("/wiki/")?.takeIf(String::isNotBlank)
            ?.replace('_', ' ')?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }
    }.getOrNull()?.let(MetadataNormalizer::display)

    private fun languageFromUrl(value: String): String? = runCatching { URI.create(value).host?.lowercase() }
        .getOrNull()?.takeIf { it.endsWith(".wikipedia.org") }
        ?.removeSuffix(".wikipedia.org")?.takeIf(languages::contains)

    private fun isWikipediaUrl(value: String): Boolean = runCatching {
        URI.create(value).let { uri -> uri.scheme == "https" && uri.host?.lowercase()?.endsWith(".wikipedia.org") == true && uri.userInfo == null }
    }.getOrDefault(false)

    companion object {
        private const val MONTH_SECONDS = 30L * 24 * 3600
        private const val WEEK_SECONDS = 7L * 24 * 3600
        private const val PAGE_PROPERTIES = "extracts%7Cpageimages%7Cinfo%7Ccategories%7Cpageprops"

        internal fun normalizeLanguage(value: String): String {
            val language = value.trim().lowercase().substringBefore('-')
            require(language.matches(Regex("[a-z][a-z0-9]{1,11}"))) { "Invalid Wikipedia language code" }
            return language
        }

        internal fun parsePageFixture(language: String, value: kotlinx.serialization.json.JsonObject): WikipediaArticle? =
            parsePagesFixture(language, value)

        private fun parsePagesFixture(language: String, page: JsonObject): WikipediaArticle? {
            if (page.containsKey("missing") || page.containsKey("invalid")) return null
            val pageId = page.long("pageid")?.takeIf { it > 0 } ?: return null
            val title = MetadataNormalizer.display(page.string("title")) ?: return null
            val safeLanguage = normalizeLanguage(language)
            val url = page.string("fullurl")?.takeIf { value -> runCatching { URI.create(value).host?.endsWith(".wikipedia.org") == true }.getOrDefault(false) }
                ?: "https://$safeLanguage.wikipedia.org/wiki/${encodeQuery(title).replace("+", "_")}"
            val extract = page.string("extract")?.let(MetadataNormalizer::plainText)?.take(5000)?.takeIf(String::isNotBlank)
            val image = page.string("pageimage")?.let(MetadataNormalizer::display)?.take(512)
            val categories = page["categories"].array().mapNotNull { it.obj().string("title") }.take(30)
            val qid = MetadataNormalizer.validWikidataId(page["pageprops"].obj().string("wikibase_item"))
            return WikipediaArticle(pageId, title, url, extract, image, categories, qid, safeLanguage)
        }
    }
}

/** Conservative identity selection shared by linked-page and textual-search flows. */
internal object WikipediaArticleMatcher {
    private val qualifiedArticleTypes = setOf("band", "musician", "singer", "musical group", "rapper", "dj", "music group", "songwriter")
    private val musicCategoryTerms = setOf("musicians", "singers", "bands", "music groups", "songwriters", "rappers", "rock bands", "musical groups")

    fun selectLinked(pages: List<WikipediaArticle>, expectedWikidataId: String?): WikipediaArticle? =
        pages.firstOrNull { page -> expectedWikidataId == null || page.wikidataId == null || page.wikidataId == expectedWikidataId }

    fun selectSearch(pages: List<WikipediaArticle>, names: List<String>, expectedWikidataId: String?): WikipediaArticle? {
        val identified = pages.filter { page ->
            if (expectedWikidataId != null) page.wikidataId == expectedWikidataId
            else isMusicalArticle(page) && titleMatchScore(page.title, names) >= 0.90
        }
        val ranked = identified.sortedByDescending { titleMatchScore(it.title, names) }
        val best = ranked.firstOrNull() ?: return null
        val bestScore = titleMatchScore(best.title, names)
        val tied = ranked.takeWhile { bestScore - titleMatchScore(it.title, names) < 0.02 }
        return tied.singleOrNull()
    }

    fun titleMatchScore(title: String, names: List<String>): Double {
        val candidate = MetadataNormalizer.key(title)
        return names.map { name ->
            val key = MetadataNormalizer.key(name)
            when {
                candidate == key -> 1.0
                candidate.startsWith("$key ") && candidate.removePrefix("$key ") in qualifiedArticleTypes -> 0.92
                else -> 0.0
            }
        }.maxOrNull() ?: 0.0
    }

    private fun isMusicalArticle(article: WikipediaArticle): Boolean {
        if (article.categories.any { "disambiguation" in MetadataNormalizer.key(it) }) return false
        val categories = MetadataNormalizer.key(article.categories.joinToString(" "))
        return musicCategoryTerms.any { term -> " $categories ".contains(" ${MetadataNormalizer.key(term)} ") }
    }
}
