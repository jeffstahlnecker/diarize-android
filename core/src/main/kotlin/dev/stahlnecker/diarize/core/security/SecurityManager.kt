package dev.stahlnecker.diarize.core.security

import dev.stahlnecker.diarize.core.model.StoredToken
import dev.stahlnecker.diarize.core.ports.ArchiveStore
import dev.stahlnecker.diarize.core.ports.Clock
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class PairingCodeState(
    val code: String,
    val expiresAtMs: Long,
    val used: Boolean = false,
)

sealed interface PairAttemptResult {
    data class Success(val token: String, val tokenId: String, val instanceId: String) : PairAttemptResult
    data class InvalidCode(val regeneratedCode: String?) : PairAttemptResult
    data class RateLimited(val retryAfterSec: Int) : PairAttemptResult
    data class ValidationFailed(val field: String, val message: String) : PairAttemptResult
}

sealed interface AuthResult {
    data class Authorized(val token: StoredToken) : AuthResult
    data object MissingOrUnknown : AuthResult
    /** Token belongs to another allowed origin -> 403 forbidden_origin WITH CORS headers. */
    data object OriginMismatch : AuthResult
}

/**
 * Enforces diarize serve v1 security invariants (AD-2):
 * - Loopback-only Host header (127.0.0.1:<port> or localhost:<port>)
 * - Exact-match Origin allowlist (no wildcards, Origin: null rejected)
 * - 6-digit single-use pairing code (5 min TTL, 5-attempt rate limit -> 429 Retry-After: 60)
 * - 256-bit dz_ tokens stored only as SHA-256 hex, bound to issuing origin.
 */
class SecurityManager(
    private val store: ArchiveStore,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
) {
    private val lock = Any()
    private var currentCode: PairingCodeState = generateFreshCodeLocked()
    private var wrongAttempts = 0
    private var rateLimitedUntilMs = 0L

    fun currentPairingCode(): PairingCodeState = synchronized(lock) {
        if (currentCode.used || clock.nowMs() >= currentCode.expiresAtMs) {
            currentCode = generateFreshCodeLocked()
        }
        currentCode
    }

    fun regeneratePairingCode(): PairingCodeState = synchronized(lock) {
        currentCode = generateFreshCodeLocked()
        currentCode
    }

    fun isValidLoopbackHost(hostHeader: String?, expectedPort: Int): Boolean {
        if (hostHeader.isNullOrBlank()) return false
        val normalized = hostHeader.trim().lowercase()
        val allowed = setOf("127.0.0.1:$expectedPort", "localhost:$expectedPort")
        if (normalized in allowed) return true
        if (expectedPort == 80 && (normalized == "127.0.0.1" || normalized == "localhost")) return true
        return false
    }

    fun isOriginAllowed(originHeader: String?): Boolean {
        if (originHeader == null) return true // Non-browser clients (curl/scripts) omit Origin
        val trimmed = originHeader.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return false
        return trimmed in store.allowedOrigins()
    }

    fun attemptPair(rawCode: String, clientName: String, origin: String?): PairAttemptResult = synchronized(lock) {
        val now = clock.nowMs()
        if (now < rateLimitedUntilMs) {
            val remaining = ((rateLimitedUntilMs - now + 999) / 1000).toInt().coerceAtLeast(1)
            return PairAttemptResult.RateLimited(remaining)
        }

        val trimmedName = clientName.trim()
        if (trimmedName.isEmpty() || trimmedName.length > 60) {
            return PairAttemptResult.ValidationFailed("clientName", "clientName must be 1..60 characters")
        }

        val digits = rawCode.filter { it.isDigit() }
        val normalizedCode = if (digits.length == 6) "${digits.substring(0, 3)}-${digits.substring(3)}" else ""

        val expiredOrUsed = currentCode.used || now >= currentCode.expiresAtMs
        if (expiredOrUsed) {
            currentCode = generateFreshCodeLocked()
            return PairAttemptResult.InvalidCode(currentCode.code)
        }

        if (normalizedCode != currentCode.code) {
            wrongAttempts++
            if (wrongAttempts >= MAX_WRONG_ATTEMPTS) {
                wrongAttempts = 0
                rateLimitedUntilMs = now + RATE_LIMIT_WINDOW_MS
                currentCode = generateFreshCodeLocked()
                return PairAttemptResult.RateLimited(RATE_LIMIT_SECONDS)
            }
            return PairAttemptResult.InvalidCode(null)
        }

        // Success: consume code, reset attempts, issue 256-bit dz_ token
        currentCode = currentCode.copy(used = true)
        wrongAttempts = 0

        val rawBytes = ByteArray(32).also { random.nextBytes(it) }
        val plainToken = "dz_" + Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        val tokenIdBytes = ByteArray(4).also { random.nextBytes(it) }
        val tokenId = "tok_" + tokenIdBytes.joinToString("") { "%02x".format(it) }
        val nowIso = clock.nowIso()

        val stored = StoredToken(
            tokenId = tokenId,
            tokenHashHex = sha256Hex(plainToken),
            clientName = trimmedName,
            origin = origin?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = nowIso,
            lastUsedAt = nowIso,
        )
        store.saveToken(stored)
        return PairAttemptResult.Success(plainToken, tokenId, store.instanceId())
    }

    fun authenticate(authHeader: String?, requestOrigin: String?): AuthResult {
        if (authHeader.isNullOrBlank() || !authHeader.startsWith("Bearer ", ignoreCase = false)) {
            return AuthResult.MissingOrUnknown
        }
        val plain = authHeader.removePrefix("Bearer ").trim()
        if (plain.isEmpty()) return AuthResult.MissingOrUnknown

        val stored = store.findTokenByHash(sha256Hex(plain)) ?: return AuthResult.MissingOrUnknown

        // Token bound to origin A cannot be used from a different origin B
        val reqOrigin = requestOrigin?.trim()?.takeIf { it.isNotEmpty() }
        if (reqOrigin != null && stored.origin != null && reqOrigin != stored.origin) {
            return AuthResult.OriginMismatch
        }

        store.touchToken(stored.tokenId, clock.nowIso())
        return AuthResult.Authorized(stored)
    }

    fun revokeToken(tokenId: String): Boolean = store.deleteToken(tokenId)

    private fun generateFreshCodeLocked(): PairingCodeState {
        val n = random.nextInt(1_000_000)
        val six = "%06d".format(n)
        return PairingCodeState(
            code = "${six.substring(0, 3)}-${six.substring(3)}",
            expiresAtMs = clock.nowMs() + CODE_TTL_MS,
            used = false,
        )
    }

    companion object {
        const val CODE_TTL_MS = 5 * 60 * 1000L
        const val MAX_WRONG_ATTEMPTS = 5
        const val RATE_LIMIT_SECONDS = 60
        const val RATE_LIMIT_WINDOW_MS = RATE_LIMIT_SECONDS * 1000L

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
