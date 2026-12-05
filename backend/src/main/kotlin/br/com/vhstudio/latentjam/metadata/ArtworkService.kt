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
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import javax.imageio.ImageIO

internal data class ArtworkAsset(
    val bytes: ByteArray,
    val mimeType: String,
    val etag: String,
    val storageAllowed: Boolean,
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

    suspend fun saveCommons(entityType: String, entityId: String, image: CommonsImage): ArtworkDto? {
        if (!image.reusable) {
            repository.saveSource(SourceRecord(entityType, entityId, "artworkLicense", "WIKIMEDIA_COMMONS", image.filename,
                image.pageUrl, license = image.license, attribution = image.attribution, storageAllowed = false, verified = true))
            return null
        }
        val remote = http.getImage(image.thumbnailUrl?.let(URI::create) ?: image.imageUrl, setOf("wikimedia.org"), provider = "WIKIMEDIA_COMMONS")
        val stored = persist(remote.bytes, remote.mimeType)
        val artwork = ArtworkRecord(
            entityType = entityType, entityId = entityId, artworkType = if (entityType == "ARTIST") "PHOTO" else "COVER",
            provider = "WIKIMEDIA_COMMONS", externalId = image.filename, sourceUrl = image.pageUrl,
            imageUrl = image.thumbnailUrl ?: image.imageUrl.toString(), cachePath = stored.relativePath,
            mimeType = remote.mimeType, width = stored.width, height = stored.height, sha256 = stored.sha256,
            creator = image.creator, attribution = image.attribution ?: image.creator, license = image.license,
            licenseUrl = image.licenseUrl, storageAllowed = true, primary = true,
        )
        val id = repository.saveArtwork(artwork)
        repository.saveSource(SourceRecord(entityType, entityId, "artwork", "WIKIMEDIA_COMMONS", image.filename, image.pageUrl,
            1.0, image.license, artwork.attribution, true, true))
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
        ))
        repository.saveSource(SourceRecord(entityType, entityId, "artwork", provider, externalId, sourceUrl,
            0.8, license, attribution, storageAllowed, true))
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
