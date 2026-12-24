package com.rfp.security

import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.Date
import java.util.UUID

/** The identity a validated token carries: who, what role, and which tenant's data they may see. */
data class TokenClaims(val userId: Long, val role: String, val tenantId: UUID)

@Component
class JwtUtil(@Value("\${rfp.jwt.secret}") private val secret: String) {

    private val key = Keys.hmacShaKeyFor(secret.toByteArray())
    private val expiryMs = 24 * 60 * 60 * 1000L

    fun generateToken(userId: Long, role: String, tenantId: UUID): String = Jwts.builder()
        .subject(userId.toString())
        .claim("role", role)
        .claim("tenant", tenantId.toString())
        .expiration(Date(System.currentTimeMillis() + expiryMs))
        .signWith(key)
        .compact()

    /**
     * Null for any token that cannot be trusted, **including one with no tenant claim**.
     *
     * Tokens issued before tenancy have no tenant, and the tempting fallback is the default tenant. That would
     * be a token silently granting access to a tenant it never named, so such a token is simply invalid and the
     * holder logs in again — the same re-login this system already requires after a role change.
     */
    fun validateToken(token: String): TokenClaims? = runCatching {
        val claims = Jwts.parser().verifyWith(key).build()
            .parseSignedClaims(token).payload
        TokenClaims(
            userId = claims.subject.toLong(),
            role = claims.get("role", String::class.java) ?: "USER",
            tenantId = UUID.fromString(claims.get("tenant", String::class.java)),
        )
    }.getOrNull()
}
