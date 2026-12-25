package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

@Entity @Table(name = "match_result")
data class MatchResult(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "line_id", unique = true)
    val line: TenderLine,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id")
    val product: Product? = null,
    val matchType: String? = null,      // exact, spec
    val score: Int = 0,
    @Column(columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    val attributeVerdicts: String = "[]",
    val status: String,                 // matched, partial, not_found
    @Column(columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    val alternatives: String = "[]",
    /** Why there is no product, or why the one shown needs a person; codes are MatchReason's. */
    val reason: String? = null,
    /** Requirements that were set aside to find this product. */
    @Column(columnDefinition = "text[]")
    val relaxations: Array<String> = emptyArray(),
    /** The model's sentence on why this product; for display only. */
    val explanation: String? = null,
    val rerankFailed: Boolean = false,
    /** COMPLIANT, DEVIATION or UNVERIFIABLE for the line as a whole (§6.5); null when there is no product. */
    val lineVerdict: String? = null,
    val engineVersion: String? = null,
    /** JSON list of AppliedRule. */
    @JdbcTypeCode(SqlTypes.JSON)
    val rulesApplied: String = "[]",
    /** JSON list of Accessory. */
    @JdbcTypeCode(SqlTypes.JSON)
    val accessories: String = "[]",
    /** 0 to 1, made of [confidenceSignals] (§6.7). */
    val confidence: Float? = null,
    @JdbcTypeCode(SqlTypes.JSON)
    val confidenceSignals: String? = null,
    /** `auto_suggested`, `needs_review` or `not_found`; read it through Route.effective. */
    val route: String? = null
) {
    override fun equals(other: Any?) = other is MatchResult && id == other.id && (id != 0L || this === other)
    override fun hashCode() = id.hashCode()
}
