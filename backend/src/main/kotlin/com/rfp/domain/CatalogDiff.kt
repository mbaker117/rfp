package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant
import java.util.UUID

/**
 * A change an import wanted to make, recorded because somebody should look at it (spec §3, §4.2 A8, §4.3).
 *
 * The important row here is [Change.CONFLICT_WITH_VERIFIED]: a source disagreeing with a value a human checked.
 * §4.2 A8 makes that *"mandatory human resolution"* — the precedence merge already refuses the write, and this
 * is how the refusal becomes visible instead of being a silent no-op nobody learns from.
 */
@Entity
@Table(name = "catalog_diff")
data class CatalogDiff(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,

    val ingestId: Long? = null,
    /** Null for a product that did not exist before this run. */
    val productId: Long? = null,

    @Convert(converter = DiffChangeConverter::class)
    @Column(nullable = false)
    val change: Change,
    /** The attribute's name, or null when the change is to the product as a whole. */
    val field: String? = null,
    val oldValue: String? = null,
    val newValue: String? = null,
    /** Which source held the old value, and which one wanted the new — a reviewer weighs the pair. */
    val oldProvenance: String? = null,
    val newProvenance: String? = null,

    @Convert(converter = DiffResolutionConverter::class)
    @Column(nullable = false)
    val resolution: Resolution = Resolution.PENDING,
    val resolvedBy: UUID? = null,
    val resolvedAt: Instant? = null,
    val createdAt: Instant = Instant.now(),

    /** True for a difference that waits; false for the record of a write that already happened. */
    val staged: Boolean = false,
    /** What the new edition says about the product; null for one it no longer lists. */
    val stagedId: Long? = null,
) {
    enum class Change {
        /** A product this run saw for the first time. */
        NEW,

        /** A value replaced by one of equal or higher precedence. Usually routine; batch-acceptable (§4.3). */
        FIELD_CHANGED,

        /**
         * A product in the catalog that this edition no longer lists. §4.3: propose `obsolete`, **never hard
         * delete** — a historical tender still references it, and deleting it would break the quote that quoted
         * it.
         */
        DISAPPEARED,

        /**
         * A source contradicting a human-verified value. The merge refuses the write; this makes the
         * disagreement a review task, which §4.2 A8 makes mandatory.
         */
        CONFLICT_WITH_VERIFIED,
    }

    enum class Resolution { PENDING, ACCEPTED, REJECTED }
}
