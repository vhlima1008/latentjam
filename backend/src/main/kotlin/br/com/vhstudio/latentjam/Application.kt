/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import br.com.vhstudio.latentjam.security.AuthException
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class ErrorBody(val error: String)

fun main(args: Array<String>) {
    val config = AppConfig.fromEnvironment()
    if (args.firstOrNull() == "provision-owner") {
        provisionOwner(config)
        return
    }
    require(args.isEmpty()) { "Unknown command" }
    embeddedServer(CIO, host = config.host, port = config.port) { latentJamModule(config) }.start(wait = true)
}

private fun provisionOwner(config: AppConfig) {
    require(config.ownerBootstrapToken != null) { "OWNER_BOOTSTRAP_TOKEN is required for provisioning" }
    val console = System.console() ?: error("Owner provisioning requires an interactive terminal")
    val username = console.readLine("Owner username: ")
    val passwordChars = console.readPassword("Owner password (at least 12 characters): ")
    val password = String(passwordChars)
    passwordChars.fill('\u0000')
    val database = Database(config)
    val owner = try {
        database.migrate()
        br.com.vhstudio.latentjam.security.AuthService(config, database.dataSource)
            .bootstrap(username, password, config.ownerBootstrapToken)
    } finally {
        database.close()
    }
    println("Owner '${owner.username}' provisioned. Remove OWNER_BOOTSTRAP_TOKEN from the environment now.")
}

internal fun Application.latentJamModule(config: AppConfig) {
    val services = AppServices(config)
    install(ContentNegotiation) {
        json(Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        })
    }
    install(StatusPages) {
        exception<AuthException> { call, cause ->
            call.respond(HttpStatusCode.fromValue(cause.status), ErrorBody(cause.message))
        }
        exception<RangeNotSatisfiableException> { call, cause ->
            call.response.headers.append(io.ktor.http.HttpHeaders.ContentRange, "bytes */${cause.totalSize}")
            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, ErrorBody("Invalid byte range"))
        }
        exception<NoSuchElementException> { call, _ ->
            call.respond(HttpStatusCode.NotFound, ErrorBody("Not found"))
        }
        exception<IllegalArgumentException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorBody("Invalid request"))
        }
        exception<IllegalStateException> { call, cause ->
            if (cause.message?.contains("already running", true) == true) {
                call.respond(HttpStatusCode.Conflict, ErrorBody("An analysis job is already running"))
            } else {
                System.err.println("LatentJam request failed: ${cause::class.simpleName}")
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorBody("Service temporarily unavailable"))
            }
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            System.err.println("LatentJam request failed: ${cause::class.simpleName}")
            if (!call.response.isCommitted) call.respond(HttpStatusCode.InternalServerError, ErrorBody("Internal server error"))
        }
    }
    routing { latentJamRoutes(services) }
    environment.monitor.subscribe(ApplicationStopped) { services.close() }
}
