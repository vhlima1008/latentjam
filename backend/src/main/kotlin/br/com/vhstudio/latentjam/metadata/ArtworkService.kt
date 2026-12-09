/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

internal data class ArtworkAsset(
    val bytes: ByteArray,
    val mimeType: String,
    val etag: String,
    val storageAllowed: Boolean,
)

internal data class FallbackArtworkBackground(
    val asset: ArtworkAsset,
    val artwork: ArtworkDto,
)

internal data class StoredArtwork(
    val id: java.util.UUID,
    val relativePath: String?,
    val imageUrl: String?,
    val provider: String,
    val mimeType: String?,
    val sha256: String?,
    val storageAllowed: Boolean,
)

private data class PersistedArtwork(val relativePath: String, val sha256: String, val width: Int, val height: Int)

internal class ArtworkService(
    private val config: MetadataConfig,
    private val http: MetadataHttpClient,
    private val repository: MetadataRepository,
) {
    init {
        Files.createDirectories(config.cachePath)
        require(!Files.isSymbolicLink(config.cachePath)) { "Artwork cache directory must not be a symbolic link" }
    }

    fun saveCommons(
        entityType: String,
        entityId: String,
        artworkType: String,
        image: CommonsImage,
        payload: ImagePayload,
        confidence: Double,
    ): ArtworkDto? {
        if (!image.reusable) {
            repository.saveSource(SourceRecord(entityType, entityId, "artworkLicense", "WIKIMEDIA_COMMONS", image.filename,
                image.pageUrl, license = image.license, attribution = image.attribution, storageAllowed = false, verified = true))
            return null
        }
        if (payload.bytes.isEmpty() || payload.bytes.size > config.wikimediaMaxDownloadBytes ||
            payload.mimeType != image.mimeType || payload.finalUri.host?.lowercase()?.let { it == "wikimedia.org" || it.endsWith(".wikimedia.org") } != true) {
            throw IOException("Commons artwork download failed validation")
        }
        val stored = persist(payload.bytes, payload.mimeType)
        val artwork = ArtworkRecord(
            entityType = entityType, entityId = entityId, artworkType = artworkType,
            provider = "WIKIMEDIA_COMMONS", externalId = image.filename, sourceUrl = image.pageUrl,
            imageUrl = image.imageUrl.toString(), cachePath = stored.relativePath,
            mimeType = payload.mimeType, width = stored.width, height = stored.height, sha256 = stored.sha256,
            creator = image.creator, attribution = image.attribution ?: image.creator, license = image.license,
            licenseUrl = image.licenseUrl, storageAllowed = true, primary = true,
            paletteId = repository.ensureArtworkPalette(entityType, entityId).id,
        )
        val id = repository.saveArtwork(artwork)
        repository.saveSource(SourceRecord(entityType, entityId, "artwork", "WIKIMEDIA_COMMONS", image.filename, image.pageUrl,
            confidence.coerceIn(0.0, 1.0), image.license, artwork.attribution, true, true))
        return repository.artwork(id)
    }

    fun saveRemote(
        entityType: String,
        entityId: String,
        artworkType: String,
        provider: String,
        externalId: String?,
        sourceUrl: String?,
        imageUrl: String,
        creator: String? = null,
        attribution: String? = null,
        license: String? = null,
        licenseUrl: String? = null,
        storageAllowed: Boolean = false,
        width: Int? = null,
        height: Int? = null,
    ): ArtworkDto? {
        val uri = runCatching { URI.create(imageUrl) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host == null || uri.userInfo != null) return null
        val allowed = isProviderImageHost(provider, uri.host.lowercase())
        if (!allowed) return null
        val id = repository.saveArtwork(ArtworkRecord(
            entityType = entityType, entityId = entityId, artworkType = artworkType, provider = provider,
            externalId = externalId, sourceUrl = sourceUrl, imageUrl = imageUrl, creator = creator,
            attribution = attribution, license = license, licenseUrl = licenseUrl, storageAllowed = storageAllowed,
            width = width, height = height, primary = true, expiresAt = Instant.now().plusSeconds(30L * 24 * 3600),
            paletteId = repository.ensureArtworkPalette(entityType, entityId).id,
        ))
        repository.saveSource(SourceRecord(entityType, entityId, "artwork", provider, externalId, sourceUrl,
            0.8, license, attribution, storageAllowed, true))
        return repository.artwork(id)
    }

    /** Supplies a locally generated visual when every cover source misses. */
    fun saveFallback(
        entityType: String,
        entityId: String,
        artworkType: String,
        title: String,
        subtitle: String?,
        background: FallbackArtworkBackground? = null,
        includeText: Boolean = true,
    ): ArtworkDto? {
        val safeTitle = MetadataNormalizer.display(title) ?: return null
        if (entityType.equals("TRACK", ignoreCase = true) && repository.trackHasAlbum(entityId)) return null
        if (repository.hasResolvedRealArtwork(entityType, entityId)) return null
        val safeSubtitle = MetadataNormalizer.display(subtitle)
        val reusableBackground = background?.takeIf {
            it.asset.storageAllowed && it.artwork.storageAllowed &&
                it.artwork.type.equals("BACKGROUND", ignoreCase = true) &&
                it.artwork.provider.equals("WIKIMEDIA_COMMONS", ignoreCase = true) &&
                it.artwork.sourceUrl?.startsWith("https://commons.wikimedia.org/") == true &&
                !it.artwork.license.isNullOrBlank() && !it.artwork.attribution.isNullOrBlank()
        }
        val palette = repository.ensureArtworkPalette(entityType, entityId)
        val templateId = if (entityType.equals("ARTIST", ignoreCase = true)) "artist-monogram-v4" else "release-cover-v4"
        // Artist cards use a centered monogram in the UI. Keep the persisted circular
        // avatar free of duplicate text; album and standalone-track covers retain titles.
        val renderText = includeText && !entityType.equals("ARTIST", ignoreCase = true)
        val bytes = FallbackArtworkRenderer.render(safeTitle, safeSubtitle, reusableBackground?.asset?.bytes, renderText, palette)
        val stored = persist(bytes, "image/png")
        val version = "v4"
        val fingerprint = "$version-${sha256((entityType + "|" + entityId + "|" + artworkType).toByteArray(StandardCharsets.UTF_8))}"
        val fallbackDescription = if (entityType == "ARTIST") "This is not an artist portrait." else "This is not the original release cover."
        val attribution = reusableBackground?.let {
            "Generated visual created by LatentJam using a licensed generic music background from Wikimedia Commons. " +
                "Background attribution: ${it.artwork.attribution}. $fallbackDescription"
        } ?: "Visual generated locally by LatentJam; $fallbackDescription"
        val creator = reusableBackground?.let { "LatentJam; ${it.artwork.creator ?: it.artwork.attribution} (generic background)" } ?: "LatentJam"
        val id = repository.saveArtwork(ArtworkRecord(
            entityType = entityType,
            entityId = entityId,
            artworkType = artworkType,
            provider = "LATENTJAM_FALLBACK",
            externalId = fingerprint,
            sourceUrl = reusableBackground?.artwork?.sourceUrl,
            cachePath = stored.relativePath,
            mimeType = "image/png",
            width = stored.width,
            height = stored.height,
            sha256 = stored.sha256,
            creator = creator,
            attribution = attribution,
            license = reusableBackground?.artwork?.license ?: "LatentJam generated fallback",
            licenseUrl = reusableBackground?.artwork?.licenseUrl,
            storageAllowed = true,
            primary = false,
            paletteId = palette.id,
            fallbackTitle = safeTitle,
            fallbackSubtitle = safeSubtitle,
            templateId = templateId,
        ))
        repository.saveSource(SourceRecord(entityType, entityId, "artwork", "LATENTJAM_FALLBACK", fingerprint,
            reusableBackground?.artwork?.sourceUrl, null, reusableBackground?.artwork?.license ?: "LatentJam generated fallback", attribution, true, true))
        return repository.artwork(id)
    }

    suspend fun load(id: java.util.UUID): ArtworkAsset? {
        val artwork = repository.artworkAsset(id) ?: return null
        if (artwork.storageAllowed && artwork.relativePath != null) {
            val path = safeCachePath(artwork.relativePath)
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
            val bytes = Files.readAllBytes(path)
            if (bytes.size > MetadataHttpClient.MAX_IMAGE_BYTES) return null
            val mimeType = artwork.mimeType ?: detectMime(path)
            validateImage(bytes, mimeType)
            if (artwork.sha256 != null && artwork.sha256 != sha256(bytes)) return null
            return ArtworkAsset(bytes, mimeType, artwork.sha256 ?: sha256(bytes), true)
        }
        val url = artwork.imageUrl ?: return null
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return null
        val hosts = hostAllowlist(artwork.provider)
        val downloaded = http.getImage(uri, hosts, provider = artwork.provider)
        validateImage(downloaded.bytes, downloaded.mimeType)
        return ArtworkAsset(downloaded.bytes, downloaded.mimeType, sha256(downloaded.bytes), false)
    }

    private fun persist(bytes: ByteArray, mimeType: String): PersistedArtwork {
        val dimensions = validateImage(bytes, mimeType)
        val hash = sha256(bytes)
        val ext = when (mimeType) { "image/png" -> "png"; "image/gif" -> "gif"; else -> "jpg" }
        val name = "$hash.$ext"
        val destination = safeCachePath(name)
        if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            val temp = Files.createTempFile(config.cachePath, ".artwork-", ".tmp")
            try {
                Files.write(temp, bytes)
                runCatching { Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE) }
                    .recoverCatching { Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING) }
                    .getOrThrow()
            } finally { Files.deleteIfExists(temp) }
        }
        return PersistedArtwork(name, hash, dimensions.first, dimensions.second)
    }

    private fun safeCachePath(relative: String): Path {
        require(relative.matches(Regex("[a-f0-9]{64}\\.(jpg|png|gif)"))) { "Invalid artwork cache key" }
        val path = config.cachePath.resolve(relative).normalize()
        require(path.startsWith(config.cachePath) && !Files.isSymbolicLink(path)) { "Artwork cache path is unsafe" }
        return path
    }

    private fun validateImage(bytes: ByteArray, mimeType: String): Pair<Int, Int> {
        if (bytes.isEmpty() || bytes.size > MetadataHttpClient.MAX_IMAGE_BYTES) throw IOException("Artwork size is invalid")
        if (mimeType !in setOf("image/jpeg", "image/png", "image/gif")) throw IOException("Artwork MIME type is not allowed")
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: throw IOException("Artwork image is invalid")
        input.use {
            val reader = ImageIO.getImageReaders(it).asSequence().firstOrNull() ?: throw IOException("Unsupported image encoding")
            reader.input = it
            try {
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..8192 || height !in 1..8192 || width.toLong() * height > MAX_PIXELS) throw IOException("Artwork dimensions exceed limits")
                return width to height
            } finally { reader.dispose() }
        }
    }

    private fun detectMime(path: Path): String = when (path.fileName.toString().substringAfterLast('.')) {
        "png" -> "image/png"; "gif" -> "image/gif"; else -> "image/jpeg"
    }

    private fun isProviderImageHost(provider: String, host: String): Boolean = hostAllowlist(provider).any { host == it || host.endsWith(".$it") }

    private fun hostAllowlist(provider: String): Set<String> = when (provider.uppercase()) {
        "COVER_ART_ARCHIVE" -> setOf("coverartarchive.org", "archive.org")
        "WIKIMEDIA_COMMONS" -> setOf("wikimedia.org")
        "THEAUDIODB" -> setOf("theaudiodb.com")
        "LASTFM" -> setOf("last.fm", "audioscrobbler.com", "fcdn.net")
        "FANART" -> setOf("fanart.tv")
        else -> emptySet()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object { private const val MAX_PIXELS = 32_000_000L }
}

/** A LatentJam-style card that can use a verified local artist photo without losing its attribution. */
internal object FallbackArtworkRenderer {
    private const val SIZE = 512
    private const val MAX_BACKGROUND_EDGE = 1024
    private const val MAX_PIXELS = 32_000_000L

    fun render(
        title: String,
        subtitle: String?,
        backgroundBytes: ByteArray? = null,
        includeText: Boolean = true,
        palette: ArtworkPaletteDto = ArtworkPalettes.forEntity("ALBUM", "$title|${subtitle.orEmpty()}"),
    ): ByteArray {
        val image = BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            val background = backgroundBytes?.let(::decodeBackground)
            if (background != null) {
                drawCoverCrop(graphics, background)
                graphics.paint = GradientPaint(0f, 0f, withAlpha(Color.decode(palette.primaryColor), 125), SIZE.toFloat(), SIZE.toFloat(), withAlpha(Color.decode(palette.secondaryColor), 150))
                graphics.fillRect(0, 0, SIZE, SIZE)
                background.flush()
            } else {
                graphics.paint = GradientPaint(0f, 0f, Color.decode(palette.primaryColor), SIZE.toFloat(), SIZE.toFloat(), Color.decode(palette.secondaryColor))
                graphics.fillRect(0, 0, SIZE, SIZE)
            }

            graphics.paint = GradientPaint(0f, SIZE * 0.50f, Color(0, 0, 0, 0), 0f, SIZE.toFloat(), withAlpha(Color.decode(palette.shapeSecondaryColor), 112))
            graphics.fillRect(0, 0, SIZE, SIZE)
            graphics.color = withAlpha(Color.decode(palette.shapeColor), (palette.shapeOpacity * 255).toInt().coerceIn(0, 255))
            graphics.fill(Ellipse2D.Double(SIZE * 0.42, -SIZE * 0.22, SIZE * 0.82, SIZE * 0.82))
            graphics.color = withAlpha(Color.decode(palette.shapeSecondaryColor), (palette.secondaryShapeOpacity * 255).toInt().coerceIn(0, 255))
            graphics.fill(Ellipse2D.Double(-SIZE * 0.27, SIZE * 0.55, SIZE * 0.84, SIZE * 0.84))

            // Text belongs to this generated raster, so keep its contrast local to the
            // fallback artwork instead of adding a CSS filter that could touch real art.
            graphics.paint = GradientPaint(
                0f, SIZE * 0.24f, Color(0, 0, 0, 0),
                0f, SIZE.toFloat(), Color(0, 0, 0, 200),
            )
            graphics.fillRect(0, 0, SIZE, SIZE)

            if (includeText) {
                graphics.font = Font("SansSerif", Font.BOLD, 38)
                graphics.color = Color(0, 0, 0, 90)
                drawWrapped(graphics, title, 38, 312, 440, 47, 3)
                graphics.color = Color.decode(palette.textColor)
                drawWrapped(graphics, title, 36, 310, 440, 47, 3)
                if (!subtitle.isNullOrBlank()) {
                    graphics.font = Font("SansSerif", Font.PLAIN, 21)
                    graphics.color = Color(0, 0, 0, 75)
                    drawWrapped(graphics, subtitle, 38, 422, 440, 28, 2)
                    graphics.color = Color(255, 255, 255, 230)
                    drawWrapped(graphics, subtitle, 36, 420, 440, 28, 2)
                }
            }
        } finally {
            graphics.dispose()
        }
        return ByteArrayOutputStream().use { output ->
            check(ImageIO.write(image, "png", output)) { "PNG fallback encoder is unavailable" }
            output.toByteArray()
        }
    }

    private fun withAlpha(color: Color, alpha: Int): Color = Color(color.red, color.green, color.blue, alpha)

    private fun decodeBackground(bytes: ByteArray): BufferedImage? {
        if (bytes.isEmpty() || bytes.size > MetadataHttpClient.MAX_IMAGE_BYTES) return null
        val stream = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return null
        stream.use {
            val reader = ImageIO.getImageReaders(it).asSequence().firstOrNull() ?: return null
            reader.input = it
            try {
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..8192 || height !in 1..8192 || width.toLong() * height > MAX_PIXELS) return null
                val sample = ((maxOf(width, height) + MAX_BACKGROUND_EDGE - 1) / MAX_BACKGROUND_EDGE).coerceAtLeast(1)
                val parameters = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                return reader.read(0, parameters)
            } catch (_: Exception) {
                return null
            } finally {
                reader.dispose()
            }
        }
    }

    private fun drawCoverCrop(graphics: java.awt.Graphics2D, source: BufferedImage) {
        val scale = maxOf(SIZE.toDouble() / source.width, SIZE.toDouble() / source.height)
        val width = kotlin.math.ceil(source.width * scale).toInt()
        val height = kotlin.math.ceil(source.height * scale).toInt()
        graphics.drawImage(source, (SIZE - width) / 2, (SIZE - height) / 2, width, height, null)
    }

    private fun drawWrapped(graphics: java.awt.Graphics2D, value: String, x: Int, y: Int, maxWidth: Int, lineHeight: Int, maxLines: Int) {
        val words = value.split(Regex("\\s+")).filter(String::isNotBlank)
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val next = if (current.isEmpty()) word else "$current $word"
            if (current.isNotEmpty() && graphics.fontMetrics.stringWidth(next) > maxWidth) {
                lines += current
                current = word
                if (lines.size >= maxLines) break
            } else current = next
        }
        if (lines.size < maxLines && current.isNotEmpty()) lines += current
        if (lines.size == maxLines && words.joinToString(" ").length > lines.joinToString(" ").length) {
            val last = lines.last()
            lines[lines.lastIndex] = last.takeWhileWithWidth(graphics, maxWidth - graphics.fontMetrics.stringWidth("…")) + "…"
        }
        lines.forEachIndexed { index, line -> graphics.drawString(line, x, y + index * lineHeight) }
    }

    private fun String.takeWhileWithWidth(graphics: java.awt.Graphics2D, maxWidth: Int): String {
        var end = length
        while (end > 0 && graphics.fontMetrics.stringWidth(take(end)) > maxWidth) end--
        return take(end)
    }
}

/** Small, reviewed, locally bundled Commons backgrounds used only after artist-photo lookup misses. */
internal object GenericFallbackBackgrounds {
    private data class AssetDefinition(
        val filename: String,
        val pageUrl: String,
        val creator: String,
        val attribution: String,
        val license: String,
        val licenseUrl: String,
    )

    private val definitions = listOf(
        AssetDefinition(
            filename = "commons-concert-crowd.jpg",
            pageUrl = "https://commons.wikimedia.org/wiki/File:Crowd_at_Tokio_Hotel_concert_at_Christopher_Street_Day_Berlin_2023-07-22_17.jpg",
            creator = "Leonhard Lenz",
            attribution = "Leonhard Lenz (user GPSLeo), Wikimedia Commons; cropped, tinted and composited by LatentJam",
            license = "CC0 1.0",
            licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/",
        ),
        AssetDefinition(
            filename = "commons-concert-stage.jpg",
            pageUrl = "https://commons.wikimedia.org/wiki/File:Le_Badaboum_Paris_concert_stage.jpg",
            creator = "Shawndeney",
            attribution = "Shawndeney, Wikimedia Commons; cropped, tinted and composited by LatentJam",
            license = "CC0 1.0",
            licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/",
        ),
        AssetDefinition(
            filename = "commons-music-instruments.jpg",
            pageUrl = "https://commons.wikimedia.org/wiki/File:Music-technology-guitar-microphone-studio-amplifier-846852-pxhere.jpg",
            creator = "rafabendo",
            attribution = "rafabendo, via PxHere and Wikimedia Commons; cropped, tinted and composited by LatentJam",
            license = "CC0 1.0",
            licenseUrl = "https://creativecommons.org/publicdomain/zero/1.0/",
        ),
        AssetDefinition(
            filename = "commons-stage-crowd.jpg",
            pageUrl = "https://commons.wikimedia.org/wiki/File:Spring_weekend_2024_-_Jumbotronand_speakers_setup.jpg",
            creator = "Quick-ease2020",
            attribution = "Quick-ease2020, Wikimedia Commons; cropped, tinted and composited by LatentJam",
            license = "CC BY 4.0",
            licenseUrl = "https://creativecommons.org/licenses/by/4.0/",
        ),
    )

    private val assets by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { definitions.mapNotNull(::load) }

    fun choose(entityType: String, entityId: String): FallbackArtworkBackground? {
        val candidates = assets
        if (candidates.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest("$entityType|$entityId".toByteArray(StandardCharsets.UTF_8))
        val bucket = (digest[0].toInt() and 0xff) * 256 + (digest[1].toInt() and 0xff)
        val index = bucket % candidates.size
        return candidates[index]
    }

    private fun load(definition: AssetDefinition): FallbackArtworkBackground? {
        val bytes = GenericFallbackBackgrounds::class.java.getResourceAsStream("/metadata/fallback/${definition.filename}")
            ?.use { it.readBytes() } ?: return null
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val artwork = ArtworkDto(
            id = "bundled:${definition.filename}",
            url = "bundled:${definition.filename}",
            type = "BACKGROUND",
            provider = "WIKIMEDIA_COMMONS",
            sourceUrl = definition.pageUrl,
            creator = definition.creator,
            attribution = definition.attribution,
            license = definition.license,
            licenseUrl = definition.licenseUrl,
            mimeType = "image/jpeg",
            storageAllowed = true,
        )
        return FallbackArtworkBackground(ArtworkAsset(bytes, "image/jpeg", sha, true), artwork)
    }
}
