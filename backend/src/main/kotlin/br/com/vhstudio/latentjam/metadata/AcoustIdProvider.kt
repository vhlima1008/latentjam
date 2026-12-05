/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.metadata

import br.com.vhstudio.latentjam.MetadataConfig
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.time.Duration

internal data class AcousticFingerprint(val fingerprint: String, val durationSeconds: Int)

internal class AcoustIdProvider(private val http: MetadataHttpClient, private val config: MetadataConfig) {
    private val limiter = ProviderRateLimiter(Duration.ofMillis(400))

    suspend fun lookup(fingerprint: AcousticFingerprint): List<String> {
        if (!config.acoustIdEnabled || !config.acoustIdConfigured) return emptyList()
        val query = listOf(
            "meta" to "recordings+releasegroups",
            "duration" to fingerprint.durationSeconds.toString(),
            "fingerprint" to fingerprint.fingerprint,
            "format" to "json",
        ).joinToString("&") { (key, value) -> "$key=${encodeQuery(value)}" }
        val body = http.getJson("ACOUSTID", URI.create("https://api.acoustid.org/v2/lookup?$query"), 7L * 24 * 3600,
            limiter = limiter,
            headers = mapOf("Acoustid-App-Key" to requireNotNull(config.acoustIdApiKey), "Acoustid-User-Key" to requireNotNull(config.acoustIdUserKey)),
            cacheKey = "lookup:${privateCacheKey(query + config.acoustIdApiKey + config.acoustIdUserKey)}")
            ?: return emptyList()
        if (body.obj().string("status") != "ok") return emptyList()
        return body.obj()["results"].array().flatMap { result ->
            result.obj()["recordings"].array().mapNotNull { MetadataNormalizer.validMbid(it.obj().string("id")) }
        }.distinct().take(10)
    }

    companion object {
        fun fingerprint(file: Path, timeoutSeconds: Long = 45): AcousticFingerprint {
            require(Files.isRegularFile(file)) { "Audio file is unavailable" }
            val process = ProcessBuilder(System.getenv("FPCALC_BIN")?.takeIf(String::isNotBlank) ?: "fpcalc", "-json", file.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    process.destroyForcibly(); throw IOException("Chromaprint timed out")
                }
                val output = process.inputStream.use { input -> input.readNBytes(128 * 1024).toString(Charsets.UTF_8) }
                if (process.exitValue() != 0) throw IOException("Chromaprint failed")
                val root = kotlinx.serialization.json.Json.parseToJsonElement(output).obj()
                val duration = root.string("duration")?.toDoubleOrNull()?.toInt()?.takeIf { it in 1..86_400 }
                    ?: throw IOException("Chromaprint did not report a valid duration")
                val fingerprint = root.string("fingerprint")?.takeIf { it.length in 8..100_000 }
                    ?: throw IOException("Chromaprint did not report a fingerprint")
                return AcousticFingerprint(fingerprint, duration)
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
    }
}
