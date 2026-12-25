package com.rfp.domain

import jakarta.persistence.*
import java.math.BigDecimal
import java.time.Instant

/**
 * One LLM request, with what it cost (spec §3, §8.2). Cost per tender and cost per SKU are release metrics, and
 * a phase cannot be gated on harness numbers while token spend is invisible.
 */
@Entity
@Table(name = "llm_call")
data class LlmCall(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,

    /** Which prompt ran, e.g. `parse_catalog_chunk`, `parse_tender_lines`, `find_duplicate_attributes`. */
    val task: String,
    val model: String,
    val provider: String,
    @Column(name = "prompt_version") val promptVersion: String? = null,

    /** Billed at the full rate: neither the cached ones nor those written to the cache. */
    @Column(name = "input_tokens") val inputTokens: Int = 0,
    @Column(name = "output_tokens") val outputTokens: Int = 0,
    @Column(name = "cached_tokens") val cachedTokens: Int = 0,
    @Column(name = "cache_write_tokens") val cacheWriteTokens: Int = 0,
    /** Asked in a batch, at half the price. */
    val batch: Boolean = false,
    /** Null when no price is configured for the model, so an unpriced call is never silently counted as free. */
    @Column(name = "cost_usd") val costUsd: BigDecimal? = null,
    @Column(name = "latency_ms") val latencyMs: Int = 0,

    val truncated: Boolean = false,
    val failed: Boolean = false,
    @Column(name = "error_message") val errorMessage: String? = null,

    /** The run this call belongs to, so spend rolls up per tender and per import. */
    @Column(name = "tender_id") val tenderId: Long? = null,
    @Column(name = "ingest_id") val ingestId: Long? = null,

    @Column(name = "created_at") val createdAt: Instant = Instant.now()
)
