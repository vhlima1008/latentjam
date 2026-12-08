/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import java.nio.file.Path

/** Initializes the opt-in PostgreSQL integration database before test fixtures access its tables. */
internal object PostgresTestSchema {
    fun migrateIfConfigured() {
        val jdbcUrl = System.getenv("LATENTJAM_TEST_DATABASE_URL")?.takeIf(String::isNotBlank) ?: return
        val config = AppConfig(
            host = "127.0.0.1",
            port = 0,
            jdbcUrl = jdbcUrl,
            databaseUser = System.getenv("LATENTJAM_TEST_DATABASE_USER") ?: "postgres",
            databasePassword = System.getenv("LATENTJAM_TEST_DATABASE_PASSWORD") ?: "postgres",
            musicRoot = Path.of(System.getProperty("java.io.tmpdir")),
            jwtSecret = ByteArray(32) { 7 },
            ownerBootstrapToken = null,
            secureCookies = false,
            indexBatchSize = 1,
            webRoot = Path.of(System.getProperty("java.io.tmpdir")),
            metadata = MetadataConfig(
                enabled = false,
                musicBrainzEnabled = false,
                musicBrainzUserAgent = "LatentJamWebTest/1.0 (https://example.org/latentjam)",
                coverArtArchiveEnabled = false,
                wikidataEnabled = false,
                wikipediaEnabled = false,
                wikipediaLanguage = "en",
                wikimediaCommonsEnabled = false,
                wikimediaMaxResults = 1,
                wikimediaMinImageWidth = 1,
                wikimediaMaxDownloadBytes = 1024,
                audioDbEnabled = false,
                audioDbApiKey = null,
                lastFmEnabled = false,
                lastFmApiKey = null,
                fanartEnabled = false,
                fanartApiKey = null,
                acoustIdEnabled = false,
                acoustIdApiKey = null,
                acoustIdUserKey = null,
                workerConcurrency = 1,
                cachePath = Path.of(System.getProperty("java.io.tmpdir")),
                language = "en",
                autoEnrich = false,
                requestTimeoutSeconds = 5,
            ),
        )
        Database(config).use { it.migrate() }
    }
}
