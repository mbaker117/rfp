package com.rfp.security

import com.rfp.tenancy.TenantContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
class JwtFilter(private val jwtUtil: JwtUtil) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain
    ) {
        val header = request.getHeader("Authorization")
        val claims = header?.takeIf { it.startsWith("Bearer ") }
            ?.let { jwtUtil.validateToken(it.removePrefix("Bearer ")) }

        if (claims == null) {
            chain.doFilter(request, response)
            return
        }

        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(
            claims.userId, null, listOf(SimpleGrantedAuthority("ROLE_${claims.role}"))
        )
        // The tenant comes from the signed token, never from a header or a parameter: anything the client can
        // set is something the client can change to someone else's tenant.
        //
        // Cleared in a finally, not at the end of the chain: this thread goes back to a pool, and a tenant left
        // behind would be inherited by the next request to use it.
        try {
            TenantContext.with(claims.tenantId) { chain.doFilter(request, response) }
        } finally {
            TenantContext.clear()
        }
    }
}
