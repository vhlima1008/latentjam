/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WikimediaMetadataTest {
    @Test
    fun `parses a Wikipedia article summary image categories and identity`() {
        val page = Json.parseToJsonElement(
            """{"pageid":42,"title":"Air Supply","fullurl":"https://en.wikipedia.org/wiki/Air_Supply","extract":"<p>Australian soft rock duo.</p>","pageimage":"Air Supply live.jpg","categories":[{"title":"Category:Australian musical groups"}],"pageprops":{"wikibase_item":"Q233992"}}""",
        ).jsonObject

        val article = WikipediaProvider.parsePageFixture("en", page)

        assertNotNull(article)
        assertEquals(42L, article.pageId)
        assertEquals("Air Supply", article.title)
        assertEquals("Australian soft rock duo.", article.extract)
        assertEquals("Air Supply live.jpg", article.pageImage)
        assertEquals("Q233992", article.wikidataId)
        assertEquals(listOf("Category:Australian musical groups"), article.categories)
    }

    @Test
    fun `does not return missing Wikipedia pages or unsafe article URLs`() {
        val missing = Json.parseToJsonElement("""{"missing":"","title":"Missing"}""").jsonObject
        assertNull(WikipediaProvider.parsePageFixture("pt-BR", missing))

        val unsafe = Json.parseToJsonElement(
            """{"pageid":7,"title":"Artist","fullurl":"https://evil.example/artist","extract":"Summary"}""",
        ).jsonObject
        assertEquals("https://pt.wikipedia.org/wiki/Artist", WikipediaProvider.parsePageFixture("pt-BR", unsafe)?.url)
    }

    @Test
    fun `Wikipedia search prefers the candidate with the exact linked Wikidata identity`() {
        val unrelated = article(11, "Air Supply", "Q999999", listOf("Category:Australian musical groups"))
        val linked = article(12, "Air Supply", "Q233992", listOf("Category:Australian musical groups"))

        assertEquals(linked, WikipediaArticleMatcher.selectSearch(listOf(unrelated, linked), listOf("Air Supply"), "Q233992"))
    }

    @Test
    fun `Wikipedia search without an ID requires an unambiguous musical article`() {
        val band = article(21, "Echo", "Q100", listOf("Category:Australian musical groups"))
        val person = article(22, "Echo", "Q200", listOf("Category:Australian artists"))
        val disambiguation = article(23, "Echo", null, listOf("Category:Disambiguation pages"))

        assertEquals(band, WikipediaArticleMatcher.selectSearch(listOf(person, band), listOf("Echo"), null))
        assertNull(WikipediaArticleMatcher.selectSearch(listOf(band, article(24, "Echo", "Q101", band.categories)), listOf("Echo"), null))
        assertNull(WikipediaArticleMatcher.selectSearch(listOf(person, disambiguation), listOf("Echo"), null))
    }

    @Test
    fun `extracts Commons attribution license source and image metadata`() {
        val image = CommonsImageMetadataParser.parse(commonsPage())

        assertNotNull(image)
        assertEquals("Air Supply - The Vanishing Race cover.jpg", image.filename)
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/a/ab/cover.jpg", image.imageUrl.toString())
        assertEquals("https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/cover.jpg/800px-cover.jpg", image.thumbnailUrl)
        assertEquals(1400, image.width)
        assertEquals(1400, image.height)
        assertEquals("Example photographer", image.creator)
        assertEquals("CC BY-SA 4.0", image.license)
        assertEquals("https://creativecommons.org/licenses/by-sa/4.0/", image.licenseUrl)
        assertEquals("Category:Air Supply album covers", image.categories.single())
        assertTrue(image.reusable)
    }

    @Test
    fun `rejects Commons file URLs outside Wikimedia and unsupported file formats`() {
        val unsafe = Json.parseToJsonElement(
            """{"title":"File:bad.jpg","imageinfo":[{"url":"http://127.0.0.1/private.jpg","mime":"image/jpeg"}]}""",
        ).jsonObject
        assertNull(CommonsImageMetadataParser.parse(unsafe))

        val svg = Json.parseToJsonElement(
            """{"title":"File:logo.svg","imageinfo":[{"url":"https://upload.wikimedia.org/logo.svg","mime":"image/svg+xml","thumburl":"https://upload.wikimedia.org/logo.png","thumbmime":"image/png"}]}""",
        ).jsonObject
        assertNull(CommonsImageMetadataParser.parse(svg))
    }

    @Test
    fun `accepts only explicitly reusable Commons licenses with attribution`() {
        assertTrue(CommonsArtworkLicense.isStorable("CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/", null, "A. Photographer"))
        assertTrue(CommonsArtworkLicense.isStorable("CC BY-SA 4.0", "https://creativecommons.org/licenses/by-sa/4.0/", null, "A. Photographer"))
        assertTrue(CommonsArtworkLicense.isStorable("CC0 1.0", "https://creativecommons.org/publicdomain/zero/1.0/", null, null))
        assertFalse(CommonsArtworkLicense.isStorable("CC BY-NC 4.0", "https://creativecommons.org/licenses/by-nc/4.0/", null, "A. Photographer"))
        assertFalse(CommonsArtworkLicense.isStorable("CC BY-ND 4.0", "https://creativecommons.org/licenses/by-nd/4.0/", null, "A. Photographer"))
        assertFalse(CommonsArtworkLicense.isStorable("CC BY 4.0", null, "NonCommercial restrictions apply", "A. Photographer"))
        assertFalse(CommonsArtworkLicense.isStorable("CC BY 4.0", null, null, null))
        assertFalse(CommonsArtworkLicense.isStorable("CC BY 4.0", "http://localhost/admin", null, "A. Photographer"))
    }

    @Test
    fun `selects album covers only with artist and release title evidence`() {
        val image = candidateImage("Air Supply - The Vanishing Race album cover.jpg", "Air Supply The Vanishing Race front cover", listOf("Category:Air Supply albums"))
        val context = CommonsArtworkContext(CommonsArtworkKind.ALBUM, "Air Supply", "The Vanishing Race")

        val selected = CommonsArtworkScorer.select(context, listOf(image), 500)

        assertNotNull(selected)
        assertTrue(selected.score >= 0.74)
        assertTrue("square_cover" in selected.evidence)
        assertNull(CommonsArtworkScorer.select(context, listOf(candidateImage("Air Supply greatest hits album cover.jpg", "", emptyList())), 500))
    }

    @Test
    fun `selects a single cover for a track only when artist and track title match`() {
        val context = CommonsArtworkContext(CommonsArtworkKind.TRACK, "Air Supply", "All Out of Love")
        val cover = candidateImage("Air Supply - All Out of Love single cover.jpg", "Single cover for All Out of Love by Air Supply", emptyList())

        assertNotNull(CommonsArtworkScorer.select(context, listOf(cover), 500))
        assertNull(CommonsArtworkScorer.select(context, listOf(candidateImage("Air Supply greatest hits cover.jpg", "Air Supply album cover", emptyList())), 500))
    }

    @Test
    fun `ranks artist photos and rejects album artwork as an artist portrait`() {
        val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, "Air Supply")
        val portrait = candidateImage("Air Supply - press photo.jpg", "Promotional photo of Air Supply", listOf("Category:Air Supply"), width = 900, height = 1000)
        val cover = candidateImage("Air Supply album cover.jpg", "Air Supply album cover", listOf("Category:Air Supply"))

        val selected = CommonsArtworkScorer.select(context, listOf(cover, portrait), 500)

        assertNotNull(selected)
        assertEquals(portrait.filename, selected.image.filename)
        assertNull(CommonsArtworkScorer.select(context, listOf(cover), 500))
    }

    @Test
    fun `accepts a verified live performance as an artist image alternative`() {
        val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, "Air Supply")
        val live = candidateImage(
            "Air Supply - Napa - 2015 - Sarah Stierch 02.jpg",
            "Air Supply live at the Napa County Fairgrounds, Napa, California, 2015",
            listOf("Category:Air Supply live in Napa, California (2015)"),
            width = 3707,
            height = 2507,
        )

        val selected = CommonsArtworkScorer.select(context, listOf(live), 500)

        assertNotNull(selected)
        assertTrue("artist_in_filename" in selected.evidence)
    }

    @Test
    fun `rejects ambiguous Commons image candidates and low resolution`() {
        val context = CommonsArtworkContext(CommonsArtworkKind.ARTIST, "Air Supply")
        val first = candidateImage("Air Supply portrait one.jpg", "Air Supply promotional photo", listOf("Category:Air Supply"))
        val second = candidateImage("Air Supply portrait two.jpg", "Air Supply promotional photo", listOf("Category:Air Supply"))

        assertNull(CommonsArtworkScorer.select(context, listOf(first, second), 500))
        assertNull(CommonsArtworkScorer.select(context, listOf(candidateImage("Air Supply portrait.jpg", "Air Supply photo", emptyList(), width = 240, height = 300)), 500))
    }

    private fun commonsPage() = Json.parseToJsonElement(
        """{
          "title":"File:Air Supply - The Vanishing Race cover.jpg",
          "fullurl":"https://commons.wikimedia.org/wiki/File:Air_Supply_-_The_Vanishing_Race_cover.jpg",
          "categories":[{"title":"Category:Air Supply album covers"}],
          "imageinfo":[{
            "url":"https://upload.wikimedia.org/wikipedia/commons/a/ab/cover.jpg",
            "thumburl":"https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/cover.jpg/800px-cover.jpg",
            "mime":"image/jpeg","thumbmime":"image/jpeg","width":1400,"height":1400,
            "extmetadata":{
              "LicenseShortName":{"value":"CC BY-SA 4.0"},
              "LicenseUrl":{"value":"https://creativecommons.org/licenses/by-sa/4.0/"},
              "Artist":{"value":"Example photographer"},
              "Credit":{"value":"LatentJam test fixture"},
              "ImageDescription":{"value":"Front cover artwork for Air Supply's The Vanishing Race."}
            }
          }]
        }""",
    ).jsonObject

    private fun candidateImage(
        filename: String,
        description: String,
        categories: List<String>,
        width: Int = 1400,
        height: Int = 1400,
        reusable: Boolean = true,
    ) = CommonsImage(
        filename = filename,
        imageUrl = URI.create("https://upload.wikimedia.org/wikipedia/commons/test.jpg"),
        pageUrl = "https://commons.wikimedia.org/wiki/File:${encodeQuery(filename)}",
        thumbnailUrl = "https://upload.wikimedia.org/wikipedia/commons/thumb/test.jpg/800px-test.jpg",
        mimeType = "image/jpeg", width = width, height = height, creator = "A. Photographer", credit = null,
        license = "CC BY 4.0", licenseUrl = "https://creativecommons.org/licenses/by/4.0/", attribution = "A. Photographer",
        reusable = reusable, description = description, categories = categories,
    )

    private fun article(pageId: Long, title: String, wikidataId: String?, categories: List<String>) = WikipediaArticle(
        pageId = pageId,
        title = title,
        url = "https://en.wikipedia.org/wiki/${encodeQuery(title)}",
        extract = null,
        pageImage = null,
        categories = categories,
        wikidataId = wikidataId,
        language = "en",
    )
}
