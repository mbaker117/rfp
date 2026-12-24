package com.rfp.service.tender

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.io.StringWriter

/**
 * Reads a born-digital PDF as lines of text with their positions, each split into cells at wide gaps.
 *
 * Not Docling, which §5.1 names for this. Measured on catalog pages it ran neighbouring rows together and took
 * minutes per dense page (see *Docling, measured* in the build plan), and row reconciliation is only as good as the
 * rows it counts. A printed line is a unit the PDF really contains; the interpreter joins lines into items by citing
 * several ids, and code checks that every id was cited.
 */
internal class PdfLineReader {

    data class Page(val number: Int, val rows: List<GridRow>)

    fun read(document: PDDocument, pages: Collection<Int>): List<Page> = pages.sorted().map { number ->
        val sizes = SizeCollector().also { it.run(document, number) }.sizes
        val body = sizes.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
        Page(number, LineCollector(document, number, body).also { it.run(document, number) }.rows())
    }

    /** First pass: glyph sizes, so the second can tell body text from a watermark drawn across it. */
    private class SizeCollector : PDFTextStripper() {
        val sizes = mutableListOf<Float>()
        fun run(document: PDDocument, page: Int) { startPage = page; endPage = page; writeText(document, StringWriter()) }
        override fun processTextPosition(text: TextPosition) { if (text.unicode.isNotBlank()) sizes += text.fontSizeInPt }
    }

    private class LineCollector(document: PDDocument, private val page: Int, private val bodySize: Float) : PDFTextStripper() {
        private data class Run(val text: String, val x0: Float, val x1: Float, val top: Float, val bottom: Float, val space: Float,
                               /** Literal spaces printed before this run; two in a row are a column break, not a word break. */
                               val blanksBefore: Int = 0)

        private val lines = mutableListOf<List<Run>>()
        private var line = mutableListOf<Run>()
        private val oversized = StringBuilder()

        private val pdPage = document.getPage(page - 1)
        private val height = pdPage.cropBox.height
        /** A box is only given where it is certainly right; otherwise the reviewer sees the whole page. */
        private val upright = pdPage.rotation % 360 == 0 && pdPage.cropBox.let { c ->
            val m = pdPage.mediaBox
            c.lowerLeftX == m.lowerLeftX && c.lowerLeftY == m.lowerLeftY && c.width == m.width && c.height == m.height
        }
        private var turned = false

        init { sortByPosition = true }

        fun run(document: PDDocument, page: Int) {
            startPage = page; endPage = page
            writeText(document, StringWriter())
            flush()
        }

        override fun processTextPosition(text: TextPosition) {
            // Kept out of the lines, or a stamp turns a quantity into "DRAFT24"; reported as a row of its own.
            if (bodySize > 0 && text.fontSizeInPt >= bodySize * OVERSIZED) { oversized.append(text.unicode); return }
            super.processTextPosition(text)
        }

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            if (textPositions.isEmpty()) return
            if (textPositions.any { it.dir != 0f }) turned = true
            // Right-to-left words come already reordered in `text`; rebuilding them glyph by glyph would undo that.
            if (text.any { it in '\u0590'..'\u08FF' }) { line += run(text, textPositions); return }
            var word = mutableListOf<TextPosition>()
            var blanks = 0
            fun close() {
                if (word.isEmpty()) return
                line += run(word.joinToString("") { it.unicode }, word).copy(blanksBefore = blanks)
                word = mutableListOf()
                blanks = 0
            }
            textPositions.forEach { glyph -> if (glyph.unicode.isBlank()) { close(); blanks++ } else word += glyph }
            close()
        }

        private fun run(text: String, glyphs: List<TextPosition>) = Run(
            text = text.trim(),
            x0 = glyphs.minOf { it.xDirAdj },
            x1 = glyphs.maxOf { it.xDirAdj + it.widthDirAdj },
            top = glyphs.minOf { it.yDirAdj - it.heightDir },
            bottom = glyphs.maxOf { it.yDirAdj },
            space = glyphs.first().widthOfSpace.takeIf { it > 0f } ?: (glyphs.first().fontSizeInPt * 0.28f),
        )

        override fun writeLineSeparator() = flush()
        override fun writeParagraphEnd() = flush()
        override fun endArticle() = flush()

        private fun flush() {
            line.filter { it.text.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { lines += it }
            line = mutableListOf()
        }

        fun rows(): List<GridRow> {
            val out = lines.mapIndexed { index, runs ->
                val cells = mutableListOf(StringBuilder(runs.first().text))
                runs.zipWithNext { a, b ->
                    val gap = b.x0 - a.x1
                    if (gap > a.space * COLUMN_GAP || b.blanksBefore >= 2) cells += StringBuilder(b.text) else cells.last().append(' ').append(b.text)
                }
                GridRow(
                    cells = cells.map { it.toString() },
                    anchor = RowAnchor(page = page, row = index, bbox = if (upright && !turned) box(runs) else null),
                )
            }
            val stamp = oversized.toString().trim()
            return if (stamp.isEmpty()) out
            else out + GridRow(listOf(stamp), RowAnchor(page = page), autoSkip = SkipReason.PAGE_FURNITURE)
        }

        private fun box(runs: List<Run>): List<Double> = listOf(
            runs.minOf { it.x0 }, height - runs.maxOf { it.bottom } - DESCENT,
            runs.maxOf { it.x1 }, height - runs.minOf { it.top },
        ).map { Math.round(it * 10) / 10.0 }
    }

    private companion object {
        /** A gap this many spaces wide separates columns; justified prose stretches a space to about two. */
        const val COLUMN_GAP = 3f
        const val OVERSIZED = 2.5f
        const val DESCENT = 2f
    }
}
