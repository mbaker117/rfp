package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.TenantId
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/** What a person chose for a line; the system's suggestion stays in [MatchResult]. See V30. */
@Entity
@Table(name = "match_decision")
data class MatchDecision(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val lineId: Long,
    /** `product`, `not_found` or `no_bid`. */
    val outcome: String,
    val productId: Long? = null,
    val userId: Long?,
    val decidedAt: Instant = Instant.now(),
    /** What the system said at that moment (V31). */
    val suggestedProductId: Long? = null,
    val confidence: Float? = null,
    val route: String? = null,
    /** Changed because the suggestion was wrong; not over price or availability. */
    val overturned: Boolean = false,
)

/** A phrase that means one product or one class (§6.8). */
@Entity
@Table(name = "match_alias")
data class MatchAlias(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val alias: String,
    val productId: Long? = null,
    val classId: Long? = null,
    /** `active`, `off`, `pending` or `conflict`. */
    val status: String,
    val source: String = "correction",
    val version: Int = 1,
    val requestedBy: Long? = null,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
)

/** One override: what was asked, suggested, chosen and passed over, and why (§6.8). */
@Entity
@Table(name = "correction")
data class Correction(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    @TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val lineId: Long,
    @JdbcTypeCode(SqlTypes.JSON)
    val lineContext: String,
    val suggestedProductId: Long?,
    val chosenProductId: Long?,
    @Column(columnDefinition = "bigint[]")
    val rejectedProductIds: Array<Long> = emptyArray(),
    val outcome: String,
    val reason: String,
    val learnScope: String,
    val note: String? = null,
    val relevance: Boolean,
    val ruleId: Long? = null,
    val aliasId: Long? = null,
    val createdBy: Long?,
    val createdAt: Instant = Instant.now(),
) {
    override fun equals(other: Any?) = other is Correction && id == other.id && (id != 0L || this === other)
    override fun hashCode() = id.hashCode()
}
