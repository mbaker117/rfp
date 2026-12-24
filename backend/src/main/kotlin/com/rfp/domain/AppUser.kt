package com.rfp.domain

import jakarta.persistence.*
import java.util.UUID

/**
 * A login. Deliberately **not** `@TenantId`-scoped, unlike every other tenant-scoped entity.
 *
 * Login happens before any tenant is known — the credential is what identifies the tenant, not the other way
 * round — so a discriminator here would filter the very lookup that establishes which tenant to use.
 * [AuthController] therefore reads the user globally by its unique username and then enters
 * `TenantContext.with(user.tenantId)`.
 *
 * The consequence is that usernames are globally unique rather than unique per tenant. That is the reversible
 * choice: narrowing a unique constraint later is a migration, while widening one is a data merge.
 */
@Entity @Table(name = "app_user")
data class AppUser(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    val username: String,
    val passwordHash: String,
    val role: String = "USER",   // USER, ADMIN
    /** Which tenant this user's work belongs to. A plain column, for the reason in the class comment. */
    @Column(name = "tenant_id", nullable = false)
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT
)
