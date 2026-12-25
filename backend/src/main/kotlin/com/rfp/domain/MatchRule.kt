package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.TenantId
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/** A rule somebody wrote, or taught by correcting a match (§6.6); see V29. Codes are lower case, as in the database. */
@Entity
@Table(name = "match_rule")
data class MatchRule(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val scope: String,
    val scopeRef: String? = null,
    val type: String,
    @JdbcTypeCode(SqlTypes.JSON)
    val predicate: String = "{}",
    val note: String? = null,
    val priority: Int = 100,
    val active: Boolean = true,
    val version: Int = 1,
    val source: String = "manual",
    /** Set: only this user's tenders. */
    val userId: Long? = null,
    val createdBy: Long? = null,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
)

/** One line of the audit trail. The database refuses to change or delete it. */
@Entity
@Table(name = "audit_event")
data class AuditEvent(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val actor: Long?,
    val action: String,
    val entity: String,
    val entityId: Long?,
    @JdbcTypeCode(SqlTypes.JSON)
    val detail: String? = null,
    val at: Instant = Instant.now(),
)
