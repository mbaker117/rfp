package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal

@Entity @Table(name = "tender_line")
data class TenderLine(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: java.util.UUID = com.rfp.tenancy.TenantContext.DEFAULT,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "tender_id")
    val tender: Tender,
    val lineNo: String? = null,
    val rawText: String,
    val description: String? = null,
    val qty: BigDecimal? = null,
    val qtyUnit: String? = null,
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "class_id")
    val productClass: ProductClass? = null,
    @Column(columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    val attributes: String = "{}",
    val status: String = "extracted",
    /** Order in the document. */
    val position: Int = 0,
    /** Where the line is in the file: `{page, bbox}`, `{sheet, cell}` or `{block, row}`. Null before V22. */
    @JdbcTypeCode(SqlTypes.JSON)
    val sourceAnchor: String? = null,
    /** The whole Line Contract (`/contracts/tender-line.schema.json`); [attributes] is the matcher's view of it. */
    @JdbcTypeCode(SqlTypes.JSON)
    val extracted: String? = null,
    /** Set by the validators, never by the model's opinion of itself. */
    val needsReview: Boolean = false,
    @Column(columnDefinition = "text[]")
    val reviewReasons: Array<String> = emptyArray(),
    val reviewedAt: java.time.Instant? = null,
    /** The app_user who settled the line. */
    val reviewedBy: Long? = null,
) {
    override fun equals(other: Any?) = other is TenderLine && id == other.id && (id != 0L || this === other)
    override fun hashCode() = id.hashCode()
}
