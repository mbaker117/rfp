package com.rfp.controller

import com.rfp.domain.AppUser
import com.rfp.repository.AppUserRepository
import com.rfp.security.JwtUtil
import com.rfp.tenancy.TenantContext
import org.springframework.http.ResponseEntity
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.web.bind.annotation.*

data class AuthRequest(val username: String, val password: String)
data class AuthResponse(val token: String)

@RestController
@RequestMapping("/auth")
class AuthController(
    private val userRepo: AppUserRepository,
    private val jwtUtil: JwtUtil
) {
    private val encoder = BCryptPasswordEncoder()

    /**
     * Registration puts the new user in the default tenant. Creating a *tenant* is an onboarding operation, not
     * something a self-service signup form decides — a form that minted a tenant per signup would make every
     * user their own island, and the tenant boundary is a contractual one (section 11).
     */
    @PostMapping("/register")
    fun register(@RequestBody req: AuthRequest): ResponseEntity<AuthResponse> {
        if (userRepo.findByUsername(req.username) != null)
            return ResponseEntity.badRequest().build()
        val saved = userRepo.save(
            AppUser(
                username = req.username,
                passwordHash = encoder.encode(req.password),
                tenantId = TenantContext.DEFAULT,
            )
        )
        return ResponseEntity.ok(AuthResponse(jwtUtil.generateToken(saved.id, saved.role, saved.tenantId)))
    }

    @PostMapping("/login")
    fun login(@RequestBody req: AuthRequest): ResponseEntity<AuthResponse> {
        // Looked up globally: the username is what tells us the tenant, so this read cannot itself be
        // tenant-scoped. See AppUser's class comment.
        val user = userRepo.findByUsername(req.username)
            ?: return ResponseEntity.status(401).build()
        if (!encoder.matches(req.password, user.passwordHash))
            return ResponseEntity.status(401).build()
        return ResponseEntity.ok(AuthResponse(jwtUtil.generateToken(user.id, user.role, user.tenantId)))
    }
}
