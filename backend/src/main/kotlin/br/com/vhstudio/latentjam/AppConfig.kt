/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import java.nio.file.Files
import java.nio.file.Path

internal data class AppConfig(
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
            )
        }
    }
}
