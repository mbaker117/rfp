package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/** Cached LLM extraction of one catalog chunk; see V11__catalog_chunk_cache.sql. */
@Entity @Table(name = "catalog_chunk_cache")
data class CatalogChunkCache(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val cacheKey: String,
    @JdbcTypeCode(SqlTypes.JSON)
    val products: String,   // JSON array of ParsedProduct
    val productCount: Int,
    val createdAt: Instant = Instant.now()
)
