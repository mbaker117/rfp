package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant

@Entity @Table(name = "tender")
data class Tender(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val userId: Long,
    val filename: String,
    val fileType: String,
    val status: String = "uploading",
    /** LLM spend ceiling for this tender (§5.3). The breaker stops the run at 100% and delivers partial results. */
    @Column(name = "budget_usd", nullable = false)
    val budgetUsd: java.math.BigDecimal = java.math.BigDecimal("3.00"),
    val createdAt: Instant = Instant.now(),
    /** The uploaded file, kept so that a line's anchor points at something. */
    val documentId: Long? = null,
    /** Findings about the whole document, and every row skipped with its reason. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    val extractionReport: String? = null,
    /** Who the tender is for, and whose consultant judges it. Rules and remembered corrections can depend on both. */
    val clientRef: String? = null,
    val consultant: String? = null,
)
