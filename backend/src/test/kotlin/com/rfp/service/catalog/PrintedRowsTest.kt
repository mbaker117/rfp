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

class PrintedRowsTest {

    /** [w] is drawn at [x] and at row [row], counted down from the first row of the table; halves are between two rows. */
    private data class Cell(val x: Float, val row: Double, val w: String)

    private val currents = listOf("16", "20", "25", "32", "40", "50")
    private fun code(block: Int, row: Int) = "1SDA06${block}80${row}R1"

    /**
     * A price list page: current and poles on the left, then a block of order codes with prices per breaking capacity (N, S),
     * explained by a small table further up. Rows are 18 points high.
     * @param ruled draws the lines between the rows; @param extra more words
     */
    private fun page(doc: PDDocument, ruled: Boolean = true, poles: String = "3", prices: List<List<Pair<Double, String>>> = PRICES, letters: Boolean = true, extra: List<Cell> = emptyList(), rightTable: Boolean = false) {
        val page = PDPage().also(doc::addPage)
        PDPageContentStream(doc, page).use { c ->
            fun y(row: Double) = (560 - 18 * row).toFloat()
            fun text(cell: Cell) { c.beginText(); c.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 8f); c.newLineAtOffset(cell.x, y(cell.row)); c.showText(cell.w); c.endText() }
            fun line(row: Double, x0: Float, x1: Float) { c.moveTo(x0, y(row) - 6); c.lineTo(x1, y(row) - 6); c.stroke() }
            if (letters) {
                listOf(Cell(200f, -8.0, "Icu"), Cell(150f, -7.0, "N"), Cell(200f, -7.0, "36kA"), Cell(150f, -6.0, "S"), Cell(200f, -6.0, "50kA")).forEach(::text)
                (-8..-6).forEach { line(it.toDouble(), 145f, 260f) }
                listOf(Cell(190f, -2.2, "N"), Cell(340f, -2.2, "S")).forEach(::text)
            }
            listOf(Cell(50f, -1.0, "In (A)"), Cell(100f, -1.0, "Poles")).forEach(::text)
            for (b in 0..1) listOf(Cell(150f + 150 * b, -1.0, "Ordering code"), Cell(230f + 150 * b, -1.0, "L.P.")).forEach(::text)
            // Column by column, which is what parts a row in the text.
            currents.forEachIndexed { i, a -> text(Cell(50f, i.toDouble(), a)) }
            text(Cell(105f, 2.5, poles))
            for (b in 0..1) { currents.indices.forEach { text(Cell(150f + 150 * b, it.toDouble(), code(b + 1, it))) }; prices[b].forEach { (row, p) -> text(Cell(230f + 150 * b, row, p)) } }
            extra.forEach(::text)
            listOf(-1.0, currents.size - 1.0).forEach { line(it, 45f, 430f) }
            if (ruled) for (i in 0 until currents.size - 1) {
                line(i.toDouble(), 45f, 90f)
                for (b in 0..1) { line(i.toDouble(), 145f + 150 * b, 225f + 150 * b); if (i == 3) line(i.toDouble(), 225f + 150 * b, 270f + 150 * b) }
            }
            if (rightTable) {
                text(Cell(480f, -1.0, "Material"))
                currents.indices.forEach { text(Cell(480f, it.toDouble(), if (it < 3) "Steel" else "Brass")); line(it.toDouble(), 475f, 540f) }
            }
        }
    }

    private fun pdf(draw: (PDDocument) -> Unit): ByteArray = PDDocument().use { doc -> draw(doc); ByteArrayOutputStream().also(doc::save).toByteArray() }

    private fun check(pdf: ByteArray, products: List<ParsedProduct>, text: ((Int) -> String)? = null): PrintedRows.Checked = PrintedPages(pdf).use { pages ->
        val printed = com.rfp.service.DocumentParsingService().extractText(pdf, "pdf").split('\u000C').filter { it.isNotBlank() }
        PrintedRows(pages).check(products, printed.mapIndexed { i, t -> i + 1 to (text?.invoke(i + 1) ?: t) })
    }

    private fun breaker(block: Int, row: Int, a: Any?, poles: Any? = 3, ka: Int? = null, price: String? = null, name: String = "Breaker", more: Map<String, Any> = emptyMap()) =
        ParsedProduct("Breaker", name, code(block, row), price?.toBigDecimal(), "INR".takeIf { price != null }, buildMap {
            put("item_no", code(block, row)); a?.let { put("rated_current_a", it) }; poles?.let { put("poles", it) }; ka?.let { put("breaking_capacity_ka", it) }; putAll(more)
        })

    private fun PrintedRows.Checked.all(name: String) = products.map { it.attributes[name] }

    @Test
    fun `a current from the row above is replaced by the one beside the code, in the name too`() {
        // Every row but the first has the current of the row above it.
        val shifted = listOf(16, 16, 20, 25, 32, 40)
        val r = check(pdf { page(it) }, shifted.mapIndexed { i, a -> breaker(1, i, a, name = "Breaker 3-Pole ${a}A") })
        assertThat(r.all("rated_current_a")).containsExactly(16, 20, 25, 32, 40, 50)
        assertThat(r.products.map { it.name }).containsExactlyElementsOf(currents.map { "Breaker 3-Pole ${it}A" })
        assertThat(r.changes).hasSize(5).contains(PrintedRows.Change(code(1, 5), "rated_current_a", 40, 50))
    }

    @Test
    fun `where the text keeps code and current in one line, the model is believed`() {
        val shifted = listOf(16, 16, 20, 25, 32, 40).mapIndexed { i, a -> breaker(1, i, a) }
        val r = check(pdf { page(it) }, shifted) { shifted.joinToString("\n") { p -> "${p.attributes["rated_current_a"]} 3 ${p.mpn}" } }
        assertThat(r.changes).isEmpty()
    }

    @Test
    fun `text and page together overrule a single slip`() {
        val r = check(pdf { page(it) }, listOf(16, 16, 25, 32, 40, 50).mapIndexed { i, a -> breaker(1, i, a) }) { currents.indices.joinToString("\n") { "${currents[it]} ${code(1, it)}" } }
        assertThat(r.changes).containsExactly(PrintedRows.Change(code(1, 1), "rated_current_a", 16, 20))
    }

    @Test
    fun `a table without lines between its rows changes nothing`() {
        assertThat(check(pdf { page(it, ruled = false) }, listOf(16, 16, 20, 25, 32, 40).mapIndexed { i, a -> breaker(1, i, a) }).changes).isEmpty()
    }

    @Test
    fun `a value that stands in no row of the column is left alone`() {
        assertThat(check(pdf { page(it) }, listOf(1.6, 2.0, 2.5, 3.2, 4.0, 5.0).mapIndexed { i, a -> breaker(1, i, a) }).changes).isEmpty()
        // One size for all of them is the frame, whatever unit it has.
        val r = check(pdf { page(it) }, currents.mapIndexed { i, a -> breaker(1, i, a.toInt(), more = mapOf("frame_in_a" to 50)) })
        assertThat(r.all("frame_in_a")).containsOnly(50)
        assertThat(r.changes).isEmpty()
    }

    @Test
    fun `a cell beside all rows gives its number of poles to each, also where a whole block was read wrongly`() {
        val r = check(pdf { page(it) }, currents.mapIndexed { i, a -> breaker(1, i, a.toInt()) } + currents.mapIndexed { i, a -> breaker(2, i, a.toInt(), poles = 4.takeIf { i < 5 }, name = "Breaker 4-Pole") })
        assertThat(r.all("poles")).containsOnly(3)
        assertThat(r.products[7].name).isEqualTo("Breaker 3-Pole")
    }

    @Test
    fun `prices follow the cells of their own block`() {
        val r = check(pdf { page(it) }, currents.mapIndexed { i, a -> breaker(1, i, a.toInt(), price = listOf("8530", null, "12360", null, "12360", null)[i]) } + currents.mapIndexed { i, a -> breaker(2, i, a.toInt(), price = "9310".takeIf { i == 0 }) })
        assertThat(r.products.map { it.price?.toPlainString() }).containsExactly("8530", "8530", "8530", "8530", "12360", "12360", "9310", "9310", "9310", "9310", "13910", "13910")
        assertThat(r.products.map { it.currency }).containsOnly("INR")
    }

    @Test
    fun `the letter over a block decides its breaking capacity`() {
        val turns = listOf(36 to "N", 50 to "S")
        val r = check(pdf { page(it) }, currents.mapIndexed { i, a -> turns[i % 2].let { (ka, l) -> breaker(1, i, a.toInt(), ka = ka, name = "Breaker $l ${ka}kA") } } + currents.mapIndexed { i, a -> breaker(2, i, a.toInt(), ka = 36, name = "Breaker LS/I N") })
        assertThat(r.all("breaking_capacity_ka")).isEqualTo(List(6) { 36 } + List(6) { 50 })
        assertThat(r.products.map { it.name }).isEqualTo(List(6) { "Breaker N 36kA" } + List(6) { "Breaker LS/I S" })
    }

    @Test
    fun `a code printed on two pages is right when one of them says so`() {
        val other = listOf(listOf(1.5 to "9999", 4.5 to "12360"), PRICES[1])
        val both = pdf { page(it); page(it, prices = other) }
        assertThat(check(both, currents.mapIndexed { i, a -> breaker(1, i, a.toInt(), price = if (i < 4) "9999" else "12360") }).changes).isEmpty()
    }

    @Test
    fun `a code in a note under the table is no column of it`() {
        val note = "1SDA055059R1"
        val r = check(pdf { page(it, extra = listOf(Cell(95f, 7.0, note))) }, currents.mapIndexed { i, a -> breaker(1, i, a.toInt(), poles = if (i == 0) 4 else 3) } + ParsedProduct("Part", "Connector", note, null))
        assertThat(r.all("poles").take(6)).containsOnly(3)
    }

    @Test
    fun `the columns after the last code belong to the neighbour`() {
        val r = check(pdf { page(it, rightTable = true) }, currents.mapIndexed { i, a -> breaker(2, i, a.toInt(), more = mapOf("material" to "Steel".takeIf { _ -> i < 5 }.let { m -> m ?: "Brass" })) })
        assertThat(r.changes).isEmpty()
    }

    private companion object { val PRICES = listOf(listOf(1.5 to "8,530", 4.5 to "12,360"), listOf(1.5 to "9,310", 4.5 to "13,910")) }
}
