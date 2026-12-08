/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam

import br.com.vhstudio.latentjam.music.HistoryRequest
import br.com.vhstudio.latentjam.music.IndexJobDto
import br.com.vhstudio.latentjam.music.PlaylistRequest
import br.com.vhstudio.latentjam.music.PlaylistUpdateRequest
import br.com.vhstudio.latentjam.music.PreferencesRequest
import br.com.vhstudio.latentjam.music.TrackRecord
import br.com.vhstudio.latentjam.music.TrackDto
import br.com.vhstudio.latentjam.recommendations.RecommendationFeedbackRequest
import br.com.vhstudio.latentjam.recommendations.RecommendationFeedbackDto
import br.com.vhstudio.latentjam.metadata.MetadataScanRequest
import br.com.vhstudio.latentjam.metadata.MetadataRefreshRequest
import br.com.vhstudio.latentjam.metadata.MetadataManualMatchRequest
import br.com.vhstudio.latentjam.metadata.MetadataQueueResponse
import br.com.vhstudio.latentjam.security.AuthException
import br.com.vhstudio.latentjam.security.ChangePasswordRequest
import br.com.vhstudio.latentjam.security.CreateMemberRequest as OwnerCreateMemberRequest
import br.com.vhstudio.latentjam.security.LoginRequest
import br.com.vhstudio.latentjam.security.Role
import br.com.vhstudio.latentjam.security.UserDto
import br.com.vhstudio.latentjam.security.UserSession
import io.github.nikitasud.latentjam.smart.ScoredTrack
import io.github.nikitasud.latentjam.smart.TrackId
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

@Serializable private data class ApiError(val error: String)
@Serializable private data class FavoriteRequest(val favorite: Boolean)
@Serializable private data class ActiveRequest(val active: Boolean)
@Serializable private data class QueueRequest(val seedTrackId: String, val length: Int = 20, val excludedTrackIds: List<String> = emptyList())
@Serializable private data class RecommendationDto(val track: TrackDto, val score: Float)
@Serializable private data class MemberCreatedResponse(val user: UserDto, val temporaryPassword: String)
@Serializable private data class TemporaryPasswordResponse(val temporaryPassword: String)
@Serializable private data class IndexResponse(val job: IndexJobDto, val warning: String? = null)

private val smartQueueMutex = Mutex()
private val transcodeSlots = Semaphore(1)

internal fun Route.latentJamRoutes(services: AppServices) {
    val loginLimiter = LoginRateLimiter()

    get("/health") {
        val healthy = runCatching {
            services.dataSource.connection.use { it.createStatement().use { statement -> statement.execute("SELECT 1") } }
        }.isSuccess
        if (healthy) call.respondText("ok") else call.respond(HttpStatusCode.ServiceUnavailable, ApiError("database unavailable"))
    }

    route("/api") {
        route("/auth") {
            post("/login") {
                val client = call.clientAddress()
                if (!loginLimiter.allow(client)) throw AuthException(429, "Too many sign-in attempts")
                val request = call.receive<LoginRequest>()
                val (session, tokens) = services.auth.login(request.username, request.password)
                call.setSessionCookies(tokens, services.config.secureCookies)
                call.respond(UserDto(session.userId.toString(), session.username, session.role.name, true, session.passwordChangeRequired))
            }
            post("/refresh") {
                call.requireCsrf()
                val refresh = call.request.cookies["lj_refresh"] ?: throw AuthException(401, "Session expired")
                val (_, tokens) = services.auth.refresh(refresh)
                call.setSessionCookies(tokens, services.config.secureCookies)
                call.respond(HttpStatusCode.NoContent)
            }
            post("/logout") {
                call.requireCsrf()
                val session = services.auth.authenticate(call.request.cookies["lj_access"])
                val refreshId = call.request.cookies["lj_refresh"]?.substringBefore('.')
                    ?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
                services.auth.logout(session?.sessionId ?: refreshId)
                call.clearSessionCookies(services.config.secureCookies)
                call.respond(HttpStatusCode.NoContent)
            }
            get("/me") {
                val session = call.authenticated(services, allowTemporary = true)
                call.respond(UserDto(session.userId.toString(), session.username, session.role.name, true, session.passwordChangeRequired))
            }
            post("/change-password") {
                val session = call.authenticated(services, allowTemporary = true)
                call.requireCsrf()
                val request = call.receive<ChangePasswordRequest>()
                services.auth.changePassword(session, request.currentPassword, request.newPassword)
                call.respond(HttpStatusCode.NoContent)
            }
        }

        get("/library/tracks") {
            val user = call.authenticated(services)
            val ids = call.request.queryParameters["ids"]?.split(',')
            val tracks = if (ids != null) services.catalog.byIds(ids) else services.catalog.search(
                call.request.queryParameters["q"],
                call.request.queryParameters["limit"]?.toIntOrNull() ?: 200,
                call.request.queryParameters["offset"]?.toIntOrNull() ?: 0,
            )
            val favorites = services.userMusic.favorites(user.userId)
            call.respond(services.trackDtos(tracks, favorites))
        }
        get("/library/artists") {
            call.authenticated(services)
            call.respond(services.catalog.artists(
                call.request.queryParameters["limit"]?.toIntOrNull(),
                call.request.queryParameters["offset"]?.toIntOrNull() ?: 0,
            ))
        }
        get("/library/albums") {
            call.authenticated(services)
            call.respond(services.catalog.albums(
                call.request.queryParameters["limit"]?.toIntOrNull(),
                call.request.queryParameters["offset"]?.toIntOrNull() ?: 0,
            ))
        }
        get("/library/artists/{name}") {
            val user = call.authenticated(services)
            val name = call.parameters["name"] ?: throw AuthException(400, "Artist name is required")
            val favorites = services.userMusic.favorites(user.userId)
            call.respond(services.trackDtos(services.catalog.tracksForArtist(name), favorites))
        }
        get("/library/albums/{name}") {
            val user = call.authenticated(services)
            val name = call.parameters["name"] ?: throw AuthException(400, "Album name is required")
            val artist = call.request.queryParameters["artist"]
            val favorites = services.userMusic.favorites(user.userId)
            call.respond(services.trackDtos(services.catalog.tracksForAlbum(name, artist), favorites))
        }
        get("/artists") {
            call.authenticated(services)
            call.respond(services.metadata.repository.artists(call.request.queryParameters["q"], call.pageSize(), call.pageOffset()))
        }
        get("/artists/{id}") {
            call.authenticated(services)
            call.respond(services.metadata.repository.artist(call.uuidParameter("id")) ?: throw AuthException(404, "Artist not found"))
        }
        get("/artists/{id}/albums") {
            call.authenticated(services)
            call.respond(services.metadata.repository.artistAlbums(call.uuidParameter("id"), call.pageSize(), call.pageOffset()))
        }
        get("/artists/{id}/tracks") {
            call.authenticated(services)
            call.respond(services.metadata.repository.artistTracks(call.uuidParameter("id"), call.pageSize(), call.pageOffset()))
        }
        get("/albums") {
            call.authenticated(services)
            val artistId = call.request.queryParameters["artistId"]?.let { value ->
                runCatching { java.util.UUID.fromString(value) }.getOrElse { throw AuthException(400, "Invalid artistId") }
            }
            call.respond(services.metadata.repository.albums(call.request.queryParameters["q"], artistId, call.pageSize(), call.pageOffset()))
        }
        get("/albums/{id}") {
            call.authenticated(services)
            call.respond(services.metadata.repository.album(call.uuidParameter("id")) ?: throw AuthException(404, "Album not found"))
        }
        get("/albums/{id}/tracks") {
            call.authenticated(services)
            val album = services.metadata.repository.album(call.uuidParameter("id")) ?: throw AuthException(404, "Album not found")
            call.respond(album.localTracks)
        }
        get("/tracks/{id}") {
            val user = call.authenticated(services)
            val track = services.metadata.repository.track(call.trackId()) ?: throw AuthException(404, "Track not found")
            call.respond(track.copy(favorite = track.id in services.userMusic.favorites(user.userId)))
        }
        get("/metadata/search") {
            call.authenticated(services)
            val query = call.request.queryParameters["q"]?.takeIf(String::isNotBlank) ?: throw AuthException(400, "Query is required")
            call.respond(services.metadata.repository.search(query, call.pageSize(), call.pageOffset()))
        }
        get("/artwork/{id}") {
            call.authenticated(services)
            val artworkId = call.uuidParameter("id")
            val etag = call.request.header(HttpHeaders.IfNoneMatch)
            val response = try {
                services.metadata.artworkBytes(artworkId)
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (failure !is IOException) throw failure
                call.response.headers.append(HttpHeaders.RetryAfter, "60")
                call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=30")
                call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Artwork temporarily unavailable"))
                return@get
            } ?: throw AuthException(404, "Artwork not available")
            val entityTag = "\"${response.etag}\""
            call.response.headers.append(HttpHeaders.ETag, entityTag)
            call.response.headers.append(HttpHeaders.CacheControl, if (response.storageAllowed) "private, max-age=86400" else "private, no-store")
            if (etag == entityTag || etag == "*") call.respond(HttpStatusCode.NotModified)
            else call.respondBytes(response.bytes, ContentType.parse(response.mimeType))
        }
        get("/favorites") {
            val user = call.authenticated(services)
            val tracks = services.catalog.favorites(user.userId, call.request.queryParameters["limit"]?.toIntOrNull() ?: 500, call.request.queryParameters["offset"]?.toIntOrNull() ?: 0)
            call.respond(services.trackDtos(tracks, tracks.mapTo(mutableSetOf()) { it.id }))
        }
        post("/tracks/{id}/favorite") {
            val user = call.memberMutation(services)
            val id = call.trackId()
            if (services.catalog.findTrack(id) == null) throw AuthException(404, "Track not found")
            services.userMusic.setFavorite(user.userId, id, call.receive<FavoriteRequest>().favorite)
            call.respond(HttpStatusCode.NoContent)
        }
        get("/history") {
            val user = call.authenticated(services)
            call.respond(services.userMusic.history(user.userId, call.request.queryParameters["limit"]?.toIntOrNull() ?: 100))
        }
        post("/history") {
            val user = call.memberMutation(services)
            val event = call.receive<HistoryRequest>()
            if (services.catalog.findTrack(event.trackId) == null) throw AuthException(404, "Track not found")
            services.userMusic.recordPlay(user.userId, event)
            call.respond(HttpStatusCode.Accepted)
        }
        get("/playlists") {
            val user = call.authenticated(services)
            call.respond(services.playlistsWithArtwork(user.userId))
        }
        post("/playlists") {
            val user = call.memberMutation(services)
            val id = services.userMusic.createPlaylist(user.userId, call.receive<PlaylistRequest>(), services.catalog)
            call.respond(HttpStatusCode.Created, services.playlistsWithArtwork(user.userId).first { it.id == id.toString() })
        }
        put("/playlists/{id}") {
            val user = call.memberMutation(services)
            val id = call.uuidParameter("id")
            services.userMusic.updatePlaylist(user.userId, id, call.receive<PlaylistUpdateRequest>(), services.catalog)
            call.respond(services.playlistsWithArtwork(user.userId).first { it.id == id.toString() })
        }
        delete("/playlists/{id}") {
            val user = call.memberMutation(services)
            services.userMusic.deletePlaylist(user.userId, call.uuidParameter("id"))
            call.respond(HttpStatusCode.NoContent)
        }
        get("/preferences") {
            val user = call.authenticated(services)
            call.respond(services.userMusic.preferences(user.userId))
        }
        put("/preferences") {
            val user = call.memberMutation(services)
            services.userMusic.savePreferences(user.userId, call.receive<PreferencesRequest>())
            call.respond(services.userMusic.preferences(user.userId))
        }

        get("/home") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.home(user.userId))
        }

        get("/recommendations/tracks") {
            call.privateNoStore()
            val user = call.authenticated(services)
            val seed = call.request.queryParameters["trackId"]?.also {
                if (!it.matches(Regex("[a-f0-9]{64}"))) throw AuthException(400, "Invalid trackId")
                if (services.catalog.findTrack(it) == null) throw AuthException(404, "Track not found")
            }
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.takeIf { it in 1..100 } ?: 30
            call.respond(services.recommendations.recommendedTracks(user.userId, seed, limit))
        }
        get("/recommendations/artists") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.sectionItems(user.userId, "RECOMMENDED_ARTISTS"))
        }
        get("/recommendations/albums") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.sectionItems(user.userId, "RECOMMENDED_ALBUMS"))
        }
        get("/recommendations/mixes") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.sectionItems(user.userId, "SMART_MIXES"))
        }
        get("/recommendations/mixes/{id}") {
            call.privateNoStore()
            val user = call.authenticated(services)
            val id = call.uuidParameter("id")
            call.respond(services.recommendations.mix(user.userId, id) ?: throw AuthException(404, "Recommendation mix not found"))
        }
        get("/recommendations/weekly") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.sectionItems(user.userId, "WEEKLY_DISCOVERY"))
        }
        get("/recommendations/rediscover") {
            call.privateNoStore()
            val user = call.authenticated(services)
            call.respond(services.recommendations.sectionItems(user.userId, "REDISCOVER"))
        }
        post("/recommendations/refresh") {
            val user = call.memberMutation(services)
            call.respond(HttpStatusCode.Accepted, services.recommendations.refresh(user.userId))
        }
        post("/recommendations/feedback") {
            val user = call.memberMutation(services)
            val request = call.receive<RecommendationFeedbackRequest>()
            if (!request.trackId.matches(Regex("[a-f0-9]{64}"))) throw AuthException(400, "Invalid trackId")
            if (services.catalog.findTrack(request.trackId) == null) throw AuthException(404, "Track not found")
            if (request.feedback !in setOf("LIKE", "NOT_INTERESTED")) throw AuthException(400, "Invalid feedback")
            services.recommendations.saveFeedback(user.userId, request.trackId, request.feedback)
            call.respond(HttpStatusCode.Accepted, RecommendationFeedbackDto(request.trackId, request.feedback))
        }
        delete("/recommendations/feedback/{trackId}") {
            val user = call.memberMutation(services)
            val trackId = call.parameters["trackId"]?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                ?: throw AuthException(400, "Invalid trackId")
            services.recommendations.saveFeedback(user.userId, trackId, null)
            call.respond(HttpStatusCode.NoContent)
        }
        post("/recommendations/mixes/{id}/save") {
            val user = call.memberMutation(services)
            val mix = services.recommendations.saveMix(user.userId, call.uuidParameter("id"))
                ?: throw AuthException(404, "Recommendation mix not found")
            val playlistId = services.userMusic.createUniquePlaylist(user.userId, mix.first, mix.second, services.catalog)
            call.respond(HttpStatusCode.Created, services.playlistsWithArtwork(user.userId).first { it.id == playlistId.toString() })
        }

        get("/tracks/{id}/similar") {
            val user = call.authenticated(services)
            services.ensureEngine()
            val id = call.trackId()
            if (services.catalog.findTrack(id) == null) throw AuthException(404, "Track not found")
            val favorites = services.userMusic.favorites(user.userId)
            val library = services.catalog.allAvailable().associateBy { it.id }
            val hits: List<ScoredTrack> = services.engine.audioNeighbours(TrackId(id), 40)
            val matched = hits.mapNotNull { hit -> library[hit.trackId.value]?.let { it to hit.score } }
            val dtoById = services.trackDtos(matched.map { it.first }, favorites).associateBy { it.id }
            call.respond(matched.mapNotNull { (track, score) -> dtoById[track.id]?.let { RecommendationDto(it, score) } })
        }
        post("/smart/queue") {
            val user = call.memberMutation(services)
            services.ensureEngine()
            val request = call.receive<QueueRequest>()
            if (request.length !in 1..50 || request.excludedTrackIds.size > 500) throw AuthException(400, "Invalid queue length or exclusion list")
            val seed = services.catalog.findTrack(request.seedTrackId) ?: throw AuthException(404, "Track not found")
            val available = services.catalog.allAvailable()
            val excluded = request.excludedTrackIds.toSet() + seed.id
            val library = available.filter { it.id !in excluded }
            val descriptors = library.map { it.descriptor(services.config.musicRoot) }
            val seedDescriptor = seed.descriptor(services.config.musicRoot)
            val smartInputs = services.userMusic.smartInputs(user.userId, available)
            val ids = smartQueueMutex.withLock {
                services.engine.forgetWalks()
                try {
                    services.engine.continueSmartQueue(
                        seedDescriptor, descriptors, request.length, smartInputs.history, smartInputs.playlists, emptyList(),
                        smartInputs.personal,
                    )
                } finally {
                    services.engine.forgetWalks()
                }
            }
            val byId = available.associateBy { it.id }
            val favorites = services.userMusic.favorites(user.userId)
            call.respond(services.trackDtos(ids.mapNotNull { byId[it.value] }, favorites))
        }

        get("/tracks/{id}/audio") { streamAudio(call, services, transcode = false) }
        get("/tracks/{id}/transcode") { streamAudio(call, services, transcode = true) }
        get("/tracks/{id}/cover") { streamCover(call, services) }

        route("/admin") {
            get("/members") {
                call.owner(services)
                call.respond(services.auth.listMembers())
            }
            post("/members") {
                val owner = call.ownerMutation(services)
                val request = call.receive<OwnerCreateMemberRequest>()
                val (user, temporary) = services.auth.createMember(request.username, owner)
                call.respond(HttpStatusCode.Created, MemberCreatedResponse(user, temporary))
            }
            post("/members/{username}/reset-password") {
                val owner = call.ownerMutation(services)
                val username = call.parameters["username"] ?: throw AuthException(400, "Username required")
                val password = services.auth.resetMemberPassword(username, owner)
                call.respond(TemporaryPasswordResponse(password))
            }
            patch("/members/{username}/active") {
                val owner = call.ownerMutation(services)
                val username = call.parameters["username"] ?: throw AuthException(400, "Username required")
                services.auth.setActive(username, call.receive<ActiveRequest>().active, owner)
                call.respond(HttpStatusCode.NoContent)
            }
            get("/index") {
                call.owner(services)
                call.respond(services.indexJobs.latestOrIdle())
            }
            post("/index") {
                val owner = call.ownerMutation(services)
                val refreshMetadata = when (call.request.queryParameters["refreshMetadata"]) {
                    null, "false" -> false
                    "true" -> true
                    else -> throw AuthException(400, "refreshMetadata must be true or false")
                }
                val warning = if (refreshMetadata && !services.config.metadata.enabled) {
                    "Metadados não serão carregados, configure-os caso precise."
                } else null
                call.respond(
                    HttpStatusCode.Accepted,
                    IndexResponse(services.indexJobs.start(owner.userId, refreshMetadata), warning),
                )
            }
            post("/index/pause") {
                call.ownerMutation(services)
                val job = services.indexJobs.requestPause() ?: throw AuthException(404, "No active analysis job")
                call.respond(job)
            }
            route("/metadata") {
                get("/status") {
                    call.owner(services)
                    call.respond(services.metadata.repository.metadataStatus())
                }
                get("/providers") {
                    call.owner(services)
                    call.respond(services.metadata.providerStatuses())
                }
                get("/unmatched") {
                    call.owner(services)
                    call.respond(services.metadata.repository.unmatchedTracks(call.pageSize(), call.pageOffset()))
                }
                get("/matches/{entityId}") {
                    call.owner(services)
                    val entityId = call.parameters["entityId"]?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
                        ?: throw AuthException(400, "Invalid track ID")
                    call.respond(services.metadata.repository.candidates(entityId, call.pageSize(), call.pageOffset()))
                }
                get("/duplicates") {
                    call.owner(services)
                    call.respond(services.metadata.repository.duplicateGroups(call.pageSize()))
                }
                post("/artwork/{id}/select") {
                    call.ownerMutation(services)
                    val artwork = services.metadata.repository.selectArtwork(call.uuidParameter("id"))
                        ?: throw AuthException(404, "Artwork not found")
                    call.respond(artwork)
                }
                post("/scan") {
                    call.ownerMutation(services)
                    val request = call.receive<MetadataScanRequest>()
                    if (!services.config.metadata.enabled) throw AuthException(503, "Metadata service is disabled")
                    val queued = services.metadata.repository.enqueue("ENRICH_TRACK", request.limit ?: 500)
                    call.respond(HttpStatusCode.Accepted, MetadataQueueResponse(queued, services.metadata.repository.metadataStatus()))
                }
                post("/refresh") {
                    call.ownerMutation(services)
                    val request = call.receive<MetadataRefreshRequest>()
                    if (!services.config.metadata.enabled) throw AuthException(503, "Metadata service is disabled")
                    val queued = if (request.trackIds.isNotEmpty()) services.metadata.repository.enqueueTrackIds(request.trackIds)
                        else services.metadata.repository.enqueue("REFRESH_TRACK", request.limit ?: 100)
                    call.respond(HttpStatusCode.Accepted, MetadataQueueResponse(queued, services.metadata.repository.metadataStatus()))
                }
                post("/match") {
                    call.ownerMutation(services)
                    val request = call.receive<MetadataManualMatchRequest>()
                    val id = runCatching { java.util.UUID.fromString(request.candidateId) }.getOrElse { throw AuthException(400, "Invalid candidate ID") }
                    val candidate = services.metadata.repository.candidateById(id) ?: throw AuthException(404, "Candidate not found")
                    if (!services.metadata.repository.confirmCandidate(id, candidate.trackId)) throw AuthException(409, "Candidate is no longer pending")
                    call.respond(HttpStatusCode.Accepted, services.metadata.repository.metadataStatus())
                }
                post("/pause") {
                    call.ownerMutation(services)
                    services.metadata.repository.setPaused(true)
                    call.respond(services.metadata.repository.metadataStatus())
                }
                post("/resume") {
                    call.ownerMutation(services)
                    services.metadata.repository.setPaused(false)
                    call.respond(services.metadata.repository.metadataStatus())
                }
            }
        }
    }

    get("/") { serveFrontend(call, services.config.webRoot, "") }
    get("/{path...}") {
        val segments = call.parameters.getAll("path").orEmpty()
        serveFrontend(call, services.config.webRoot, segments.joinToString("/"))
    }
}

private fun AppServices.trackDtos(tracks: List<TrackRecord>, favorites: Set<String>): List<TrackDto> =
    decorateTrackDtos(tracks.map { it.dto(it.id in favorites) })

private fun AppServices.decorateTrackDtos(tracks: List<TrackDto>): List<TrackDto> {
    val missingCovers = tracks.filter { it.coverUrl == null }.map { it.id }
    if (missingCovers.isEmpty()) return tracks
    val albumCovers = metadata.repository.coverArtworkUrls(missingCovers)
    return tracks.map { track ->
        if (track.coverUrl == null) track.copy(coverUrl = albumCovers[track.id]) else track
    }
}

private fun AppServices.playlistsWithArtwork(userId: java.util.UUID) =
    userMusic.playlists(userId, catalog).map { playlist ->
        playlist.copy(tracks = decorateTrackDtos(playlist.tracks))
    }

private fun ApplicationCall.pageSize(): Int = request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
private fun ApplicationCall.pageOffset(): Int = request.queryParameters["offset"]?.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 0

private fun ApplicationCall.privateNoStore() {
    response.headers.append(HttpHeaders.CacheControl, "private, no-store")
}

private suspend fun ApplicationCall.authenticated(services: AppServices, allowTemporary: Boolean = false): UserSession {
    val user = services.auth.authenticate(request.cookies["lj_access"]) ?: throw AuthException(401, "Authentication required")
    if (!allowTemporary && user.passwordChangeRequired) throw AuthException(403, "Change your temporary password first")
    return user
}

private suspend fun ApplicationCall.memberMutation(services: AppServices): UserSession {
    requireCsrf()
    val user = authenticated(services)
    return user
}

private suspend fun ApplicationCall.owner(services: AppServices): UserSession {
    val user = authenticated(services)
    if (user.role != Role.OWNER) throw AuthException(403, "Owner access required")
    return user
}

private suspend fun ApplicationCall.ownerMutation(services: AppServices): UserSession {
    requireCsrf()
    return owner(services)
}

private fun ApplicationCall.requireCsrf() {
    val cookie = request.cookies["lj_csrf"]?.toByteArray() ?: throw AuthException(403, "CSRF validation failed")
    val header = request.header("X-CSRF-Token")?.toByteArray() ?: throw AuthException(403, "CSRF validation failed")
    if (!MessageDigest.isEqual(cookie, header)) throw AuthException(403, "CSRF validation failed")
}

private fun ApplicationCall.setSessionCookies(tokens: br.com.vhstudio.latentjam.security.IssuedTokens, secure: Boolean) {
    val securePart = if (secure) "; Secure" else ""
    response.headers.append(HttpHeaders.SetCookie, "lj_access=${tokens.access}; Path=/api; Max-Age=900; HttpOnly; SameSite=Strict$securePart")
    response.headers.append(HttpHeaders.SetCookie, "lj_refresh=${tokens.refresh}; Path=/api/auth; Max-Age=2592000; HttpOnly; SameSite=Strict$securePart")
    response.headers.append(HttpHeaders.SetCookie, "lj_csrf=${tokens.csrf}; Path=/; Max-Age=2592000; SameSite=Strict$securePart")
    response.headers.append(HttpHeaders.CacheControl, "no-store")
}

private fun ApplicationCall.clearSessionCookies(secure: Boolean) {
    val securePart = if (secure) "; Secure" else ""
    response.headers.append(HttpHeaders.SetCookie, "lj_access=; Path=/api; Max-Age=0; HttpOnly; SameSite=Strict$securePart")
    response.headers.append(HttpHeaders.SetCookie, "lj_refresh=; Path=/api/auth; Max-Age=0; HttpOnly; SameSite=Strict$securePart")
    response.headers.append(HttpHeaders.SetCookie, "lj_csrf=; Path=/; Max-Age=0; SameSite=Strict$securePart")
}

private fun ApplicationCall.clientAddress(): String {
    val forwarded = request.header("X-Forwarded-For")?.split(',')?.lastOrNull()?.trim()
    return forwarded?.takeIf(String::isNotEmpty) ?: request.local.remoteHost
}

private fun ApplicationCall.trackId(): String {
    val id = parameters["id"] ?: throw AuthException(400, "Track id required")
    if (!id.matches(Regex("[a-f0-9]{64}"))) throw AuthException(400, "Invalid track id")
    return id
}

private fun ApplicationCall.uuidParameter(name: String): java.util.UUID = parameters[name]?.let {
    runCatching { java.util.UUID.fromString(it) }.getOrNull()
} ?: throw AuthException(400, "Invalid identifier")

private class LoginRateLimiter(
    private val limit: Int = 8,
    private val windowMs: Long = 15 * 60 * 1000L,
) {
    private val attempts = LinkedHashMap<String, ArrayDeque<Long>>(16, 0.75f, true)

    @Synchronized
    fun allow(address: String): Boolean {
        val now = System.currentTimeMillis()
        val key = address.take(128)
        val queue = attempts.getOrPut(key) { ArrayDeque() }
        while (queue.isNotEmpty() && queue.first() < now - windowMs) queue.removeFirst()
        if (queue.size >= limit) return false
        queue.addLast(now)
        if (attempts.size > 4096) {
            val iterator = attempts.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                while (entry.value.isNotEmpty() && entry.value.first() < now - windowMs) entry.value.removeFirst()
                if (entry.value.isEmpty()) iterator.remove()
            }
            while (attempts.size > 4096) {
                val oldest = attempts.entries.iterator()
                if (oldest.hasNext()) { oldest.next(); oldest.remove() }
            }
        }
        return true
    }
}

internal data class ByteRange(val start: Long, val end: Long) {
    val length get() = end - start + 1
}

internal fun parseRange(header: String?, size: Long): ByteRange? {
    if (header == null) return null
    if (size <= 0 || !header.startsWith("bytes=") || header.contains(',')) throw RangeNotSatisfiableException(size)
    val value = header.removePrefix("bytes=").trim()
    if ('-' !in value) throw RangeNotSatisfiableException(size)
    val left = value.substringBefore('-', missingDelimiterValue = "")
    val right = value.substringAfter('-', missingDelimiterValue = "")
    val range = if (left.isEmpty()) {
        val suffix = right.toLongOrNull()?.takeIf { it > 0 } ?: throw RangeNotSatisfiableException(size)
        ByteRange((size - suffix).coerceAtLeast(0), size - 1)
    } else {
        val start = left.toLongOrNull()?.takeIf { it >= 0 } ?: throw RangeNotSatisfiableException(size)
        val end = right.toLongOrNull()?.takeIf { it >= start } ?: if (right.isEmpty()) size - 1 else throw RangeNotSatisfiableException(size)
        if (start >= size) throw RangeNotSatisfiableException(size)
        ByteRange(start, minOf(end, size - 1))
    }
    return range
}

internal class RangeNotSatisfiableException(val totalSize: Long) : RuntimeException("Invalid byte range")

private suspend fun streamAudio(call: ApplicationCall, services: AppServices, transcode: Boolean) {
    call.authenticated(services)
    val id = call.trackId()
    val track = services.catalog.findTrack(id) ?: throw AuthException(404, "Track not found")
    val path = runCatching { services.scanner.securePath(track) }.getOrElse { throw AuthException(404, "Audio file is unavailable") }
    if (transcode) return streamTranscoded(call, path, track.durationMs)
    val size = Files.size(path)
    val modified = Files.getLastModifiedTime(path).toMillis()
    val etag = "\"$size-$modified\""
    call.response.headers.append(HttpHeaders.AcceptRanges, "bytes")
    call.response.headers.append(HttpHeaders.ETag, etag)
    call.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
    call.response.headers.append(HttpHeaders.Vary, "Cookie")
    if (call.request.header(HttpHeaders.IfNoneMatch) == etag && call.request.header(HttpHeaders.Range) == null) {
        call.respond(HttpStatusCode.NotModified)
        return
    }
    val range = parseRange(call.request.header(HttpHeaders.Range), size)
    val status = if (range == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
    val start = range?.start ?: 0L
    val length = range?.length ?: size
    call.response.headers.append(HttpHeaders.ContentLength, length.toString())
    if (range != null) call.response.headers.append(HttpHeaders.ContentRange, "bytes ${range.start}-${range.end}/$size")
    call.respondOutputStream(ContentType.parse(track.mimeType), status) {
        FileChannel.open(path, StandardOpenOption.READ).use { channel ->
            val buffer = ByteBuffer.allocate(64 * 1024)
            var position = start
            var remaining = length
            while (remaining > 0) {
                buffer.clear()
                buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                val read = channel.read(buffer, position)
                if (read < 0) break
                if (read == 0) continue
                write(buffer.array(), 0, read)
                position += read
                remaining -= read
            }
        }
    }
}

private suspend fun streamTranscoded(call: ApplicationCall, path: Path, durationMs: Long?) {
    val from = call.request.queryParameters["from"]?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: 0.0
    if (from < 0 || (durationMs != null && from > durationMs / 1000.0)) throw AuthException(400, "Invalid seek position")
    if (!transcodeSlots.tryAcquire()) throw AuthException(503, "Audio conversion is busy")
    val process = try {
        ProcessBuilder(
            System.getenv("FFMPEG_BIN")?.takeIf(String::isNotBlank) ?: "ffmpeg",
            "-nostdin", "-v", "error", "-threads", "1", "-filter_threads", "1", "-ss", from.toString(), "-i", path.toString(), "-threads", "1", "-vn", "-codec:a", "libmp3lame",
            "-q:a", "3", "-write_xing", "1", "-f", "mp3", "pipe:1",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (failure: Throwable) {
        transcodeSlots.release()
        throw AuthException(415, "This audio format could not be converted")
    }
    call.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
    call.response.headers.append("X-Source-Offset", from.toString())
    call.response.headers.append(HttpHeaders.Vary, "Cookie")
    try {
        call.respondOutputStream(ContentType.Audio.MPEG) {
            process.inputStream.use { input -> input.copyTo(this, 64 * 1024) }
            if (!process.waitFor(6, TimeUnit.HOURS) || process.exitValue() != 0) throw IOException("Audio conversion failed")
        }
    } finally {
        if (process.isAlive) process.destroyForcibly()
        transcodeSlots.release()
    }
}

private suspend fun streamCover(call: ApplicationCall, services: AppServices) {
    call.authenticated(services)
    val id = call.trackId()
    val track = services.catalog.findTrack(id) ?: throw AuthException(404, "Track not found")
    if (!track.coverAvailable) throw AuthException(404, "Cover art not found")
    val path = runCatching { services.scanner.securePath(track) }.getOrElse { throw AuthException(404, "Audio file is unavailable") }
    val temporary = Files.createTempFile("latentjam-cover-", ".jpg")
    val process = try {
        ProcessBuilder(
            System.getenv("FFMPEG_BIN")?.takeIf(String::isNotBlank) ?: "ffmpeg", "-nostdin", "-y", "-v", "error", "-threads", "1", "-filter_threads", "1", "-i", path.toString(),
            "-threads", "1", "-map", "0:v:0", "-frames:v", "1", "-q:v", "4", "-f", "image2", temporary.toString(),
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (failure: Throwable) {
        Files.deleteIfExists(temporary)
        throw AuthException(404, "Cover art not found")
    }
    try {
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw AuthException(404, "Cover art is unavailable")
        }
        if (process.exitValue() != 0 || Files.size(temporary) !in 1..8_388_608) throw AuthException(404, "Cover art not found")
        call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=3600")
        call.response.headers.append(HttpHeaders.Vary, "Cookie")
        call.respondBytes(Files.readAllBytes(temporary), ContentType.Image.JPEG)
    } finally {
        if (process.isAlive) process.destroyForcibly()
        Files.deleteIfExists(temporary)
    }
}

private suspend fun serveFrontend(call: ApplicationCall, webRoot: Path, requestedPath: String) {
    if (requestedPath == "api" || requestedPath.startsWith("api/")) {
        call.respond(HttpStatusCode.NotFound, ApiError("not found"))
        return
    }
    val root = webRoot.toAbsolutePath().normalize()
    val candidate = root.resolve(requestedPath).normalize()
    if (!candidate.startsWith(root)) throw AuthException(404, "Not found")
    val target = when {
        Files.isRegularFile(candidate) -> candidate
        requestedPath.substringAfterLast('/', requestedPath).contains('.') -> null
        else -> root.resolve("index.html").takeIf(Files::isRegularFile)
    } ?: run {
        call.respond(HttpStatusCode.NotFound, ApiError("not found"))
        return
    }
    val mime = when (target.fileName.toString().substringAfterLast('.', "").lowercase()) {
        "html" -> ContentType.Text.Html
        "js" -> ContentType.Application.JavaScript
        "css" -> ContentType.Text.CSS
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "ico" -> ContentType.Image.XIcon
        "woff2" -> ContentType.parse("font/woff2")
        else -> ContentType.Application.OctetStream
    }
    call.response.headers.append(HttpHeaders.CacheControl, "no-cache")
    call.respondBytes(Files.readAllBytes(target), mime)
}
