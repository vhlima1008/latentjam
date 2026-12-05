/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import java.net.URI
import java.time.Duration

internal data class CoverArtImage(
    val type: String,
    val image: URI,
    val thumbnail: URI?,
    val mimeType: String?,
    val width: Int?,
    val height: Int?,
)

internal data class CoverArtResult(val releaseId: String, val images: List<CoverArtImage>) {
    val front: CoverArtImage? get() = images.firstOrNull { it.type == "FRONT" }
    val back: CoverArtImage? get() = images.firstOrNull { it.type == "BACK" }
}

internal class CoverArtArchiveProvider(private val http: MetadataHttpClient) {
    private val limiter = ProviderRateLimiter(Duration.ofSeconds(1))

    suspend fun release(mbid: String): CoverArtResult? = lookup("release", mbid)
    suspend fun releaseGroup(mbid: String): CoverArtResult? = lookup("release-group", mbid)

    private suspend fun lookup(entity: String, mbid: String): CoverArtResult? {
        val id = MetadataNormalizer.validMbid(mbid) ?: return null
        val body = http.getJson(
            "COVER_ART_ARCHIVE",
            URI.create("https://coverartarchive.org/$entity/$id"),
            ttlSeconds = 30L * 24 * 3600,
            limiter = limiter,
        ) ?: return null
        val images = body.obj()["images"].array().mapNotNull { raw ->
            val value = raw.obj()
            val imageUrl = value.string("image")?.let { raw -> runCatching { URI.create(raw) }.getOrNull() } ?: return@mapNotNull null
            val thumbnails = value["thumbnails"].obj()
            val preferred = listOf("500", "large", "250", "small").firstNotNullOfOrNull { thumbnails.string(it) }
                ?: thumbnails.values.firstNotNullOfOrNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            val thumbUri = preferred?.let { runCatching { URI.create(it) }.getOrNull() }
            val types = value["types"].array().mapNotNull { it.primitive()?.uppercase() }
            val type = when {
                value["front"].primitive()?.toBooleanStrictOrNull() == true || "FRONT" in types -> "FRONT"
                value["back"].primitive()?.toBooleanStrictOrNull() == true || "BACK" in types -> "BACK"
                else -> "OTHER"
            }
            CoverArtImage(type, imageUrl, thumbUri, value.string("mime-type"), value.int("width"), value.int("height"))
        }
        return CoverArtResult(id, images)
    }
}
