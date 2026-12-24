package com.rfp.security

import com.rfp.tenancy.TenantContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class JwtUtilTest {
    private val jwtUtil = JwtUtil("test-secret-key-that-is-32-chars-long!!")
    private val acme: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

    @Test
    fun `generateToken produces token that validates to same userId, role and tenant`() {
        val token = jwtUtil.generateToken(42L, "ADMIN", acme)

        assertEquals(TokenClaims(42L, "ADMIN", acme), jwtUtil.validateToken(token))
    }

    @Test
    fun `validateToken returns null for tampered token`() {
        val token = jwtUtil.generateToken(1L, "USER", TenantContext.DEFAULT)
        val tampered = token.dropLast(5) + "XXXXX"

        assertNull(jwtUtil.validateToken(tampered))
    }

    @Test
    fun `a token with no tenant claim is invalid rather than defaulting to one`() {
        // Tokens issued before tenancy carry no tenant. Treating them as the default tenant would be a token
        // granting access to a tenant it never named, so the holder logs in again instead.
        val legacy = io.jsonwebtoken.Jwts.builder()
            .subject("7")
            .claim("role", "ADMIN")
            .expiration(java.util.Date(System.currentTimeMillis() + 60_000))
            .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor("test-secret-key-that-is-32-chars-long!!".toByteArray()))
            .compact()

        assertNull(jwtUtil.validateToken(legacy))
    }

    @Test
    fun `a token naming a different tenant validates to that tenant, never to the caller's`() {
        val globex = UUID.fromString("22222222-2222-2222-2222-222222222222")

        val claims = jwtUtil.validateToken(jwtUtil.generateToken(1L, "USER", globex))

        assertEquals(globex, claims?.tenantId)
    }
}
