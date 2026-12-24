package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

/** One cached answer; see V23__tender_window_cache.sql. */
@Entity @Table(name = "tender_window_cache")
data class TenderWindowCache(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val cacheKey: String,
    val answer: String,
    val createdAt: Instant = Instant.now(),
)
