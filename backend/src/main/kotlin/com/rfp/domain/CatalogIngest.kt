package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant

@Entity @Table(name = "catalog_ingest")
data class CatalogIngest(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "supplier_id")
    val supplier: Supplier,
    val kind: String,       // company_upload, admin_upload, scrape
    val filename: String? = null,
    val status: String = "PENDING",
    val errorMsg: String? = null,
    val itemsFound: Int? = null,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val stepLog: String? = null,
    /** The registered source file this run read (§4.2 A1), so its values' anchors resolve to real bytes. */
    val documentId: Long? = null,
    /** Compared with the live catalog instead of written to it (§4.3). */
    val staged: Boolean = false,
    /** The whole document was read. */
    val complete: Boolean = false,
    /** The provider's batch this run waited or waits for (status `WAITING`). */
    val batchId: String? = null
)
