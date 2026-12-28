package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import org.apache.pdfbox.Loader
import org.apache.pdfbox.contentstream.PDFGraphicsStreamEngine
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.graphics.image.PDImage
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.awt.geom.GeneralPath
import java.awt.geom.PathIterator
import java.awt.geom.Point2D
import java.io.StringWriter
import java.math.BigDecimal
import kotlin.math.abs

/**
 * Gives a price printed once for several rows to all of them. In the text of a page such a price stands beside one row and
 * the others look unpriced; on the page, the lines between the rows stop short of the price column. Only those drawn lines
 * count here: rows that merely have no price, in a table that rules its price column row by row or not at all, stay without.
 */
internal class SharedPrices(pdf: ByteArray) : AutoCloseable {
    private val document: PDDocument = Loader.loadPDF(pdf)
    private val pages = mutableMapOf<Int, Page?>()

    override fun close() = document.close()

    fun fill(products: List<ParsedProduct>, range: IntRange): List<ParsedProduct> {
        if (products.none { it.price == null } || products.none { it.price != null }) return products
        val filled = products.toMutableList()
        for (number in range) {
            val page = pages.getOrPut(number) { runCatching { Page.of(document, number) }.getOrNull() } ?: continue
            val placed = products.indices.mapNotNull { i -> page.place(products[i])?.let { i to it } }
            val codes = placed.map { it.second }
            val groups = placed.mapNotNull { (i, at) -> products[i].price?.let { page.group(at, it, codes) }?.let { i to it } }
            placed.filter { (i, _) -> products[i].price == null }.forEach { (i, at) ->
                val owners = groups.filter { (owner, g) -> g.covers(at) && page.ruledApart(at, placed.first { it.first == owner }.second, g) }
                val price = owners.map { products[it.first] }.distinctBy { it.price!!.stripTrailingZeros() to it.currency }.singleOrNull() ?: return@forEach
                filled[i] = products[i].copy(price = price.price, currency = price.currency)
            }
        }
        return filled
    }

    private data class Word(val text: String, val x0: Double, val x1: Double, val y: Double) { val x get() = (x0 + x1) / 2 }
    private data class Rule(val y: Double, val x0: Double, val x1: Double) { fun crosses(x: Double) = x in x0 - 1..x1 + 1 }

    /** The cell of a price, from the line above it to the line below, and the column of the codes it is for. */
    private data class Group(val top: Double, val bottom: Double, val price: Word, val code: Word) {
        fun covers(w: Word) = w.y > top && w.y < bottom && w.x0 < code.x1 && w.x1 > code.x0
    }

    private class Page(private val words: List<Word>, private val rules: List<Rule>) {
        private val byCode = words.groupBy { PrintedCodes.normal(it.text) }

        /** Where the product's own number stands, if it stands in one place. */
        fun place(p: ParsedProduct): Word? = listOfNotNull(p.attributes["item_no"]?.toString(), p.mpn).firstNotNullOfOrNull { byCode[PrintedCodes.normal(it)]?.singleOrNull() }

        fun group(code: Word, price: BigDecimal, codes: List<Word>): Group? = words.filter { it.x0 > code.x1 && number(it.text)?.compareTo(price) == 0 }.sortedBy { it.x0 }.firstNotNullOfOrNull { p ->
            val top = rules.filter { it.crosses(p.x) && it.y < p.y }.maxOfOrNull { it.y } ?: return@firstNotNullOfOrNull null
            val bottom = rules.filter { it.crosses(p.x) && it.y > p.y }.minOfOrNull { it.y } ?: return@firstNotNullOfOrNull null
            Group(top, bottom, p, code).takeIf { g ->
                g.covers(code) &&
                    // The price of a column further right belongs to the codes next to it.
                    codes.none { it.y > top && it.y < bottom && it.x0 > code.x1 && it.x1 < p.x0 } &&
                    // One price in the cell; two of them are two rows whose line was not drawn.
                    words.none { it !== p && it.y > top && it.y < bottom && it.x0 < p.x1 && it.x1 > p.x0 && it.text.any(Char::isLetterOrDigit) }
            }
        }

        /** A line runs between the two codes that ends before the price: they are two rows, and the price is for both. */
        fun ruledApart(a: Word, b: Word, g: Group): Boolean = rules.any { it.crosses(g.code.x) && !it.crosses(g.price.x) && it.y > minOf(a.y, b.y) && it.y < maxOf(a.y, b.y) }

        companion object {
            private fun number(text: String): BigDecimal? = text.replace(",", "").toBigDecimalOrNull()

            fun of(document: PDDocument, number: Int): Page? {
                val page = document.getPage(number - 1)
                if (page.rotation % 360 != 0) return null
                return Page(Words().read(document, number), Rules(page).read())
            }
        }
    }

    private class Words : PDFTextStripper() {
        private val words = mutableListOf<Word>()
        fun read(document: PDDocument, page: Int): List<Word> { startPage = page; endPage = page; sortByPosition = true; writeText(document, StringWriter()); return words }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            var word = mutableListOf<TextPosition>()
            fun close() {
                if (word.isNotEmpty()) words += Word(word.joinToString("") { it.unicode }, word.minOf { it.xDirAdj }.toDouble(), word.maxOf { it.xDirAdj + it.widthDirAdj }.toDouble(), word.map { it.yDirAdj - it.heightDir / 2.0 }.average())
                word = mutableListOf()
            }
            textPositions.forEach { glyph -> if (glyph.unicode.isBlank()) close() else word += glyph }
            close()
        }
    }

    /** The horizontal lines of a page, in the words' coordinates. Shading is not a line, so a filled box counts only when it is as thin as one. */
    private class Rules(private val page: PDPage) : PDFGraphicsStreamEngine(page) {
        private val path = GeneralPath()
        private val rules = mutableListOf<Rule>()
        fun read(): List<Rule> { processPage(page); return rules }

        private fun rule(x0: Double, x1: Double, y: Double) {
            val box = page.cropBox
            if (abs(x1 - x0) >= SHORTEST) rules += Rule(box.upperRightY - y, minOf(x0, x1) - box.lowerLeftX, maxOf(x0, x1) - box.lowerLeftX)
        }

        override fun strokePath() {
            val c = DoubleArray(6)
            var x = 0.0; var y = 0.0
            val steps = path.getPathIterator(null)
            while (!steps.isDone) {
                val kind = steps.currentSegment(c)
                if (kind == PathIterator.SEG_LINETO && abs(c[1] - y) < THIN) rule(x, c[0], y)
                if (kind != PathIterator.SEG_CLOSE) { x = c[0]; y = c[1] }
                steps.next()
            }
            path.reset()
        }

        override fun fillPath(windingRule: Int) {
            path.bounds2D.let { if (it.height < THIN) rule(it.minX, it.maxX, it.centerY) }
            path.reset()
        }

        override fun fillAndStrokePath(windingRule: Int) = fillPath(windingRule)
        override fun appendRectangle(p0: Point2D, p1: Point2D, p2: Point2D, p3: Point2D) {
            path.moveTo(p0.x, p0.y); path.lineTo(p1.x, p1.y); path.lineTo(p2.x, p2.y); path.lineTo(p3.x, p3.y); path.closePath()
        }
        override fun moveTo(x: Float, y: Float) = path.moveTo(x, y)
        override fun lineTo(x: Float, y: Float) = path.lineTo(x, y)
        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = path.curveTo(x1, y1, x2, y2, x3, y3)
        override fun getCurrentPoint(): Point2D = path.currentPoint ?: Point2D.Float(0f, 0f)
        override fun closePath() { if (path.currentPoint != null) path.closePath() }
        override fun endPath() = path.reset()
        override fun clip(windingRule: Int) = Unit
        override fun drawImage(image: PDImage) = Unit
        override fun shadingFill(name: COSName) = Unit

        private companion object { const val THIN = 2.0; const val SHORTEST = 8.0 }
    }
}
