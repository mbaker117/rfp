package com.rfp.service.catalog

import com.rfp.domain.AttributeDef
import com.rfp.domain.ProductAttribute
import com.rfp.domain.Provenance
import com.rfp.service.SpecNumbers
import java.math.BigDecimal

/** Between a spec as `product.attributes` holds it (a number, a word, yes or no) and its row in `product_attribute`. */
internal object AttributeValues {

    /** Null for an empty value, which states nothing. */
    fun row(productId: Long, def: AttributeDef, value: Any, provenance: Provenance, confidence: Float): ProductAttribute? {
        val number = if (def.datatype == "numeric") SpecNumbers.parse(value)?.let { BigDecimal.valueOf(it) } else null
        val bool = if (number == null) value as? Boolean else null
        val text = if (number == null && bool == null) value.toString().takeIf { it.isNotBlank() } ?: return null else null
        return ProductAttribute(
            productId = productId, attrDefId = def.id, valueNum = number, valueText = text, valueBool = bool,
            unit = def.canonicalUnit.takeIf { number != null },
            valueCanonical = number,    // the import has already converted it to the canonical unit
            provenance = provenance, confidence = confidence,
        )
    }

    fun of(row: ProductAttribute): Any = if (row.valueNumHi != null) row.display() else row.valueNum ?: row.valueText ?: row.valueBool!!

    /** Whether two readings say the same thing: 12 and 12.0 do, and so do "yes" and true. */
    fun same(a: Any?, b: Any?): Boolean {
        if (a == null || b == null) return a == b
        val (x, y) = SpecNumbers.parse(a) to SpecNumbers.parse(b)
        if (x != null && y != null) return BigDecimal.valueOf(x).compareTo(BigDecimal.valueOf(y)) == 0
        return words(a) == words(b)
    }

    private fun words(v: Any) = when (val s = v.toString().trim().lowercase().replace(Regex("\\s+"), " ")) { "true" -> "yes"; "false" -> "no"; else -> s }

    fun print(value: Any, unit: String?): String = when (value) {
        is Boolean -> if (value) "yes" else "no"
        is Number -> BigDecimal(value.toString()).stripTrailingZeros().toPlainString() + (unit?.let { " $it" } ?: "")
        else -> value.toString()
    }

    /**
     * What a person typed. Strictly a number or not: `ValueNormalizer.number` *extracts* a number from text, which is
     * right for "36 kA" on a page and wrong here, where "IP54" would be stored as 54, a claim about another property.
     */
    fun typed(value: String, unit: String?, bool: Boolean): Any {
        val bare = unit?.let { value.trim().removeSuffix(it).trim() } ?: value.trim()
        if (bool) when (bare.lowercase()) { "yes", "true" -> return true; "no", "false" -> return false }
        return if (WHOLLY_NUMERIC.matches(bare)) ValueNormalizer.number(bare) ?: bare else value.trim()
    }

    private val WHOLLY_NUMERIC = Regex("""-?[0-9\u0660-\u0669\u06F0-\u06F9]+([.,\u066B][0-9\u0660-\u0669\u06F0-\u06F9]+)?""")
}
