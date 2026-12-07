/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import java.net.URI

internal enum class CommonsArtworkKind { ARTIST, ALBUM, TRACK }

internal data class CommonsArtworkContext(
    val kind: CommonsArtworkKind,
    val artistName: String,
    val itemName: String? = null,
    val identifiers: Set<String> = emptySet(),
    val artistAliases: Set<String> = emptySet(),
    val trustedAssociation: Boolean = false,
)

internal data class CommonsImageCandidate(
    val image: CommonsImage,
    val score: Double,
    val evidence: Set<String>,
    val exactIdentifier: Boolean,
)

/** Deterministic, conservative ranking for Commons files. Missing identity evidence is a rejection. */
internal object CommonsArtworkScorer {
    fun select(context: CommonsArtworkContext, images: List<CommonsImage>, minimumWidth: Int): CommonsImageCandidate? {
        val ranked = images.mapNotNull { evaluate(context, it, minimumWidth) }
            .sortedWith(compareByDescending<CommonsImageCandidate> { it.score }
                .thenByDescending { it.image.width ?: 0 }
                .thenBy { MetadataNormalizer.key(it.image.filename) })
        val top = ranked.firstOrNull() ?: return null
        val runnerUp = ranked.getOrNull(1)
        if (runnerUp != null && top.score - runnerUp.score < AMBIGUITY_MARGIN && !top.exactIdentifier) return null
        return top.takeIf { it.score >= threshold(context.kind) }
    }

    fun evaluate(context: CommonsArtworkContext, image: CommonsImage, minimumWidth: Int): CommonsImageCandidate? {
        if (!image.reusable || image.width == null || image.width < minimumWidth) return null
        val text = MetadataNormalizer.key(listOf(image.filename, image.description.orEmpty(), image.categories.joinToString(" ")).joinToString(" "))
        val filename = MetadataNormalizer.key(image.filename)
        val description = MetadataNormalizer.key(image.description)
        val categories = MetadataNormalizer.key(image.categories.joinToString(" "))
        val exactId = context.trustedAssociation || context.identifiers.mapNotNull { MetadataNormalizer.validMbid(it) ?: MetadataNormalizer.validWikidataId(it) }
            .any { Regex("(?<![a-f0-9])${Regex.escape(it)}(?![a-f0-9])", RegexOption.IGNORE_CASE).containsMatchIn(text) }
        val evidence = linkedSetOf<String>()
        if (exactId) evidence += if (context.trustedAssociation) "linked_article_image" else "external_id"
        val score = when (context.kind) {
            CommonsArtworkKind.ARTIST -> scoreArtist(context, image, filename, description, categories, exactId, evidence)
            CommonsArtworkKind.ALBUM, CommonsArtworkKind.TRACK -> scoreRelease(context, image, filename, description, categories, exactId, evidence)
        } ?: return null
        val actualMime = runCatching { image.imageUrl.scheme == "https" && image.imageUrl.userInfo == null && image.imageUrl.host?.let { it == "wikimedia.org" || it.endsWith(".wikimedia.org") } == true }
            .getOrDefault(false)
        if (!actualMime) return null
        return CommonsImageCandidate(image, score.coerceIn(0.0, 1.0), evidence, exactId)
    }

    private fun scoreArtist(
        context: CommonsArtworkContext,
        image: CommonsImage,
        filename: String,
        description: String,
        categories: String,
        exactId: Boolean,
        evidence: MutableSet<String>,
    ): Double? {
        val phrases = (listOf(context.artistName) + context.artistAliases).map(MetadataNormalizer::key).filter(String::isNotBlank).distinct()
        val fileHit = phrases.any { containsPhrase(filename, it) }
        val descriptionHit = phrases.any { containsPhrase(description, it) }
        val categoryHit = phrases.any { containsPhrase(categories, it) }
        if (!exactId && !fileHit && !descriptionHit && !categoryHit) return null
        val all = "$filename $description $categories"
        if (ARTWORK_TERMS.any { containsPhrase(all, it) }) return null
        if (fileHit) evidence += "artist_in_filename"
        if (descriptionHit) evidence += "artist_in_description"
        if (categoryHit) evidence += "artist_in_category"
        val identity = if (exactId) 0.80 else maxOf(if (fileHit) 0.58 else 0.0, if (descriptionHit) 0.48 else 0.0, if (categoryHit) 0.57 else 0.0)
        val imageCue = when {
            PHOTO_TERMS.any { containsPhrase(all, it) } -> 0.12
            LIVE_TERMS.any { containsPhrase(all, it) } -> 0.14
            else -> 0.0
        }.also { if (it > 0) evidence += "artist_photo_type" }
        val dimensions = dimensionsBonus(context.kind, image, evidence)
        return identity + imageCue + dimensions
    }

    private fun scoreRelease(
        context: CommonsArtworkContext,
        image: CommonsImage,
        filename: String,
        description: String,
        categories: String,
        exactId: Boolean,
        evidence: MutableSet<String>,
    ): Double? {
        val artists = (listOf(context.artistName) + context.artistAliases).map(MetadataNormalizer::key).filter(String::isNotBlank).distinct()
        val item = MetadataNormalizer.key(context.itemName)
        if (artists.isEmpty() || item.isBlank()) return null
        val text = "$filename $description $categories"
        val artistFile = artists.any { containsPhrase(filename, it) }
        val artistDescription = artists.any { containsPhrase(description, it) }
        val artistCategory = artists.any { containsPhrase(categories, it) }
        val itemFile = containsPhrase(filename, item)
        val itemDescription = containsPhrase(description, item)
        val itemCategory = containsPhrase(categories, item)
        val identityEvidence = exactId || (artistFile || artistDescription || artistCategory) && (itemFile || itemDescription || itemCategory)
        if (!identityEvidence) return null
        if (!exactId && !(artistFile || artistDescription || artistCategory && (itemFile || itemDescription)) && !(itemFile || itemDescription || itemCategory && (artistFile || artistDescription))) return null
        if (PORTRAIT_TERMS.any { containsPhrase(text, it) } && !COVER_TERMS.any { containsPhrase(text, it) }) return null
        if (artistFile || artistDescription || artistCategory) evidence += "artist_match"
        if (itemFile || itemDescription || itemCategory) evidence += "title_match"
        val artistScore = when { artistFile -> 0.36; artistDescription -> 0.30; artistCategory -> 0.22; exactId -> 0.42; else -> 0.0 }
        val itemScore = when { itemFile -> 0.40; itemDescription -> 0.34; itemCategory -> 0.24; exactId -> 0.42; else -> 0.0 }
        val coverCue = if (COVER_TERMS.any { containsPhrase(text, it) }) 0.14 else 0.0
        if (coverCue > 0) evidence += "cover_art_type"
        val square = (context.kind == CommonsArtworkKind.ALBUM || context.kind == CommonsArtworkKind.TRACK) &&
            context.itemName != null
        val ratio = aspectRatio(image)
        if (ratio > 0 && ratio !in 0.65..1.45) return null
        val aspectBonus = if (square && ratio in 0.85..1.18) 0.07 else 0.0
        if (aspectBonus > 0) evidence += "square_cover"
        val dimensionBonus = dimensionsBonus(context.kind, image, evidence)
        return artistScore + itemScore + coverCue + aspectBonus + dimensionBonus
    }

    private fun dimensionsBonus(kind: CommonsArtworkKind, image: CommonsImage, evidence: MutableSet<String>): Double {
        evidence += "minimum_resolution"
        val ratio = aspectRatio(image)
        return when (kind) {
            CommonsArtworkKind.ARTIST -> when {
                ratio in 0.6..1.2 -> 0.10.also { evidence += "portrait_or_square" }
                ratio > 1.8 -> 0.03.also { evidence += "wide_band_photo" }
                else -> 0.06
            }
            CommonsArtworkKind.ALBUM, CommonsArtworkKind.TRACK -> 0.08
        }
    }

    private fun aspectRatio(image: CommonsImage): Double {
        val width = image.width ?: return 0.0
        val height = image.height ?: return 0.0
        return if (width > 0 && height > 0) width.toDouble() / height else 0.0
    }

    private fun containsPhrase(text: String, phrase: String): Boolean = phrase.isNotBlank() &&
        (text == phrase || text.startsWith("$phrase ") || text.endsWith(" $phrase") || text.contains(" $phrase "))

    private fun threshold(kind: CommonsArtworkKind): Double = when (kind) {
        CommonsArtworkKind.ARTIST -> 0.75
        CommonsArtworkKind.ALBUM, CommonsArtworkKind.TRACK -> 0.74
    }

    private val PHOTO_TERMS = setOf("portrait", "photo", "photograph", "promotional photo", "press photo", "headshot", "official photo")
    private val LIVE_TERMS = setOf("live", "concert", "performance", "stage")
    private val ARTWORK_TERMS = setOf("album cover", "cover art", "record sleeve", "album artwork", "single cover", "discography")
    private val PORTRAIT_TERMS = setOf("portrait", "headshot", "concert photo", "live performance", "on stage")
    private val COVER_TERMS = setOf("cover", "album cover", "front cover", "single cover", "album artwork", "record sleeve", "front cover artwork")
    private const val AMBIGUITY_MARGIN = 0.04
}

internal object CommonsArtworkLicense {
    fun isStorable(shortName: String?, licenseUrl: String?, restrictions: String?, attribution: String?): Boolean {
        if (shortName.isNullOrBlank() || !restrictions.isNullOrBlank()) return false
        val label = shortName.lowercase().replace('-', ' ').replace('_', ' ').replace(Regex("\\s+"), " ").trim()
        val normalizedUrl = if (!licenseUrl.isNullOrBlank()) safeLicenseUrl(licenseUrl) ?: return false else null
        val cc0 = label.matches(Regex("cc0(?: 1\\.0)?")) || label == "public domain" || label.startsWith("public domain ")
        val by = label.matches(Regex("cc by (?:1\\.0|2\\.0|2\\.5|3\\.0|4\\.0)"))
        val bySa = label.matches(Regex("cc by sa (?:1\\.0|2\\.0|2\\.5|3\\.0|4\\.0)"))
        if (!cc0 && !by && !bySa) return false
        if (normalizedUrl != null && ("creativecommons.org" !in normalizedUrl && "wikimedia.org" !in normalizedUrl)) return false
        if ((by || bySa) && attribution.isNullOrBlank()) return false
        return true
    }

    private fun safeLicenseUrl(value: String): String? = runCatching {
        URI.create(value).takeIf { it.scheme == "https" && it.userInfo == null && it.host?.lowercase() in setOf("creativecommons.org", "www.creativecommons.org", "commons.wikimedia.org") }
            ?.toString()
    }.getOrNull()
}
