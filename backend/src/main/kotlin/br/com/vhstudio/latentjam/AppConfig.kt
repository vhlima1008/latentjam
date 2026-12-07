/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import java.nio.file.Files
import java.nio.file.Path

internal data class AppConfig(
    val host: String,
    val port: Int,
    val jdbcUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val musicRoot: Path,
    val jwtSecret: ByteArray,
    val ownerBootstrapToken: String?,
    val secureCookies: Boolean,
    val indexBatchSize: Int,
    val webRoot: Path,
    val metadata: MetadataConfig,
) {
    companion object {
        fun fromEnvironment(): AppConfig {
            val music = Path.of(System.getenv("MUSIC_ROOT")?.takeIf(String::isNotBlank) ?: "/music")
            Files.createDirectories(music)
            val root = music.toRealPath()
            val secret = System.getenv("JWT_SECRET")?.toByteArray(Charsets.UTF_8)
                ?: error("JWT_SECRET must be configured")
            require(secret.size >= 32) { "JWT_SECRET must contain at least 32 UTF-8 bytes" }
            return AppConfig(
                host = System.getenv("APP_HOST")?.takeIf(String::isNotBlank) ?: "0.0.0.0",
                port = System.getenv("APP_PORT")?.toIntOrNull()?.coerceIn(1, 65535) ?: 8080,
                jdbcUrl = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://database:5432/latentjam",
                databaseUser = System.getenv("DATABASE_USER") ?: "latentjam",
                databasePassword = System.getenv("DATABASE_PASSWORD")?.takeIf(String::isNotEmpty)
                    ?: error("DATABASE_PASSWORD must be configured"),
                musicRoot = root,
                jwtSecret = secret,
                ownerBootstrapToken = System.getenv("OWNER_BOOTSTRAP_TOKEN")?.takeIf(String::isNotBlank),
                secureCookies = System.getenv("APP_ENV") == "production",
                indexBatchSize = System.getenv("ANALYSIS_BATCH_SIZE")?.toIntOrNull()?.coerceIn(1, 32) ?: 4,
                webRoot = Path.of(System.getenv("WEB_ROOT")?.takeIf(String::isNotBlank) ?: "/opt/latentjam/www").normalize().toAbsolutePath(),
                metadata = MetadataConfig.fromEnvironment(),
            )
        }
    }
}

internal data class MetadataConfig(
    val enabled: Boolean,
    val musicBrainzEnabled: Boolean,
    val musicBrainzUserAgent: String,
    val coverArtArchiveEnabled: Boolean,
    val wikidataEnabled: Boolean,
    val wikipediaEnabled: Boolean,
    val wikipediaLanguage: String,
    val wikimediaCommonsEnabled: Boolean,
    val wikimediaMaxResults: Int,
    val wikimediaMinImageWidth: Int,
    val wikimediaMaxDownloadBytes: Int,
    val audioDbEnabled: Boolean,
    val audioDbApiKey: String?,
    val lastFmEnabled: Boolean,
    val lastFmApiKey: String?,
    val fanartEnabled: Boolean,
    val fanartApiKey: String?,
    val acoustIdEnabled: Boolean,
    val acoustIdApiKey: String?,
    val acoustIdUserKey: String?,
    val workerConcurrency: Int,
    val cachePath: Path,
    val language: String,
    val autoEnrich: Boolean,
    val requestTimeoutSeconds: Long,
) {
    val musicBrainzConfigured: Boolean get() = MUSICBRAINZ_USER_AGENT.matches(musicBrainzUserAgent)
    val audioDbConfigured: Boolean get() = !audioDbApiKey.isNullOrBlank()
    val lastFmConfigured: Boolean get() = !lastFmApiKey.isNullOrBlank()
    val fanartConfigured: Boolean get() = !fanartApiKey.isNullOrBlank()
    val acoustIdConfigured: Boolean get() = !acoustIdApiKey.isNullOrBlank() && !acoustIdUserKey.isNullOrBlank()

    companion object {
        private fun bool(name: String, default: Boolean): Boolean = System.getenv(name)?.trim()?.lowercase() in setOf("1", "true", "yes", "on")
            || (System.getenv(name) == null && default)

        private val MUSICBRAINZ_USER_AGENT = Regex("^[A-Za-z0-9][A-Za-z0-9._/-]*/[A-Za-z0-9][A-Za-z0-9.+_-]* \\(https?://[^\\s)]+\\)$")

        private fun text(name: String): String? = System.getenv(name)?.trim()?.takeIf(String::isNotEmpty)

        fun fromEnvironment(): MetadataConfig {
            val timeout = System.getenv("METADATA_REQUEST_TIMEOUT_SECONDS")?.toLongOrNull()?.coerceIn(3, 60) ?: 15L
            return MetadataConfig(
                enabled = bool("METADATA_ENABLED", true),
                musicBrainzEnabled = bool("METADATA_MUSICBRAINZ_ENABLED", true),
                musicBrainzUserAgent = text("METADATA_MUSICBRAINZ_USER_AGENT")
                    ?: "LatentJamWeb/0.1.0 (https://github.com/Nikita-sud/latentjam)",
                coverArtArchiveEnabled = bool("METADATA_COVER_ART_ARCHIVE_ENABLED", true),
                wikidataEnabled = bool("METADATA_WIKIDATA_ENABLED", true),
                wikipediaEnabled = bool("METADATA_WIKIPEDIA_ENABLED", true),
                wikipediaLanguage = wikipediaLanguage(text("METADATA_WIKIPEDIA_LANGUAGE") ?: text("METADATA_LANGUAGE") ?: "en"),
                wikimediaCommonsEnabled = bool("METADATA_WIKIMEDIA_ENABLED", bool("METADATA_WIKIMEDIA_COMMONS_ENABLED", true)),
                wikimediaMaxResults = System.getenv("METADATA_WIKIMEDIA_MAX_RESULTS")?.toIntOrNull()?.coerceIn(1, 50) ?: 20,
                wikimediaMinImageWidth = System.getenv("METADATA_WIKIMEDIA_MIN_IMAGE_WIDTH")?.toIntOrNull()?.coerceIn(128, 4096) ?: 500,
                wikimediaMaxDownloadBytes = (System.getenv("METADATA_WIKIMEDIA_MAX_DOWNLOAD_SIZE_MB")?.toIntOrNull()?.coerceIn(1, 15) ?: 15) * 1024 * 1024,
                audioDbEnabled = bool("METADATA_AUDIODB_ENABLED", false),
                audioDbApiKey = text("METADATA_AUDIODB_API_KEY"),
                lastFmEnabled = bool("METADATA_LASTFM_ENABLED", false),
                lastFmApiKey = text("METADATA_LASTFM_API_KEY"),
                fanartEnabled = bool("METADATA_FANART_ENABLED", false),
                fanartApiKey = text("METADATA_FANART_API_KEY"),
                acoustIdEnabled = bool("METADATA_ACOUSTID_ENABLED", false),
                acoustIdApiKey = text("METADATA_ACOUSTID_API_KEY"),
                acoustIdUserKey = text("METADATA_ACOUSTID_USER_KEY"),
                workerConcurrency = System.getenv("METADATA_WORKER_CONCURRENCY")?.toIntOrNull()?.coerceIn(1, 2) ?: 1,
                cachePath = Path.of(text("METADATA_CACHE_PATH") ?: "/data/metadata/artwork").toAbsolutePath().normalize(),
                language = text("METADATA_LANGUAGE") ?: "pt-BR",
                autoEnrich = bool("METADATA_AUTO_ENRICH", true),
                requestTimeoutSeconds = timeout,
            )
        }

        private fun wikipediaLanguage(value: String): String {
            val language = value.trim().lowercase().substringBefore('-')
            require(language.matches(Regex("[a-z][a-z0-9]{1,11}"))) { "METADATA_WIKIPEDIA_LANGUAGE must be a Wikipedia language code, such as en or pt" }
            return language
        }
    }
}
