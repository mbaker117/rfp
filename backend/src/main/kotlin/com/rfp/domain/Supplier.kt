package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant

@Entity @Table(name = "supplier")
data class Supplier(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    val name: String,
    val officialWebsite: String? = null,
    val contactEmail: String? = null,
    val contactPhone: String? = null,
    val country: String? = null,
    val description: String? = null,
    @Column(columnDefinition = "text[]")
    val categories: Array<String> = emptyArray(),
    val scrapeStatus: String = "PENDING",
    val lastScrapedAt: Instant? = null,
    @Column(columnDefinition = "text[]")
    val crawlAllowedHosts: Array<String> = emptyArray(),
    val crawlThrottleMs: Long? = null,
    val crawlMaxConcurrency: Int? = null,
    val crawlBatchPages: Int? = null,
    val crawlBatchDocuments: Int? = null,
    val crawlMaxUrls: Int? = null,
    val crawlMaxDurationMinutes: Int? = null,
    val crawlRobotsFailClosed: Boolean? = null,
    val createdAt: Instant = Instant.now(),
    /** How often a new edition should be looked for (§4.3). */
    val refreshDays: Int = 30,
    /** When the live catalog was last known to be what the supplier publishes. */
    val catalogAsOf: Instant? = null
) {
    override fun equals(other: Any?) = other is Supplier && id == other.id
    override fun hashCode() = id.hashCode()
}
