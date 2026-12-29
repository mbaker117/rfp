package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class SharedPricesTest {

    private val codes = (1..5).map { "1SCA10774${it}R1001" }

    /**
     * Five rows, 20 points each from y=700 down. @param prices by the height they stand at, in rows (0.5 is between the first two)
     * @param full rows after which the line runs under the price column too; @param rows whether rows are ruled at all
     */
    private fun pdf(prices: Map<Double, String>, full: Set<Int>, rows: Boolean = true, thinBoxes: Boolean = false): ByteArray = PDDocument().use { doc ->
        val page = PDPage().also(doc::addPage)
        PDPageContentStream(doc, page).use { c ->
            fun text(x: Float, y: Float, s: String) { c.beginText(); c.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 9f); c.newLineAtOffset(x, y); c.showText(s); c.endText() }
            fun line(y: Float, to: Float) { if (thinBoxes) { c.addRect(100f, y, to - 100f, 0.5f); c.fill() } else { c.moveTo(100f, y); c.lineTo(to, y); c.stroke() } }
            codes.forEachIndexed { i, code -> text(100f, 700f - 20 * i, code) }
            prices.forEach { (row, s) -> text(300f, 700f - (20 * row).toFloat(), s) }
            line(714f, 350f)
            codes.indices.forEach { i -> if (i + 1 in full) line(694f - 20 * i, 350f) else if (rows) line(694f - 20 * i, 250f) }
        }
        ByteArrayOutputStream().also(doc::save).toByteArray()
    }

    private fun prices(pdf: ByteArray, vararg known: Pair<Int, String>): List<String?> = PrintedPages(pdf).use { pages ->
        SharedPrices(pages).fill(codes.mapIndexed { i, code -> ParsedProduct("Fuse", "Fuse", code, known.toMap()[i + 1]?.toBigDecimal(), "INR".takeIf { known.toMap().containsKey(i + 1) }) }, 1..1).map { p -> p.price?.let { "${it.toPlainString()} ${p.currency}" } }
    }

    @Test
    fun `a price in a cell over several rows is the price of each of them`() {
        for (boxes in listOf(false, true))
            assertThat(prices(pdf(mapOf(1.0 to "1,250", 3.5 to "570"), full = setOf(3, 5), thinBoxes = boxes), 2 to "1250", 4 to "570")).containsExactly("1250 INR", "1250 INR", "1250 INR", "570 INR", "570 INR")
    }

    @Test
    fun `a row whose price cell is empty stays without a price`() {
        assertThat(prices(pdf(mapOf(0.0 to "250", 2.0 to "570"), full = setOf(1, 2, 3, 4, 5)), 1 to "250", 3 to "570")).containsExactly("250 INR", null, "570 INR", null, null)
    }

    @Test
    fun `a table without lines between its rows says nothing about shared prices`() {
        assertThat(prices(pdf(mapOf(2.0 to "250"), full = setOf(5), rows = false), 3 to "250")).containsExactly(null, null, "250 INR", null, null)
    }

    @Test
    fun `two prices in one cell, or a word for one, are not shared`() {
        assertThat(prices(pdf(mapOf(1.0 to "250", 3.0 to "570"), full = setOf(5)), 2 to "250", 4 to "570")).containsExactly(null, "250 INR", null, "570 INR", null)
        assertThat(prices(pdf(mapOf(1.0 to "250", 3.5 to "request"), full = setOf(3, 5)), 2 to "250")).containsExactly("250 INR", "250 INR", "250 INR", null, null)
    }
}
