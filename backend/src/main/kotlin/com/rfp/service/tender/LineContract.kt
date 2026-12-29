package com.rfp.service.tender

import java.math.BigDecimal

/** Why a line needs a person. The codes are the Line Contract's `review_reasons`. */
enum class ReviewReason {
    LOW_CONFIDENCE, REVERIFICATION_DISAGREED, NO_SOURCE_SPAN, QTY_MISSING, QTY_MISMATCH_COLUMN, QTY_SHARED, UNIT_UNPARSEABLE, UNIT_MISMATCH,
    VALUE_NOT_IN_SPAN, VALUE_AMBIGUOUS, VALUE_IMPLAUSIBLE, ATTRIBUTE_UNMAPPED, FIGURE_UNREAD, COMPOSITE_UNSPLIT, INHERIT_UNRESOLVED, EQUAL_ALLOWED_AMBIGUOUS,
    GARBLED_TEXT, HIDDEN_ROW, READ_FROM_IMAGE, ROW_UNACCOUNTED, ROW_CLAIMED_TWICE, SKIP_OVERRULED, INJECTION_ATTEMPT_DETECTED;

    val code: String get() = name.lowercase()
}

/** [span] is null, and [human] true, for a value a reviewer entered: the reviewer is the source. */
data class LineQty(val value: BigDecimal, val unit: String?, val confidence: Double, val span: String?, val human: Boolean = false)

data class LineBrand(val brand: String, val series: String?, val equalAllowed: Boolean?, val span: String?)

data class LineAttribute(
    val name: String,
    /** A number, text or boolean, as printed and in [unit]. */
    val value: Any,
    val valueHi: BigDecimal? = null,
    val unit: String? = null,
    val comparator: String = "eq",
    val confidence: Double,
    val span: String?,
    val human: Boolean = false,
    /** Line number this was copied from, when the line says "as item 1.2 but ...". */
    val inheritedFrom: String? = null,
)

/** One product inside a composite line, and how many of it one unit of the line contains. */
data class LinePart(val description: String, val qty: BigDecimal?, val span: String)

/** One requirement line, in the shape of `/contracts/tender-line.schema.json`. */
data class TenderLineDraft(
    val lineNo: String,
    val rows: List<SourceRow>,
    val description: String,
    val qty: LineQty? = null,
    val brands: List<LineBrand> = emptyList(),
    val standards: List<String> = emptyList(),
    val attributes: List<LineAttribute> = emptyList(),
    /** A class the catalog has, or null. The model picks from the list and may not name one (§8.1). */
    val className: String? = null,
    val classConfidence: Double? = null,
    val inheritFrom: String? = null,
    val composite: Boolean = false,
    val parts: List<LinePart> = emptyList(),
    val reasons: Set<ReviewReason> = emptySet(),
    /** Attribute values in the class's own units and names, which is what the matcher compares. */
    val canonical: Map<String, Any> = emptyMap(),
) {
    val rawText: String get() = rows.joinToString(" | ") { it.rawText }
    val evidence: String get() = rows.joinToString(" | ") { it.evidence }
    val needsReview: Boolean get() = reasons.isNotEmpty()

    fun flagged(vararg more: ReviewReason) = copy(reasons = reasons + more)

    /** The first row's anchor; over several PDF rows of one page, the box around all of them. */
    val anchor: RowAnchor
        get() {
            val first = rows.first().anchor
            val boxes = rows.filter { it.anchor.page == first.page }.map { it.anchor.bbox ?: return first }
            if (first.page == null || boxes.isEmpty()) return first
            return first.copy(bbox = listOf(boxes.minOf { it[0] }, boxes.minOf { it[1] }, boxes.maxOf { it[2] }, boxes.maxOf { it[3] }))
        }

    fun toContract(): Map<String, Any?> = linkedMapOf(
        "line_no" to lineNo,
        "source" to anchor.toMap(),
        "raw_text" to rawText,
        "description" to description,
        "qty" to qtyJson(),
        "brand_mentions" to brandJson(),
        "standards" to standards,
        "attributes" to attributeJson(),
        "class_guess" to classJson(),
        "inherit_from" to inheritFrom,
        "composite" to composite,
        "parts" to parts.map { mapOf("description" to it.description, "qty" to it.qty, "source_span" to it.span) },
        "skip_record" to null,
        "requires_human_review" to needsReview,
        "review_reasons" to reasons.sorted().map { it.code },
    )

    internal fun qtyJson() = qty?.let { mapOf("value" to it.value, "unit" to it.unit, "confidence" to it.confidence) + source(it.span, it.human) }
    internal fun brandJson() = brands.map { b ->
            mapOf("brand" to b.brand, "series" to b.series, "equal_allowed" to b.equalAllowed) + (b.span?.let { mapOf("source_span" to it) } ?: emptyMap())
        }
    internal fun attributeJson() = attributes.map { a ->
            mapOf("name" to a.name, "value" to a.value, "value_hi" to a.valueHi, "unit" to a.unit, "comparator" to a.comparator,
                "confidence" to a.confidence, "inherited_from" to a.inheritedFrom) + source(a.span, a.human)
        }
    internal fun classJson() = className?.let { mapOf("system" to "local", "code" to it, "confidence" to (classConfidence ?: 0.0)) }
}

private fun source(span: String?, human: Boolean): Map<String, String> =
    listOfNotNull(span?.let { "source_span" to it }, if (human) "provenance" to "human" else null).toMap()

/** A product class as the interpreter is shown it. */
data class KnownClass(
    val name: String,
    val attributes: List<KnownAttribute>,
    /** Names once used for one of [attributes], translated later. */
    val otherNames: Set<String> = emptySet(),
    /** Properties whose value, in the class's products, is the given phrase (letters and digits only), with its spelling, the usual one first. */
    val stating: (String) -> List<Pair<String, String>> = { emptyList() },
)

data class KnownAttribute(
    val name: String,
    val datatype: String,
    val unit: String?,
    val min: BigDecimal? = null,
    val max: BigDecimal? = null,
) {
    companion object {
        /** The unit in the name decides: a model once put A for `breaking_capacity_ka`, and 36 kA was compared as 36000. */
        fun of(def: com.rfp.domain.AttributeDef) = KnownAttribute(def.name, def.datatype,
            def.canonicalUnit?.let { com.rfp.service.PropertyNames.unit(def.name) ?: it }, def.plausibleMin, def.plausibleMax)
    }
}
