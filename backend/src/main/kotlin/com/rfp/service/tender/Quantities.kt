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
    fun parse(cell: String?): Quantity? {
        val text = cell?.let(ValueNormalizer::latinDigits)?.trim() ?: return null
        val match = QTY.matchEntire(text) ?: return null
        val number = match.groupValues[1].replace(",", "").toBigDecimalOrNull() ?: return null
        return Quantity(number, match.groupValues[2].trim().takeIf { it.isNotEmpty() })
    }

    private val QTY = Regex("""(\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)\s*([^\d\s,./+x×-][^\d]{0,14})?""")
}
