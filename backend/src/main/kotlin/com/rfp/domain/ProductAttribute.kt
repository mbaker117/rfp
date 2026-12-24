package com.rfp.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Where a value came from, and therefore which writes may overwrite it (spec §4.2 A8).
 *
 * The order is the whole point: a lower-precedence write **never** overwrites a higher-precedence value. A
 * model re-parsing a catalog must not undo what a human checked, and this enum is what makes that a rule rather
 * than a hope. [rank] is explicit rather than relying on declaration order, so reordering the constants for
 * readability cannot silently change which source wins.
 */
enum class Provenance(val rank: Int) {
    /** A person looked at the source and typed this. Nothing outranks it. */
    HUMAN(60),
    /** A structured feed from the principal: BMEcat, FAB-DIS, Icecat. Authoritative, machine-read. */
    FEED(50),
    /** Decoded from the MPN by a rule pack whose test suite passes. Deterministic, so confidence is 1.0. */
    DECODER(40),
    /** A certification registry: EN 54, UL, Eurovent. Narrow but authoritative for what it covers. */
    CERT_REGISTRY(30),
    /** A model read it out of a PDF. Plausible, unverified, and the reason review queues exist. */
    LLM_PARSE(20),
    /** Scraped from a web page. §4.1 makes this the lowest, and it may never write sellable or price. */
    SCRAPE(10);

    fun outranks(other: Provenance): Boolean = rank > other.rank

    /** §4.1: a scraped value is never evidence of what can be sold. */
    val maySetSellable: Boolean get() = this == HUMAN || this == FEED

    companion object {
        fun from(dbValue: String): Provenance =
            entries.firstOrNull { it.name.equals(dbValue, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown provenance '$dbValue'")
    }
}

/**
 * One attribute of one product, with its provenance, confidence and source anchor (§3, §4.2, rule 4).
 *
 * This replaces reading specs out of `product.attributes`, a JSONB blob that cannot say who supplied a value or
 * where to look for it — so a later import overwrote a human-verified spec with a model's guess and nothing in
 * the data could tell afterwards.
 *
 * Exactly one of [valueNum], [valueText] and [valueBool] is set; the database enforces it. [valueNumHi] is a
 * range's upper bound ("63-100 A adjustable"), and [valueCanonical] is [valueNum] in the attribute's canonical
 * unit — the only value the matcher compares, so that inches and millimetres are comparable at all.
 */
@Entity
@Table(name = "product_attribute")
data class ProductAttribute(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    /** Spec section 3: every tenant-scoped row carries its tenant; Hibernate filters reads and populates writes. */
    @org.hibernate.annotations.TenantId
    val tenantId: UUID = com.rfp.tenancy.TenantContext.DEFAULT,

    @Column(name = "product_id", nullable = false)
    val productId: Long,
    @Column(name = "attr_def_id", nullable = false)
    val attrDefId: Long,

    val valueNum: BigDecimal? = null,
    val valueNumHi: BigDecimal? = null,
    val valueText: String? = null,
    val valueBool: Boolean? = null,
    val unit: String? = null,
    val valueCanonical: BigDecimal? = null,

    @Convert(converter = ProvenanceConverter::class)
    @Column(nullable = false)
    val provenance: Provenance,
    val confidence: Float = 1.0f,

    val sourceDocumentId: Long? = null,
    @Column(name = "source_anchor", columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    val sourceAnchor: String? = null,
    val sourceSpan: String? = null,

    val verifiedBy: UUID? = null,
    val verifiedAt: Instant? = null,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now(),
) {
    init {
        val set = listOfNotNull(valueNum, valueText, valueBool).size
        require(set == 1) {
            "A product attribute states exactly one value; got $set " +
                "(num=$valueNum, text=$valueText, bool=$valueBool). An attribute row with no value would read " +
                "as a stated value and turn an UNVERIFIABLE verdict into a DEVIATION."
        }
        require(valueNumHi == null || (valueNum != null && valueNumHi >= valueNum)) {
            "A range needs a lower bound not above its upper bound; got $valueNum..$valueNumHi"
        }
        require(provenance !in TRUSTED || confidence == 1.0f) {
            "$provenance values are not guesses, so confidence must be 1.0; got $confidence"
        }
        require((verifiedBy == null) == (verifiedAt == null)) {
            "verifiedBy and verifiedAt travel together"
        }
    }

    /** True when this value has an anchor, which §4.2 A6 validates and the review UI needs for a source crop. */
    val anchored: Boolean get() = sourceAnchor != null || provenance == Provenance.HUMAN

    /** The value as the compliance verdict should print it. */
    fun display(): String = when {
        valueText != null -> valueText
        valueBool != null -> if (valueBool) "yes" else "no"
        valueNumHi != null -> "$valueNum-$valueNumHi${unit?.let { " $it" } ?: ""}"
        valueNum != null -> "$valueNum${unit?.let { " $it" } ?: ""}"
        else -> ""
    }

    private companion object {
        val TRUSTED = setOf(Provenance.HUMAN, Provenance.FEED, Provenance.DECODER)
    }
}
