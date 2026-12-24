package com.rfp.service.catalog

import com.rfp.domain.AttributeDef
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import java.math.BigDecimal

/**
 * Stage A6 of §4.2: the deterministic validators that decide what a human has to look at.
 *
 * Every check here answers the same question — *could this record be wrong in a way nobody would notice?* A
 * record that fails goes to the A7 review queue; one that passes is published. The economics §4.2 states depend
 * on that split being accurate: *"reviewer touches only flagged records"*, so a validator that flags everything
 * is as useless as one that flags nothing.
 *
 * No LLM is involved, by §8.1's "code only" row. A model asked whether a value is plausible would answer
 * plausibly.
 */
object CatalogValidator {

    /** Why a record needs a human. Each maps to a filter in the review queue. */
    enum class Finding {
        /** The value is not of the type its attribute_def declares. */
        WRONG_DATATYPE,

        /** Outside `plausible_min`/`plausible_max` — a 6,300 kA breaker is a decimal-point error, not a product. */
        IMPLAUSIBLE,

        /** An attribute the class marks `required` has no value. */
        MISSING_REQUIRED,

        /** The MPN does not match the shape this principal's part numbers take. */
        MPN_FORMAT,

        /** Another product of the same principal already claims this MPN. */
        DUPLICATE_MPN,

        /** A class-level rule between two attributes does not hold (`Ics <= Icu`, `CRI <= 100`). */
        INCONSISTENT,

        /** Rule 4: an extracted value with nowhere to look it up cannot be reviewed, only believed. */
        NO_ANCHOR,

        /** A range whose bounds are the wrong way round. */
        BAD_RANGE,
    }

    data class Issue(
        val finding: Finding,
        val attribute: String?,
        val detail: String,
    )

    data class Report(val issues: List<Issue>) {
        val clean: Boolean get() = issues.isEmpty()
        val needsReview: Boolean get() = issues.isNotEmpty()
        fun of(finding: Finding): List<Issue> = issues.filter { it.finding == finding }
    }

    /**
     * Validates one product's attributes against its class.
     *
     * [mpnPattern] is the principal's part-number shape where one is known — the decoder pack's own grammar is a
     * good source, since a principal with a decoder has by definition a documented numbering scheme. Null means
     * no check rather than a permissive one.
     */
    fun validate(
        mpn: String,
        attributes: List<ProductAttribute>,
        defs: List<AttributeDef>,
        mpnPattern: String? = null,
        duplicateMpn: Boolean = false,
        consistency: List<ClassRule> = emptyList(),
    ): Report {
        val issues = mutableListOf<Issue>()
        val byId = defs.associateBy { it.id }
        val byName = defs.associateBy { it.name.lowercase() }

        if (mpnPattern != null && !Regex(mpnPattern).matches(mpn.trim().uppercase())) {
            issues += Issue(Finding.MPN_FORMAT, null, "'$mpn' does not match this principal's pattern $mpnPattern")
        }
        if (duplicateMpn) {
            issues += Issue(Finding.DUPLICATE_MPN, null, "another product of this principal already claims '$mpn'")
        }

        attributes.forEach { attribute ->
            val def = byId[attribute.attrDefId]
            if (def == null) {
                // Not a finding: an attribute with no definition is a schema gap, which AttributeSchemaService
                // closes after an import. Flagging it here would send every new spec to review.
                return@forEach
            }
            issues += checkDatatype(attribute, def)
            issues += checkPlausibility(attribute, def)
            issues += checkRange(attribute, def)
            issues += checkAnchor(attribute, def)
        }

        // §4.2 A6 completeness, and §4.4's safety-critical attributes: a required attribute that is simply
        // absent is the failure a per-value check can never see, because there is no value to check.
        val present = attributes.map { it.attrDefId }.toSet()
        defs.filter { it.required && it.id !in present }.forEach { def ->
            issues += Issue(Finding.MISSING_REQUIRED, def.name, "'${def.label}' is required for this class and has no value")
        }

        consistency.forEach { rule ->
            val left = attributes.firstOrNull { byId[it.attrDefId]?.name?.lowercase() == rule.left.lowercase() }
            val right = attributes.firstOrNull { byId[it.attrDefId]?.name?.lowercase() == rule.right.lowercase() }
            val l = left?.valueCanonical ?: left?.valueNum
            val r = right?.valueCanonical ?: right?.valueNum
            if (l == null || r == null) return@forEach      // nothing stated, nothing contradicted
            if (!rule.holds(l, r)) {
                issues += Issue(Finding.INCONSISTENT, rule.left, "${rule.message} (${rule.left}=$l, ${rule.right}=$r)")
            }
        }
        // Referenced so an unused-parameter warning cannot hide a forgotten check.
        byName.size

        return Report(issues)
    }

    private fun checkDatatype(attribute: ProductAttribute, def: AttributeDef): List<Issue> {
        val matches = when (def.datatype) {
            "numeric" -> attribute.valueNum != null
            "bool" -> attribute.valueBool != null
            "text", "enum" -> attribute.valueText != null
            else -> true
        }
        if (matches && def.datatype == "enum" && def.allowedValues.isNotEmpty()) {
            val value = attribute.valueText?.trim()
            if (value != null && def.allowedValues.none { it.equals(value, ignoreCase = true) }) {
                return listOf(
                    Issue(Finding.WRONG_DATATYPE, def.name, "'$value' is not one of ${def.allowedValues.joinToString()}")
                )
            }
        }
        return if (matches) emptyList() else listOf(
            Issue(Finding.WRONG_DATATYPE, def.name, "expected ${def.datatype}, got ${attribute.display()}")
        )
    }

    private fun checkPlausibility(attribute: ProductAttribute, def: AttributeDef): List<Issue> {
        // Compared on the canonical value, since the bounds are in canonical units — comparing 4 in against a
        // bound in millimetres is how a plausible product gets rejected.
        val value = attribute.valueCanonical ?: attribute.valueNum ?: return emptyList()
        val min = def.plausibleMin
        val max = def.plausibleMax
        return buildList {
            if (min != null && value < min) {
                add(Issue(Finding.IMPLAUSIBLE, def.name, "${attribute.display()} is below the plausible minimum $min"))
            }
            if (max != null && value > max) {
                add(Issue(Finding.IMPLAUSIBLE, def.name, "${attribute.display()} is above the plausible maximum $max"))
            }
        }
    }

    private fun checkRange(attribute: ProductAttribute, def: AttributeDef): List<Issue> {
        val hi = attribute.valueNumHi ?: return emptyList()
        val lo = attribute.valueNum
        return if (lo == null || hi < lo) {
            listOf(Issue(Finding.BAD_RANGE, def.name, "range ${attribute.display()} has no valid lower bound"))
        } else {
            emptyList()
        }
    }

    /**
     * Rule 4. A human value needs no anchor — the human is the provenance — and a decoder value's anchor is its
     * own grammar, which is reproducible from the MPN. Everything read out of a document must say where.
     */
    private fun checkAnchor(attribute: ProductAttribute, def: AttributeDef): List<Issue> =
        if (attribute.sourceAnchor == null && attribute.provenance in ANCHOR_REQUIRED) {
            listOf(Issue(Finding.NO_ANCHOR, def.name, "a ${attribute.provenance} value has no source anchor"))
        } else {
            emptyList()
        }

    private val ANCHOR_REQUIRED = setOf(Provenance.LLM_PARSE, Provenance.SCRAPE, Provenance.CERT_REGISTRY)

    /** A cross-field rule for a class, e.g. a breaker's service breaking capacity cannot exceed its ultimate. */
    data class ClassRule(val left: String, val op: String, val right: String, val message: String) {
        fun holds(l: BigDecimal, r: BigDecimal): Boolean {
            val cmp = l.compareTo(r)
            return when (op) {
                "lte" -> cmp <= 0
                "lt" -> cmp < 0
                "gte" -> cmp >= 0
                "gt" -> cmp > 0
                "eq" -> cmp == 0
                else -> throw IllegalArgumentException("Unknown consistency op '$op'")
            }
        }
    }
}
