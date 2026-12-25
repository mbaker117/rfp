package com.rfp.service.documents

import com.ibm.icu.text.ArabicShaping
import com.ibm.icu.text.Bidi
import org.apache.pdfbox.multipdf.LayerUtility
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import org.apache.pdfbox.util.Matrix
import java.awt.Color

/**
 * Text as it has to be drawn. A PDF has no notion of Arabic: letters are joined and put in visual order here, or they
 * come out separate and backwards.
 */
internal class PdfFonts(doc: PDDocument) {
    private val latin = listOf(load(doc, "/fonts/NotoSans-Regular.ttf"), load(doc, "/fonts/NotoSans-Bold.ttf"))
    private val arabic = listOf(load(doc, "/fonts/NotoSansArabic-Regular.ttf"), load(doc, "/fonts/NotoSansArabic-Bold.ttf"))
    /** For signs the others lack, such as ≥. Part of PDFBox. */
    private val signs = load(doc, "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")
    private val chosen = mutableMapOf<Pair<Int, Boolean>, PDFont?>()

    /** Runs to draw from left to right, each in one font. */
    fun runs(text: String, bold: Boolean, rtl: Boolean): List<Pair<PDFont, String>> {
        val out = mutableListOf<Pair<PDFont, StringBuilder>>()
        visual(text, rtl).codePoints().forEach { cp ->
            val known = font(cp, bold)
            val font = known ?: latin[0]
            if (out.isEmpty() || out.last().first !== font) out += font to StringBuilder()
            out.last().second.append(if (known != null) String(Character.toChars(cp)) else "?")
        }
        return out.map { it.first to it.second.toString() }
    }

    fun width(text: String, size: Float, bold: Boolean): Float = runs(text, bold, false).sumOf { (font, s) -> font.getStringWidth(s).toDouble() }.toFloat() * size / 1000

    private fun visual(text: String, rtl: Boolean): String {
        if (text.none { it.isArabicLetter() || it in '٠'..'٩' }) return text
        val level = if (rtl) Bidi.RTL else Bidi.LEVEL_DEFAULT_LTR
        // Vowel marks have to be placed over their letter, which a PDF font cannot do by itself. Arabic reads without them.
        return Bidi(SHAPING.shape(text.filterNot { it in '\u064B'..'\u0652' || it == '\u0670' }), level.toInt()).writeReordered((Bidi.DO_MIRRORING.toInt() or Bidi.REMOVE_BIDI_CONTROLS.toInt()))
    }

    private fun font(cp: Int, bold: Boolean): PDFont? = chosen.getOrPut(cp to bold) {
        val i = if (bold) 1 else 0
        val isArabic = cp in 0x0600..0x06FF || cp in 0x0750..0x077F || cp in 0xFB50..0xFDFF || cp in 0xFE70..0xFEFF
        (if (isArabic) listOf(arabic[i], latin[i]) else listOf(latin[i], arabic[i], signs)).firstOrNull { f -> runCatching { f.encode(String(Character.toChars(cp))) }.isSuccess }
    }

    private fun load(doc: PDDocument, path: String): PDFont = PDType0Font.load(doc, requireNotNull(PdfFonts::class.java.getResourceAsStream(path)) { "The font $path is missing" })

    private companion object { val SHAPING = ArabicShaping(ArabicShaping.LETTERS_SHAPE or ArabicShaping.LENGTH_GROW_SHRINK) }
}

internal data class PdfRow(val cells: List<String>, val fills: Map<Int, Color> = emptyMap(), val bold: Boolean = false, val fill: Color? = null)

/** Lays out text and tables on A4 pages, from the right when the document is Arabic. */
internal class PdfPages(private val doc: PDDocument, private val w: Wording) : AutoCloseable {
    private val fonts = PdfFonts(doc)
    private val layers = LayerUtility(doc)
    private var stream: PDPageContentStream? = null
    var y = 0f; private set
    val pageCount: Int get() = doc.numberOfPages

    fun newPage(): PDPage {
        stream?.close()
        val page = PDPage(PDRectangle.A4).also(doc::addPage)
        stream = PDPageContentStream(doc, page)
        y = TOP
        return page
    }

    fun space(points: Float) { y -= points }

    fun paragraph(text: String, size: Float = 10f, bold: Boolean = false, color: Color = Color.BLACK) {
        clean(text).forEach { part ->
            wrap(part, size, bold, WIDTH).ifEmpty { listOf("") }.forEach { line ->
                if (y - size * LEADING < BOTTOM) newPage()
                y -= size * LEADING
                draw(line, LEFT, WIDTH, y, size, bold, color)
            }
        }
        y -= size * 0.4f
    }

    fun heading(text: String) { paragraph(text, 15f, bold = true, color = NAVY); y -= 4f }

    /** [widths] are shares of the page's width. A row stays whole unless it is taller than a page. */
    fun table(widths: List<Float>, header: List<String>, rows: List<PdfRow>) {
        val columns = widths.map { it / widths.sum() * WIDTH }
        val head = PdfRow(header, bold = true, fill = NAVY)
        fun lay(row: PdfRow) = row.cells.mapIndexed { i, text -> clean(text).flatMap { wrap(it, CELL, row.bold, columns[i] - 2 * PAD).ifEmpty { listOf("") } } }
        fun height(lines: Int) = lines * CELL * LEADING + 2 * PAD
        fun put(row: PdfRow, cells: List<List<String>>, color: Color) {
            val h = height(cells.maxOf { it.size }.coerceAtLeast(1))
            var x = if (w.rtl) LEFT + WIDTH else LEFT
            cells.forEachIndexed { i, lines ->
                if (w.rtl) x -= columns[i]
                box(x, y - h, columns[i], h, row.fills[i] ?: row.fill)
                lines.forEachIndexed { n, line -> draw(line, x + PAD, columns[i] - 2 * PAD, y - PAD - (n + 1) * CELL * LEADING + CELL * 0.3f, CELL, row.bold, color) }
                if (!w.rtl) x += columns[i]
            }
            y -= h
        }
        val headCells = lay(head)
        val headHeight = height(headCells.maxOf { it.size })
        val perPage = ((TOP - BOTTOM - headHeight - 2 * PAD) / (CELL * LEADING)).toInt()
        if (y - headHeight - height(2) < BOTTOM) newPage()
        put(head, headCells, Color.WHITE)
        rows.forEach { row ->
            var rest = lay(row)
            do {
                val part = rest.map { it.take(perPage) }
                if (y - height(part.maxOf { it.size }) < BOTTOM) { newPage(); put(head, headCells, Color.WHITE) }
                put(row, part, Color.BLACK)
                rest = rest.map { it.drop(perPage) }
            } while (rest.any { it.isNotEmpty() })
        }
        y -= 10f
    }

    /** One line of a table of contents: the title, and the page at the other edge. Returns where it stands. */
    fun entry(title: String, page: String, indent: Float = 0f): PDRectangle {
        if (y - 16f < BOTTOM) newPage()
        y -= 16f
        val shown = wrap(clean(title).first(), 10f, false, WIDTH - 60f - indent).let { if (it.size > 1) it[0].dropLast(3) + "..." else it.firstOrNull().orEmpty() }
        draw(shown, if (w.rtl) LEFT + 50f else LEFT + indent, WIDTH - 50f - indent, y, 10f, indent == 0f, Color.BLACK)
        val number = fonts.width(page, 10f, false)
        raw(page, if (w.rtl) LEFT else LEFT + WIDTH - number, y, 10f, false, Color.BLACK)
        return PDRectangle(LEFT, y - 4f, WIDTH, 15f)
    }

    /** A page of another file, whole and to scale, under two lines that say what it belongs to. */
    fun foreignPage(source: PDDocument, index: Int, first: String, second: String) {
        newPage()
        band(first, second)
        val form = layers.importPageAsForm(source, index)
        val box = form.bBox
        val area = PDRectangle(LEFT, BOTTOM, WIDTH, TOP - BOTTOM - BAND)
        val scale = minOf(area.width / box.width, area.height / box.height)
        val s = stream!!
        s.saveGraphicsState()
        s.transform(Matrix(scale, 0f, 0f, scale, area.lowerLeftX + (area.width - box.width * scale) / 2 - box.lowerLeftX * scale, area.upperRightY - box.height * scale - box.lowerLeftY * scale))
        // A page that names no colour is black; without this it would take on the colour of the last thing drawn here.
        s.setNonStrokingColor(Color.BLACK); s.setStrokingColor(Color.BLACK); s.setLineWidth(1f)
        s.drawForm(form)
        s.restoreGraphicsState()
    }

    private fun band(first: String, second: String) {
        box(LEFT, TOP - BAND + 8f, WIDTH, BAND - 8f, PALE)
        listOf(first to true, second to false).forEachIndexed { i, (text, bold) ->
            draw(wrap(clean(text).joinToString(" "), 9f, bold, WIDTH - 12f).firstOrNull().orEmpty(), LEFT + 6f, WIDTH - 12f, TOP - 12f - i * 13f, 9f, bold, NAVY)
        }
    }

    /** Page numbers, and the draft mark over everything, foreign pages included. */
    fun finish(footer: String, draft: String?) {
        stream?.close(); stream = null
        val total = doc.numberOfPages
        doc.pages.forEachIndexed { i, page ->
            PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { s ->
                stream = s
                draw(footer, LEFT, WIDTH - 90f, 32f, 8f, false, GREY, x = if (w.rtl) LEFT + 90f else LEFT)
                val number = "${w["page"]} ${w.number(i + 1)} ${w["of"]} ${w.number(total)}"
                val width = fonts.width(number, 8f, false)
                raw(number, if (w.rtl) LEFT else LEFT + WIDTH - width, 32f, 8f, false, GREY)
                if (draft != null) {
                    s.saveGraphicsState()
                    s.setGraphicsStateParameters(PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = 0.18f })
                    val size = 44f
                    val length = fonts.width(draft, size, true).coerceAtLeast(1f)
                    val fit = size * minOf(1f, 720f / length)
                    val half = fonts.width(draft, fit, true) / 2
                    glyphs(draft, fit, true, Color(0xB0, 0x20, 0x20), Matrix.getRotateInstance(Math.toRadians(52.0), 0f, 0f).let { m ->
                        Matrix(m.scaleX, m.shearY, m.shearX, m.scaleY, 297f - half * m.scaleX, 421f - half * m.shearY)
                    })
                    s.restoreGraphicsState()
                }
            }
        }
        stream = null
    }

    override fun close() { stream?.close(); stream = null }

    private fun box(x: Float, bottom: Float, width: Float, height: Float, fill: Color?) {
        val s = stream!!
        if (fill != null) { s.setNonStrokingColor(fill); s.addRect(x, bottom, width, height); s.fill() }
        s.setStrokingColor(LINE); s.setLineWidth(0.5f); s.addRect(x, bottom, width, height); s.stroke()
    }

    /** Within [width] from [left]: from its right edge in an Arabic document. */
    private fun draw(text: String, left: Float, width: Float, baseline: Float, size: Float, bold: Boolean, color: Color, x: Float = left) =
        raw(text, if (w.rtl) x + width - fonts.width(text, size, bold) else x, baseline, size, bold, color)

    private fun raw(text: String, x: Float, baseline: Float, size: Float, bold: Boolean, color: Color) {
        if (text.isNotEmpty()) glyphs(text, size, bold, color, Matrix.getTranslateInstance(x, baseline))
    }

    private fun glyphs(text: String, size: Float, bold: Boolean, color: Color, at: Matrix) {
        val s = stream!!
        s.beginText()
        s.setNonStrokingColor(color)
        s.setTextMatrix(at)
        fonts.runs(text, bold, w.rtl).forEach { (font, part) -> s.setFont(font, size); s.showText(part) }
        s.endText()
    }

    private fun clean(text: String): List<String> = text.split('\n').map { line -> line.map { if (it.isISOControl() || it == '\u00A0') ' ' else it }.joinToString("").trimEnd() }

    /** Breaks at spaces, and inside a word only when the word alone is too long. Before the order is turned round. */
    private fun wrap(text: String, size: Float, bold: Boolean, width: Float): List<String> {
        val lines = mutableListOf<String>()
        var line = ""
        fun fits(s: String) = fonts.width(s, size, bold) <= width
        for (word in text.split(' ')) {
            val longer = if (line.isEmpty()) word else "$line $word"
            if (fits(longer)) { line = longer; continue }
            if (line.isNotEmpty()) lines += line
            line = word
            while (!fits(line) && line.length > 1) {
                val cut = (1 until line.length).last { it == 1 || fits(line.take(it)) }
                lines += line.take(cut); line = line.drop(cut)
            }
        }
        return if (line.isEmpty()) lines else lines + line
    }

    internal companion object {
        const val LEFT = 45f
        const val WIDTH = 505f
        const val TOP = 795f
        const val BOTTOM = 52f
        const val BAND = 40f
        const val CELL = 8.5f
        const val LEADING = 1.35f
        const val PAD = 3.5f
        val NAVY = Color(0x1F, 0x3A, 0x5F)
        val PALE = Color(0xEE, 0xF2, 0xF7)
        val GREY = Color(0x66, 0x66, 0x66)
        val LINE = Color(0xB8, 0xC0, 0xCC)
        val GREEN = Color(0xDD, 0xF2, 0xE3)
        val RED = Color(0xF9, 0xD9, 0xD6)
        val AMBER = Color(0xFF, 0xF1, 0xCC)
    }
}
