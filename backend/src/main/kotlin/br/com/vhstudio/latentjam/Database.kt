/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import javax.sql.DataSource

internal class Database(config: AppConfig) : AutoCloseable {
    val dataSource: HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = config.jdbcUrl
            username = config.databaseUser
            password = config.databasePassword
            maximumPoolSize = 6
            minimumIdle = 1
            connectionTimeout = 10_000
            validationTimeout = 5_000
            idleTimeout = 300_000
            maxLifetime = 1_500_000
            poolName = "latentjam-db"
        },
    )

    fun migrate() {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use {
                    it.execute("SELECT pg_advisory_xact_lock(73194517)")
                    it.execute("CREATE TABLE IF NOT EXISTS schema_migrations (version TEXT PRIMARY KEY, installed_at TIMESTAMPTZ NOT NULL DEFAULT now())")
                }
                val current = connection.prepareStatement("SELECT 1 FROM schema_migrations WHERE version = ?").use {
                    it.setString(1, "V1")
                    it.executeQuery().use { rows -> rows.next() }
                }
                if (!current) {
                    val migration = checkNotNull(javaClass.getResourceAsStream("/db/migration/V1__initial_schema.sql"))
                        .bufferedReader().use { it.readText() }
                    connection.createStatement().use { statement ->
                        migration.split(';').map(String::trim).filter(String::isNotEmpty).forEach(statement::execute)
                    }
                    connection.prepareStatement("INSERT INTO schema_migrations(version) VALUES (?)").use {
                        it.setString(1, "V1")
                        it.executeUpdate()
                    }
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    override fun close() = dataSource.close()
}
