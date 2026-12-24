package com.rfp.service.tender

import com.rfp.service.catalog.ValueNormalizer
import java.math.BigDecimal

data class Quantity(val value: BigDecimal, val unit: String?)

/**
 * Reads a quantity cell. Strict: the cell has to be a number, optionally followed by a unit. A quantity decides how
 * many things are ordered, so "see note 3" must not become 3.
 *
 * A full stop is a decimal mark and a comma groups thousands. Jordanian money has three decimals, so the general
 * rule that three digits after a mark mean thousands would read `1.500` as fifteen hundred here.
 */
object Quantities {
    /**
     * [number] when it is one a tender could print. `1E999999999` is a legal decimal, twelve characters long, that
     * takes a gigabyte to write out; it also becomes infinity as a double, which compares as equal to anything.
     */
    fun sane(number: BigDecimal?): BigDecimal? = number?.takeIf { it.signum() == 0 && it.scale() in -20..20 || it.signum() != 0 && it.precision() <= 30 && it.precision() - it.scale() in -20..20 }

    /** The number in a JSON node; null when it has none or not a [sane] one. Infinity has no decimal form and throws. */
    fun of(node: com.fasterxml.jackson.databind.JsonNode?): BigDecimal? =
        node?.takeIf { it.isNumber }?.let { runCatching { it.decimalValue() }.getOrNull() }.let(::sane)

    fun parse(cell: String?): Quantity? {
        val text = cell?.let(ValueNormalizer::latinDigits)?.trim() ?: return null
        val match = QTY.matchEntire(text) ?: return null
        val number = sane(match.groupValues[1].replace(",", "").toBigDecimalOrNull()) ?: return null
        return Quantity(number, match.groupValues[2].trim().takeIf { it.isNotEmpty() })
    }

    private val QTY = Regex("""(\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)\s*([^\d\s,./+x×-][^\d]{0,14})?""")
}
