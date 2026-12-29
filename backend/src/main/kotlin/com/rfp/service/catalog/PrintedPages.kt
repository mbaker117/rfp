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
import kotlin.math.abs

/** A PDF as it looks: where its words stand and which horizontal lines are drawn. The text alone loses both. */
internal class PrintedPages(pdf: ByteArray) : AutoCloseable {
    private val document: PDDocument = Loader.loadPDF(pdf)
    private val pages = mutableMapOf<Int, PrintedPage?>()

    /** Null for a page that is turned or cannot be read. */
    fun page(number: Int): PrintedPage? = pages.getOrPut(number) {
        runCatching { document.getPage(number - 1).takeIf { it.rotation % 360 == 0 }?.let { PrintedPage(Words().read(document, number), Rules(it).read()) } }.getOrNull()
    }

    override fun close() = document.close()
}

/** [y] is the middle of the word, counted from the top of the page. */
internal data class PrintedWord(val text: String, val x0: Double, val x1: Double, val y: Double) { val x get() = (x0 + x1) / 2 }

internal data class PrintedRule(val y: Double, val x0: Double, val x1: Double) { fun crosses(x: Double) = x in x0 - 1..x1 + 1 }

internal class PrintedPage(val words: List<PrintedWord>, val rules: List<PrintedRule>) {
    private val byCode = words.groupBy { PrintedCodes.normal(it.text) }

    /** Where the product's own number stands, if it stands in one place. A maker's part number is printed beside other products too, so an item number decides alone. */
    fun place(p: ParsedProduct): PrintedWord? = listOfNotNull(p.attributes["item_no"]?.toString(), p.mpn).map(PrintedCodes::normal).firstOrNull { it.isNotEmpty() }?.let { byCode[it]?.singleOrNull() }

    /** The lines above and below [y] at [x]. */
    fun above(x: Double, y: Double): Double? = rules.filter { it.crosses(x) && it.y < y }.maxOfOrNull { it.y }
    fun below(x: Double, y: Double): Double? = rules.filter { it.crosses(x) && it.y > y }.minOfOrNull { it.y }

    /** Of the cell at [y], from line to line. */
    fun height(x: Double, y: Double): Double? = above(x, y)?.let { top -> below(x, y)?.minus(top) }

    /** A line runs between [a] and [b] at [there] that stops short of [here]: two rows of the one column share a cell of the other. */
    fun ruledApart(a: Double, b: Double, there: Double, here: Double): Boolean = rules.any { it.crosses(there) && !it.crosses(here) && it.y > minOf(a, b) && it.y < maxOf(a, b) }
}

private class Words : PDFTextStripper() {
    private val words = mutableListOf<PrintedWord>()
    fun read(document: PDDocument, page: Int): List<PrintedWord> { startPage = page; endPage = page; sortByPosition = true; writeText(document, StringWriter()); return words }

    override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
        var word = mutableListOf<TextPosition>()
        fun close() {
            if (word.isNotEmpty()) words += PrintedWord(word.joinToString("") { it.unicode }, word.minOf { it.xDirAdj }.toDouble(), word.maxOf { it.xDirAdj + it.widthDirAdj }.toDouble(), word.map { it.yDirAdj - it.heightDir / 2.0 }.average())
            word = mutableListOf()
        }
        textPositions.forEach { glyph -> if (glyph.unicode.isBlank()) close() else word += glyph }
        close()
    }
}

/** The horizontal lines of a page, in the words' coordinates. Shading is not a line, so a filled box counts only when it is as thin as one. */
private class Rules(private val page: PDPage) : PDFGraphicsStreamEngine(page) {
    private val path = GeneralPath()
    private val rules = mutableListOf<PrintedRule>()
    fun read(): List<PrintedRule> { processPage(page); return rules }

    private fun rule(x0: Double, x1: Double, y: Double) {
        val box = page.cropBox
        if (abs(x1 - x0) >= SHORTEST) rules += PrintedRule(box.upperRightY - y, minOf(x0, x1) - box.lowerLeftX, maxOf(x0, x1) - box.lowerLeftX)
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
