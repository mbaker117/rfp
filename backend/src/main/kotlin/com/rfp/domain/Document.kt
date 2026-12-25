package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

/**
 * A source file the system kept (spec §3, §4.2 A1).
 *
 * Registration is content-addressed: the same bytes uploaded twice yield the same row, which is what §4.2 A1
 * means by *"Same hash = no-op (idempotency)"* — and what stops a second upload paying for a second parse.
 */
@Entity
@Table(name = "document")
data class Document(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,

    val supplierId: Long? = null,
    /** sha256 of the bytes: the dedupe key, and the only stable identity a file has. */
    val fileHash: String,
    val filename: String,
    val contentType: String? = null,
    val byteSize: Long,
    val pages: Int? = null,
    @Convert(converter = DocumentKindConverter::class)
    @Column(nullable = false)
    val kind: Kind,
    /** The publisher's own edition label, where the file states one; §4.3 diffs editions against each other. */
    val edition: String? = null,
    val lang: String? = null,
    val storageUri: String,
    val createdAt: Instant = Instant.now(),
) {
    enum class Kind { CATALOG, PRICE_LIST, DATASHEET, FEED, TENDER, OTHER, /** Made here from a tender. */ OUTPUT, /** The company's own layout for a document. */ TEMPLATE }
}
