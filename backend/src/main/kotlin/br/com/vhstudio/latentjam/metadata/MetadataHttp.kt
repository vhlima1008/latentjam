/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.security.MessageDigest

internal class ProviderRateLimitException(val retryAfterSeconds: Long) : IOException("Provider rate limit reached")
internal class ProviderUnavailableException(message: String, val retryAfterSeconds: Long? = null) : IOException(message)

internal data class ProviderSnapshot(
    val enabled: Boolean,
    val configured: Boolean,
    val requestCount: Long,
    val rateLimitCount: Long,
    val lastSuccessAt: String?,
    val lastErrorAt: String?,
    val lastError: String?,
)

internal class ProviderHealth(private val repository: MetadataRepository) {
    fun request(provider: String) = repository.recordProviderRequest(provider)
    fun success(provider: String) = repository.recordProviderSuccess(provider)
    fun rateLimited(provider: String, retryAfter: Long) = repository.recordProviderRateLimit(provider, retryAfter)
    fun failure(provider: String, message: String) = repository.recordProviderFailure(provider, message)

    fun snapshot(provider: String, enabled: Boolean, configured: Boolean): ProviderSnapshot {
        val status = repository.providerMetrics(provider)
        return ProviderSnapshot(enabled, configured, status.requests, status.rateLimits, status.successAt, status.errorAt, status.error)
    }
}

internal class ProviderRateLimiter(private val minimumInterval: Duration) {
    private val mutex = Mutex()
    private var nextAllowedNanos = 0L

    suspend fun acquire() = mutex.withLock {
        val now = System.nanoTime()
        val waitNanos = (nextAllowedNanos - now).coerceAtLeast(0)
        if (waitNanos > 0) delay((waitNanos / 1_000_000L).coerceAtLeast(1))
        nextAllowedNanos = System.nanoTime() + minimumInterval.toNanos()
    }
}

internal class MetadataHttpClient(
    private val config: MetadataConfig,
    private val repository: MetadataRepository,
    private val health: ProviderHealth,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(config.requestTimeoutSeconds))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    private val appUserAgent = config.musicBrainzUserAgent

    suspend fun getJson(
        provider: String,
        uri: URI,
        ttlSeconds: Long,
        limiter: ProviderRateLimiter? = null,
        userAgent: String = appUserAgent,
        headers: Map<String, String> = emptyMap(),
        allowNotFound: Boolean = true,
        cacheKey: String? = null,
    ): JsonElement? {
        val key = cacheKey ?: uri.toASCIIString()
        repository.providerCache(provider, key)?.let { cached ->
            if (cached.first == 404 && allowNotFound) return null
            cached.second?.let { return json.parseToJsonElement(it) }
        }
        var current = uri
        try {
            for (redirectCount in 0..MAX_REDIRECTS) {
                validateUri(provider, current, jsonRedirectHosts(provider))
                limiter?.acquire()
                val request = HttpRequest.newBuilder(current).timeout(Duration.ofSeconds(config.requestTimeoutSeconds))
                    .header("Accept", "application/json")
                    .header("User-Agent", userAgent)
                    .apply { headers.forEach { (name, value) -> header(name, value) } }
                    .GET().build()
                health.request(provider)
                val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
                if (response.statusCode() in 300..399) {
                    response.body().close()
                    if (redirectCount == MAX_REDIRECTS) throw IOException("Too many redirects from provider $provider")
                    val location = response.headers().firstValue("Location").orElseThrow { IOException("Provider redirect has no Location") }
                    current = current.resolve(location)
                    validateUri(provider, current, jsonRedirectHosts(provider))
                    continue
                }
                val body = response.body().use { readBounded(it, MAX_JSON_BYTES) }.toString(StandardCharsets.UTF_8)
                when (response.statusCode()) {
                    in 200..299 -> {
                        val parsed = runCatching { json.parseToJsonElement(body) }.getOrElse { throw IOException("Invalid JSON from provider $provider") }
                        val apiError = parsed.obj()["error"].obj()
                        val errorCode = apiError.string("code")
                        if (errorCode in TRANSIENT_API_ERRORS) {
                            health.failure(provider, "API error $errorCode")
                            throw ProviderUnavailableException("Provider $provider is temporarily unavailable",
                                retryAfter(response.headers().firstValue("Retry-After").orElse(null)))
                        }
                        val effectiveTtl = cacheTtlSeconds(ttlSeconds, response.headers().firstValue("Cache-Control").orElse(null), response.headers().firstValue("Expires").orElse(null))
                        if (effectiveTtl > 0) repository.recordProviderCache(provider, key, response.statusCode(), body, effectiveTtl, response.headers().firstValue("ETag").orElse(null), response.headers().firstValue("Last-Modified").orElse(null))
                        health.success(provider)
                        return parsed
                    }
                    404 -> {
                        if (allowNotFound) repository.recordProviderCache(provider, key, 404, null, minOf(ttlSeconds, NEGATIVE_CACHE_SECONDS))
                        health.success(provider)
                        return null
                    }
                    429 -> {
                        val retry = retryAfter(response.headers().firstValue("Retry-After").orElse(null))
                        health.rateLimited(provider, retry)
                        throw ProviderRateLimitException(retry)
                    }
                    408 -> {
                        response.body().close()
                        val retry = retryAfter(response.headers().firstValue("Retry-After").orElse(null))
                        health.failure(provider, "HTTP 408")
                        throw ProviderUnavailableException("Provider $provider request timed out", retry)
                    }
                    in 500..599 -> {
                        val retry = retryAfter(response.headers().firstValue("Retry-After").orElse(null)).takeIf { response.headers().firstValue("Retry-After").isPresent }
                        health.failure(provider, "HTTP ${response.statusCode()}")
                        throw ProviderUnavailableException("Provider $provider returned HTTP ${response.statusCode()}", retry)
                    }
                    else -> {
                        health.failure(provider, "HTTP ${response.statusCode()}")
                        throw IOException("Provider $provider returned HTTP ${response.statusCode()}")
                    }
                }
            }
            throw IOException("Too many redirects from provider $provider")
        } catch (failure: ProviderRateLimitException) { throw failure }
        catch (failure: ProviderUnavailableException) { throw failure }
        catch (failure: Exception) {
            health.failure(provider, failure::class.simpleName ?: "request failure")
            if (failure is IOException) throw failure
            throw IOException("Provider $provider request failed", failure)
        }
    }

    suspend fun getImage(
        uri: URI,
        allowedHosts: Set<String>,
        maxBytes: Int = MAX_IMAGE_BYTES,
        provider: String = "ARTWORK",
        limiter: ProviderRateLimiter? = null,
    ): ImagePayload {
        var current = uri
        for (redirectCount in 0..MAX_REDIRECTS) {
            validateUri("ARTWORK", current, allowedHosts)
            limiter?.acquire()
            val request = HttpRequest.newBuilder(current).timeout(Duration.ofSeconds(config.requestTimeoutSeconds))
                .header("User-Agent", appUserAgent)
                .header("Accept", "image/jpeg,image/png,image/webp,image/gif")
                .GET().build()
            health.request(provider)
            val response = try { client.send(request, HttpResponse.BodyHandlers.ofInputStream()) }
            catch (failure: Exception) { health.failure(provider, failure::class.simpleName ?: "request failure"); throw IOException("Artwork request failed", failure) }
            val status = response.statusCode()
            if (status in 300..399 && redirectCount < MAX_REDIRECTS) {
                response.body().close()
                val location = response.headers().firstValue("Location").orElseThrow { IOException("Artwork redirect has no Location") }
                current = current.resolve(location)
                continue
            }
            if (status == 429) {
                val retry = retryAfter(response.headers().firstValue("Retry-After").orElse(null))
                health.rateLimited(provider, retry)
                response.body().close()
                throw ProviderRateLimitException(retry)
            }
            if (status == 408 || status in 500..599) {
                val retry = retryAfter(response.headers().firstValue("Retry-After").orElse(null))
                    .takeIf { response.headers().firstValue("Retry-After").isPresent }
                response.body().close()
                health.failure(provider, "HTTP $status")
                throw ProviderUnavailableException("Artwork provider is temporarily unavailable (HTTP $status)", retry)
            }
            if (status !in 200..299) {
                response.body().close()
                health.failure(provider, "HTTP $status")
                throw IOException("Artwork provider returned HTTP $status")
            }
            val contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1)
            if (contentLength > maxBytes) { response.body().close(); health.failure(provider, "image exceeds configured size limit"); throw IOException("Artwork exceeds size limit") }
            val bytes = response.body().use { readBounded(it, maxBytes) }
            val type = response.headers().firstValue("Content-Type").orElse("").substringBefore(';').lowercase()
            if (type !in ALLOWED_IMAGE_MIME) { health.failure(provider, "unsupported artwork MIME type"); throw IOException("Unsupported artwork content type") }
            health.success(provider)
            return ImagePayload(bytes, type, current)
        }
        throw IOException("Too many artwork redirects")
    }

    fun parseJson(body: String): JsonElement = json.parseToJsonElement(body)

    private fun validateUri(provider: String, uri: URI, extraHosts: Set<String>? = null) {
        val allowed = extraHosts ?: PROVIDER_HOSTS[provider.uppercase()]
            ?: throw IOException("Unknown metadata provider host policy")
        val host = uri.host?.lowercase() ?: throw IOException("Invalid provider host")
        require(uri.scheme.equals("https", true) && uri.userInfo == null && (uri.port == -1 || uri.port == 443) &&
            allowed.any { host == it || host.endsWith(".$it") }) { "Provider URL is outside the HTTPS allowlist" }
    }

    private fun jsonRedirectHosts(provider: String): Set<String>? = when (provider.uppercase()) {
        "COVER_ART_ARCHIVE" -> setOf("coverartarchive.org", "archive.org")
        else -> PROVIDER_HOSTS[provider.uppercase()]
    }

    private fun retryAfter(value: String?): Long {
        val seconds = value?.toLongOrNull()
        if (seconds != null) return seconds.coerceIn(1, MAX_RETRY_SECONDS)
        val date = value?.let { runCatching { java.time.ZonedDateTime.parse(it).toInstant() }.getOrNull() }
        return date?.let { Duration.between(Instant.now(), it).seconds.coerceAtLeast(1) }?.coerceAtMost(MAX_RETRY_SECONDS) ?: DEFAULT_RETRY_SECONDS
    }

    private fun cacheTtlSeconds(requested: Long, cacheControl: String?, expires: String?): Long {
        if (cacheControl.orEmpty().split(',').any { it.trim().equals("no-store", ignoreCase = true) }) return 0
        val maxAge = Regex("(?:^|,)\\s*max-age\\s*=\\s*\"?(\\d+)\"?", RegexOption.IGNORE_CASE)
            .find(cacheControl.orEmpty())?.groupValues?.getOrNull(1)?.toLongOrNull()
        val expiresAt = expires?.let { runCatching { java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull() }
        val expiresSeconds = expiresAt?.let { Duration.between(Instant.now(), it).seconds.coerceAtLeast(0) }
        return listOfNotNull(requested, maxAge, expiresSeconds).minOrNull() ?: requested
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw IOException("Provider response exceeds size limit")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
        const val MAX_IMAGE_BYTES = 15 * 1024 * 1024
        const val MAX_REDIRECTS = 4
        const val MAX_RETRY_SECONDS = 3600L
        const val DEFAULT_RETRY_SECONDS = 30L
        const val NEGATIVE_CACHE_SECONDS = 7 * 24 * 3600L
        private val ALLOWED_IMAGE_MIME = setOf("image/jpeg", "image/png", "image/gif")
        private val TRANSIENT_API_ERRORS = setOf("maxlag", "ratelimited", "readonly", "internal_api_error_DBConnectionError", "internal_api_error_DBQueryError")
        private val PROVIDER_HOSTS = mapOf(
            "MUSICBRAINZ" to setOf("musicbrainz.org"),
            "COVER_ART_ARCHIVE" to setOf("coverartarchive.org"),
            "WIKIDATA" to setOf("wikidata.org"),
            "WIKIPEDIA" to setOf("wikipedia.org"),
            "WIKIMEDIA_COMMONS" to setOf("wikimedia.org"),
            "THEAUDIODB" to setOf("theaudiodb.com"),
            "LASTFM" to setOf("audioscrobbler.com"),
            "FANART" to setOf("fanart.tv"),
            "ACOUSTID" to setOf("acoustid.org"),
            "ARTWORK" to setOf("archive.org", "coverartarchive.org", "wikimedia.org", "theaudiodb.com", "fanart.tv", "last.fm", "audioscrobbler.com", "fcdn.net"),
        )
    }
}

internal data class ImagePayload(val bytes: ByteArray, val mimeType: String, val finalUri: URI)

internal fun encodeQuery(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

internal fun privateCacheKey(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
