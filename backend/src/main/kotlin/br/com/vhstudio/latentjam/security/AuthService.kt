/*
 * Copyright (c) 2026 LatentJam Project
 * SPDX-License-Identifier: Apache-2.0
 */
package br.com.vhstudio.latentjam.security

import br.com.vhstudio.latentjam.AppConfig
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.sql.DataSource

internal enum class Role { OWNER, MEMBER }

internal data class UserSession(
    val userId: UUID,
    val sessionId: UUID,
    val username: String,
    val role: Role,
    val passwordChangeRequired: Boolean,
)

@Serializable
internal data class UserDto(
    val id: String,
    val username: String,
    val role: String,
    val active: Boolean,
    val passwordChangeRequired: Boolean,
)

@Serializable
internal data class LoginRequest(val username: String, val password: String)

@Serializable
internal data class ChangePasswordRequest(val currentPassword: String, val newPassword: String)

@Serializable
internal data class CreateMemberRequest(val username: String)

@Serializable
internal data class ResetPasswordRequest(val username: String)

internal data class IssuedTokens(val access: String, val refresh: String, val csrf: String)

internal class AuthService(
    private val config: AppConfig,
    private val dataSource: DataSource,
) {
    private val random = SecureRandom()

    fun hasOwner(): Boolean = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT EXISTS(SELECT 1 FROM users WHERE role = 'OWNER')").use { statement ->
            statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
        }
    }

    fun bootstrap(ownerName: String, password: String, providedToken: String): UserDto {
        val expected = config.ownerBootstrapToken ?: throw AuthException(403, "Owner provisioning is disabled")
        if (!constantTime(expected.toByteArray(), providedToken.toByteArray())) throw AuthException(403, "Forbidden")
        val username = normalizeUsername(ownerName)
        validatePassword(password)
        return dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(73194518)") }
                val exists = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT EXISTS(SELECT 1 FROM users)").use { rows -> rows.next() && rows.getBoolean(1) }
                }
                if (exists) throw AuthException(409, "Owner already provisioned")
                val id = UUID.randomUUID()
                connection.prepareStatement("INSERT INTO users(id, username, password_hash, role) VALUES (?, ?, ?, 'OWNER')").use {
                    it.setObject(1, id)
                    it.setString(2, username)
                    it.setString(3, PasswordHash.create(password))
                    it.executeUpdate()
                }
                connection.prepareStatement("INSERT INTO user_preferences(user_id) VALUES (?)").use {
                    it.setObject(1, id)
                    it.executeUpdate()
                }
                connection.commit()
                UserDto(id.toString(), username, Role.OWNER.name, true, false)
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                if (failure is AuthException) throw failure
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    fun login(usernameInput: String, password: String): Pair<UserSession, IssuedTokens> {
        val username = runCatching { normalizeUsername(usernameInput) }.getOrNull() ?: ""
        return dataSource.connection.use { connection ->
            val user = connection.prepareStatement(
                "SELECT id, username, password_hash, role, active, password_change_required FROM users WHERE username = ?",
            ).use { statement ->
                statement.setString(1, username)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) null else LoginUser(
                        rows.getObject(1, UUID::class.java), rows.getString(2), rows.getString(3), Role.valueOf(rows.getString(4)),
                        rows.getBoolean(5), rows.getBoolean(6),
                    )
                }
            }
            val passwordMatches = PasswordHash.verify(password, user?.passwordHash ?: PasswordHash.DUMMY_HASH)
            if (user == null || !user.active || !passwordMatches) {
                throw AuthException(401, "Invalid username or password")
            }
            val sessionId = UUID.randomUUID()
            val refresh = opaqueRefresh(sessionId)
            connection.prepareStatement(
                "INSERT INTO auth_sessions(id, user_id, refresh_hash, expires_at) VALUES (?, ?, ?, now() + interval '30 days')",
            ).use {
                it.setObject(1, sessionId)
                it.setObject(2, user.id)
                it.setBytes(3, sha256(refresh.toByteArray()))
                it.executeUpdate()
            }
            val session = UserSession(user.id, sessionId, user.username, user.role, user.passwordChangeRequired)
            session to issue(session, refresh)
        }
    }

    fun authenticate(access: String?): UserSession? {
        val claims = access?.let { Jwt(config.jwtSecret).verify(it) } ?: return null
        val (userId, sessionId) = claims ?: return null
        return dataSource.connection.use { connection ->
            connection.prepareStatement(
                """SELECT u.id, u.username, u.role, u.password_change_required
                   FROM users u JOIN auth_sessions s ON s.user_id = u.id
                   WHERE u.id = ? AND s.id = ? AND u.active AND s.revoked_at IS NULL AND s.expires_at > now()""",
            ).use { statement ->
                statement.setObject(1, userId)
                statement.setObject(2, sessionId)
                statement.executeQuery().use { rows ->
                    if (!rows.next()) null else UserSession(
                        rows.getObject(1, UUID::class.java), sessionId, rows.getString(2),
                        Role.valueOf(rows.getString(3)), rows.getBoolean(4),
                    )
                }
            }
        }
    }

    fun refresh(raw: String): Pair<UserSession, IssuedTokens> {
        val parts = raw.split('.', limit = 2)
        val sessionId = runCatching { UUID.fromString(parts[0]) }.getOrNull() ?: throw AuthException(401, "Session expired")
        if (parts.size != 2 || parts[1].length < 32) throw AuthException(401, "Session expired")
        return dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val user = connection.prepareStatement(
                    """SELECT u.id, u.username, u.role, u.password_change_required, s.refresh_hash
                       FROM users u JOIN auth_sessions s ON s.user_id = u.id
                       WHERE s.id = ? AND u.active AND s.revoked_at IS NULL AND s.expires_at > now() FOR UPDATE OF s""",
                ).use { statement ->
                    statement.setObject(1, sessionId)
                    statement.executeQuery().use { rows ->
                        if (!rows.next()) null else RefreshUser(
                            rows.getObject(1, UUID::class.java), rows.getString(2), Role.valueOf(rows.getString(3)),
                            rows.getBoolean(4), rows.getBytes(5),
                        )
                    }
                } ?: throw AuthException(401, "Session expired")
                if (!constantTime(user.refreshHash, sha256(raw.toByteArray()))) {
                    connection.prepareStatement("UPDATE auth_sessions SET revoked_at = now() WHERE id = ?").use {
                        it.setObject(1, sessionId)
                        it.executeUpdate()
                    }
                    connection.commit()
                    throw AuthException(401, "Session expired")
                }
                val replacement = opaqueRefresh(sessionId)
                connection.prepareStatement("UPDATE auth_sessions SET refresh_hash = ?, rotated_at = now(), expires_at = now() + interval '30 days' WHERE id = ?").use {
                    it.setBytes(1, sha256(replacement.toByteArray()))
                    it.setObject(2, sessionId)
                    it.executeUpdate()
                }
                connection.commit()
                val session = UserSession(user.id, sessionId, user.username, user.role, user.passwordChangeRequired)
                session to issue(session, replacement)
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally {
                connection.autoCommit = true
            }
        }
    }

    fun logout(sessionId: UUID?) {
        if (sessionId == null) return
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE auth_sessions SET revoked_at = now() WHERE id = ? AND revoked_at IS NULL").use {
                it.setObject(1, sessionId)
                it.executeUpdate()
            }
        }
    }

    fun changePassword(session: UserSession, current: String, replacement: String) {
        validatePassword(replacement)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val oldHash = connection.prepareStatement("SELECT password_hash FROM users WHERE id = ? FOR UPDATE").use {
                    it.setObject(1, session.userId)
                    it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
                } ?: throw AuthException(401, "Session expired")
                if (!PasswordHash.verify(current, oldHash)) throw AuthException(400, "Current password is incorrect")
                connection.prepareStatement("UPDATE users SET password_hash = ?, password_change_required = FALSE WHERE id = ?").use {
                    it.setString(1, PasswordHash.create(replacement))
                    it.setObject(2, session.userId)
                    it.executeUpdate()
                }
                connection.prepareStatement("UPDATE auth_sessions SET revoked_at = now() WHERE user_id = ? AND id <> ? AND revoked_at IS NULL").use {
                    it.setObject(1, session.userId)
                    it.setObject(2, session.sessionId)
                    it.executeUpdate()
                }
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
    }

    fun createMember(usernameInput: String, actor: UserSession): Pair<UserDto, String> {
        val username = normalizeUsername(usernameInput)
        val temporary = randomToken(18)
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement(
                    "INSERT INTO users(id, username, password_hash, role, password_change_required) VALUES (?, ?, ?, 'MEMBER', TRUE)",
                ).use {
                    it.setObject(1, id)
                    it.setString(2, username)
                    it.setString(3, PasswordHash.create(temporary))
                    it.executeUpdate()
                }
                connection.prepareStatement("INSERT INTO user_preferences(user_id) VALUES (?)").use {
                    it.setObject(1, id)
                    it.executeUpdate()
                }
                adminEvent(connection, actor, "member.created", id)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
        return UserDto(id.toString(), username, Role.MEMBER.name, true, true) to temporary
    }

    fun resetMemberPassword(usernameInput: String, actor: UserSession): String {
        val username = normalizeUsername(usernameInput)
        val temporary = randomToken(18)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val target = connection.prepareStatement("SELECT id FROM users WHERE username = ? AND role = 'MEMBER' FOR UPDATE").use {
                    it.setString(1, username)
                    it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
                } ?: throw AuthException(404, "Member not found")
                connection.prepareStatement("UPDATE users SET password_hash = ?, password_change_required = TRUE WHERE id = ?").use {
                    it.setString(1, PasswordHash.create(temporary))
                    it.setObject(2, target)
                    it.executeUpdate()
                }
                connection.prepareStatement("UPDATE auth_sessions SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL").use {
                    it.setObject(1, target)
                    it.executeUpdate()
                }
                adminEvent(connection, actor, "member.password_reset", target)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
        return temporary
    }

    fun listMembers(): List<UserDto> = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT id, username, role, active, password_change_required FROM users ORDER BY lower(username)").use {
            it.executeQuery().use { rows -> buildList {
                while (rows.next()) add(UserDto(rows.getObject(1, UUID::class.java).toString(), rows.getString(2), rows.getString(3), rows.getBoolean(4), rows.getBoolean(5)))
            } }
        }
    }

    fun setActive(usernameInput: String, active: Boolean, actor: UserSession) {
        val username = normalizeUsername(usernameInput)
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val target = connection.prepareStatement("SELECT id FROM users WHERE username = ? AND role = 'MEMBER' FOR UPDATE").use {
                    it.setString(1, username)
                    it.executeQuery().use { rows -> if (rows.next()) rows.getObject(1, UUID::class.java) else null }
                } ?: throw AuthException(404, "Member not found")
                connection.prepareStatement("UPDATE users SET active = ? WHERE id = ?").use {
                    it.setBoolean(1, active)
                    it.setObject(2, target)
                    it.executeUpdate()
                }
                if (!active) connection.prepareStatement("UPDATE auth_sessions SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL").use {
                    it.setObject(1, target)
                    it.executeUpdate()
                }
                adminEvent(connection, actor, if (active) "member.activated" else "member.deactivated", target)
                connection.commit()
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }
                throw failure
            } finally { connection.autoCommit = true }
        }
    }

    private fun issue(session: UserSession, refresh: String): IssuedTokens = IssuedTokens(
        Jwt(config.jwtSecret).issue(session.userId, session.sessionId), refresh, randomToken(24),
    )

    private fun opaqueRefresh(sessionId: UUID): String = "$sessionId.${randomToken(32)}"

    private fun adminEvent(connection: Connection, actor: UserSession, type: String, target: UUID) {
        connection.prepareStatement("INSERT INTO admin_events(owner_id, event_type, target_user_id) VALUES (?, ?, ?)").use {
            it.setObject(1, actor.userId)
            it.setString(2, type)
            it.setObject(3, target)
            it.executeUpdate()
        }
    }

    private fun validatePassword(password: String) {
        if (password.length !in 12..256) throw AuthException(400, "Password must contain 12 to 256 characters")
    }

    private fun normalizeUsername(value: String): String {
        val result = value.trim().lowercase()
        if (!result.matches(Regex("[a-z0-9][a-z0-9._-]{1,39}"))) throw AuthException(400, "Username must be 2 to 40 lowercase letters, digits, dots, dashes or underscores")
        return result
    }

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun constantTime(left: ByteArray, right: ByteArray): Boolean = left.size == right.size && MessageDigest.isEqual(left, right)

    private data class LoginUser(val id: UUID, val username: String, val passwordHash: String, val role: Role, val active: Boolean, val passwordChangeRequired: Boolean)
    private data class RefreshUser(val id: UUID, val username: String, val role: Role, val passwordChangeRequired: Boolean, val refreshHash: ByteArray)
}

internal class AuthException(val status: Int, override val message: String) : RuntimeException(message)

private object PasswordHash {
    private const val MEMORY_KIB = 65_536
    private const val ITERATIONS = 3
    private const val PARALLELISM = 1
    private const val HASH_BYTES = 32
    private val random = SecureRandom()
    val DUMMY_HASH: String = create("unreachable-dummy-password-value")

    fun create(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val hash = calculate(password.toByteArray(Charsets.UTF_8), salt)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return listOf("argon2id", "v=19", "m=$MEMORY_KIB,t=$ITERATIONS,p=$PARALLELISM", encoder.encodeToString(salt), encoder.encodeToString(hash)).joinToString("$")
    }

    fun verify(password: String, encoded: String): Boolean = runCatching {
        val parts = encoded.split('$')
        if (parts.size != 5 || parts[0] != "argon2id" || parts[1] != "v=19") return false
        val parameters = parts[2].split(',').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
        if (parameters["m"] != MEMORY_KIB || parameters["t"] != ITERATIONS || parameters["p"] != PARALLELISM) return false
        val decoder = Base64.getUrlDecoder()
        val salt = decoder.decode(parts[3])
        val expected = decoder.decode(parts[4])
        MessageDigest.isEqual(expected, calculate(password.toByteArray(Charsets.UTF_8), salt))
    }.getOrDefault(false)

    private fun calculate(password: ByteArray, salt: ByteArray): ByteArray {
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(ITERATIONS)
            .withMemoryAsKB(MEMORY_KIB)
            .withParallelism(PARALLELISM)
            .withSalt(salt)
            .build()
        return ByteArray(HASH_BYTES).also { output ->
            Argon2BytesGenerator().apply { init(parameters) }.generateBytes(password, output)
        }
    }
}

private class Jwt(private val secret: ByteArray) {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val issuer = "latentjam-web"

    fun issue(userId: UUID, sessionId: UUID): String {
        val header = enc("{\"alg\":\"HS256\",\"typ\":\"JWT\"}")
        val payload = enc("{\"sub\":\"$userId\",\"sid\":\"$sessionId\",\"iss\":\"$issuer\",\"exp\":${Instant.now().epochSecond + 900}}")
        val body = "$header.$payload"
        return "$body.${encoder.encodeToString(sign(body))}"
    }

    fun verify(token: String): Pair<UUID, UUID>? = runCatching {
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != enc("{\"alg\":\"HS256\",\"typ\":\"JWT\"}")) return null
        val body = "${parts[0]}.${parts[1]}"
        if (!MessageDigest.isEqual(sign(body), decoder.decode(parts[2]))) return null
        val json = String(decoder.decode(parts[1]), Charsets.UTF_8)
        val subject = Regex("\"sub\":\"([0-9a-fA-F-]{36})\"").find(json)?.groupValues?.get(1) ?: return null
        val session = Regex("\"sid\":\"([0-9a-fA-F-]{36})\"").find(json)?.groupValues?.get(1) ?: return null
        val tokenIssuer = Regex("\"iss\":\"([^\"]+)\"").find(json)?.groupValues?.get(1) ?: return null
        val expiry = Regex("\"exp\":([0-9]+)").find(json)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        if (tokenIssuer != issuer || expiry <= Instant.now().epochSecond) return null
        UUID.fromString(subject) to UUID.fromString(session)
    }.getOrNull()

    private fun enc(value: String) = encoder.encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun sign(value: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret, "HmacSHA256"))
        doFinal(value.toByteArray(Charsets.US_ASCII))
    }
}
