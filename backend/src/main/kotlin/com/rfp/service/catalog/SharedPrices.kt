package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import java.math.BigDecimal

/**
 * Gives a price printed once for several rows to all of them. In the text of a page such a price stands beside one row and
 * the others look unpriced; on the page, the lines between the rows stop short of the price column. Only those drawn lines
 * count here: rows that merely have no price, in a table that rules its price column row by row or not at all, stay without.
 */
internal class SharedPrices(private val pages: PrintedPages) {
    fun fill(products: List<ParsedProduct>, range: IntRange): List<ParsedProduct> {
        if (products.none { it.price == null } || products.none { it.price != null }) return products
        val filled = products.toMutableList()
        for (number in range) {
            val page = pages.page(number) ?: continue
            val placed = products.indices.mapNotNull { i -> page.place(products[i])?.let { i to it } }
            val codes = placed.map { it.second }
            val groups = placed.mapNotNull { (i, at) -> products[i].price?.let { page.group(at, it, codes) }?.let { i to it } }
            placed.filter { (i, _) -> products[i].price == null }.forEach { (i, at) ->
                val owners = groups.filter { (owner, g) -> g.covers(at) && page.ruledApart(at.y, placed.first { it.first == owner }.second.y, g.code.x, g.price.x) }
                val price = owners.map { products[it.first] }.distinctBy { it.price!!.stripTrailingZeros() to it.currency }.singleOrNull() ?: return@forEach
                filled[i] = products[i].copy(price = price.price, currency = price.currency)
            }
        }
        return filled
    }

    /** The cell of a price, from the line above it to the line below, and the column of the codes it is for. */
    private data class Group(val top: Double, val bottom: Double, val price: PrintedWord, val code: PrintedWord) {
        fun covers(w: PrintedWord) = w.y > top && w.y < bottom && w.x0 < code.x1 && w.x1 > code.x0
    }

    private fun PrintedPage.group(code: PrintedWord, price: BigDecimal, codes: List<PrintedWord>): Group? = words.filter { it.x0 > code.x1 && number(it.text)?.compareTo(price) == 0 }.sortedBy { it.x0 }.firstNotNullOfOrNull { p ->
        val top = above(p.x, p.y) ?: return@firstNotNullOfOrNull null
        val bottom = below(p.x, p.y) ?: return@firstNotNullOfOrNull null
        Group(top, bottom, p, code).takeIf { g ->
            g.covers(code) &&
                // The price of a column further right belongs to the codes next to it.
                codes.none { it.y > top && it.y < bottom && it.x0 > code.x1 && it.x1 < p.x0 } &&
                // One price in the cell; two of them are two rows whose line was not drawn.
                words.none { it !== p && it.y > top && it.y < bottom && it.x0 < p.x1 && it.x1 > p.x0 && it.text.any(Char::isLetterOrDigit) }
        }
    }

    private fun number(text: String): BigDecimal? = text.replace(",", "").toBigDecimalOrNull()
}
