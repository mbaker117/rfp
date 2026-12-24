package com.rfp.service.catalog

import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

/**
 * T0 is the commercial spine (§4.1): identity, `sellable` and price, and the only source allowed to assert any
 * of them. A mis-read price costs money directly, so nothing here is guessed — an unrecognised column is
 * reported and an unrecognised status stays unknown.
 */
class T0PriceListParserTest {

    private val parser = T0PriceListParser()

    /** Builds a price list the way a distributor actually sends one. */
    private fun priceList(
        headers: List<String>,
        rows: List<List<Any?>>,
        preamble: List<String> = emptyList(),
        sheetName: String = "Price List",
    ): ByteArray = XSSFWorkbook().use { wb ->
        val sheet = wb.createSheet(sheetName)
        var r = 0
        preamble.forEach { line -> sheet.createRow(r++).createCell(0).setCellValue(line) }
        val header = sheet.createRow(r++)
        headers.forEachIndexed { c, h -> header.createCell(c).setCellValue(h) }
        rows.forEach { row ->
            val sheetRow = sheet.createRow(r++)
            row.forEachIndexed { c, value ->
                when (value) {
                    null -> {}
                    is Number -> sheetRow.createCell(c).setCellValue(value.toDouble())
                    is Boolean -> sheetRow.createCell(c).setCellValue(value)
                    else -> sheetRow.createCell(c).setCellValue(value.toString())
                }
            }
        }
        ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
    }

    @Test
    fun `a plain price list yields identity, price and currency`() {
        val bytes = priceList(
            headers = listOf("Part Number", "Description", "List Price", "Currency"),
            rows = listOf(
                listOf("C25B3TM250", "ComPacT NSX250B 3P TM250D", 412.50, "JOD"),
                listOf("C16N3TM160", "ComPacT NSX160N 3P TM160D", 298.00, "JOD"),
            ),
        )

        val result = parser.parse(bytes)

        assertThat(result.rows).hasSize(2)
        assertThat(result.rows[0].mpn).isEqualTo("C25B3TM250")
        assertThat(result.rows[0].price).isEqualByComparingTo("412.50")
        assertThat(result.rows[0].currency).isEqualTo("JOD")
        assertThat(result.mpns).containsExactlyInAnyOrder("C25B3TM250", "C16N3TM160")
    }

    @Test
    fun `the header is found under a title block, because real files have one`() {
        val bytes = priceList(
            preamble = listOf("ACME ELECTRICAL SUPPLIES", "Price list effective 1 January 2027", ""),
            headers = listOf("Order Code", "Product Name", "Unit Price"),
            rows = listOf(listOf("C25B3TM250", "MCCB 250A", 412.50)),
        )

        val result = parser.parse(bytes)

        assertThat(result.rows).hasSize(1)
        assertThat(result.rows[0].rowNumber).describedAs("the row number is the one a human would quote").isEqualTo(5)
    }

    @Test
    fun `the many ways a distributor names the part-number column are all recognised`() {
        listOf("MPN", "SKU", "Part No", "Part Number", "Catalogue Number", "Order Code", "Item No", "Model", "Ref")
            .forEach { header ->
                val result = parser.parse(priceList(listOf(header, "Price"), listOf(listOf("X1", 10.0))))

                assertThat(result.rows).describedAs("header '%s'", header).hasSize(1)
                assertThat(result.rows[0].mpn).isEqualTo("X1")
            }
    }

    @Test
    fun `an unrecognised column is reported rather than silently dropped`() {
        val bytes = priceList(
            headers = listOf("Part Number", "List Price", "Shelf Location", "Pallet Qty"),
            rows = listOf(listOf("C25B3TM250", 412.50, "A-14-3", 12)),
        )

        val result = parser.parse(bytes)

        // Silently ignoring a column is how a price list's real price column gets missed when it is named
        // something unexpected; reporting it makes the lexicon's gap visible.
        assertThat(result.unmappedHeaders).contains("Shelf Location", "Pallet Qty")
    }

    @Test
    fun `a row with no part number is skipped with a reason, not dropped quietly`() {
        val bytes = priceList(
            headers = listOf("Part Number", "Description", "List Price"),
            rows = listOf(
                listOf("C25B3TM250", "MCCB", 412.50),
                listOf(null, "SUBTOTAL", 412.50),
                listOf("C16N3TM160", "MCCB", 298.00),
            ),
        )

        val result = parser.parse(bytes)

        assertThat(result.rows).hasSize(2)
        assertThat(result.skipped).hasSize(1)
        assertThat(result.skipped[0]).contains("no part number")
    }

    // ------------------------------------------------------------- sellable

    @Test
    fun `an explicit discontinued status makes a product unsellable`() {
        val bytes = priceList(
            headers = listOf("Part Number", "Status", "List Price"),
            rows = listOf(
                listOf("OLD-1", "Discontinued", 10.0),
                listOf("OLD-2", "Obsolete - do not order", 10.0),
                listOf("OLD-3", "End of life", 10.0),
                listOf("NEW-1", "Active", 10.0),
                listOf("NEW-2", "Available", 10.0),
            ),
        )

        val result = parser.parse(bytes)

        assertThat(result.rows.single { it.mpn == "OLD-1" }.sellable).isFalse()
        assertThat(result.rows.single { it.mpn == "OLD-2" }.sellable).isFalse()
        assertThat(result.rows.single { it.mpn == "OLD-3" }.sellable).isFalse()
        assertThat(result.rows.single { it.mpn == "NEW-1" }.sellable).isTrue()
        assertThat(result.rows.single { it.mpn == "NEW-2" }.sellable).isTrue()
    }

    @Test
    fun `an unrecognised status stays unknown rather than becoming unsellable`() {
        val bytes = priceList(
            headers = listOf("Part Number", "Status", "List Price"),
            rows = listOf(listOf("X1", "Call for availability", 10.0), listOf("X2", "", 10.0)),
        )

        val result = parser.parse(bytes)

        // "We cannot tell" is not "we do not sell it". Reading an unknown status as false would drop the SKU
        // from every match with nothing to show why.
        assertThat(result.rows.single { it.mpn == "X1" }.sellable).isNull()
        assertThat(result.rows.single { it.mpn == "X2" }.sellable).isNull()
    }

    @Test
    fun `a file with no status column says nothing about sellability`() {
        val result = parser.parse(priceList(listOf("MPN", "Price"), listOf(listOf("X1", 10.0))))

        assertThat(result.rows[0].sellable).isNull()
    }

    // ------------------------------------------------------- prices and text

    @Test
    fun `a price written as text is still read`() {
        val bytes = priceList(
            headers = listOf("MPN", "List Price"),
            rows = listOf(listOf("X1", "412.50")),
        )

        assertThat(parser.parse(bytes).rows[0].price).isEqualByComparingTo("412.50")
    }

    @Test
    fun `a part number stored as a number keeps its digits`() {
        // Spreadsheets love turning "5060" into a float. A part number that comes back as "5060.0" matches
        // nothing.
        val bytes = priceList(headers = listOf("MPN", "Price"), rows = listOf(listOf(5060, 10.0)))

        assertThat(parser.parse(bytes).rows[0].mpn).isEqualTo("5060")
    }

    @Test
    fun `a missing price is null, not zero`() {
        val bytes = priceList(
            headers = listOf("MPN", "Description", "List Price"),
            rows = listOf(listOf("X1", "No price given", null)),
        )

        // Zero is a price, and a free product would be quoted at nothing.
        assertThat(parser.parse(bytes).rows[0].price).isNull()
    }

    @Test
    fun `a file with no recognisable part-number column fails with a reason`() {
        val bytes = priceList(
            headers = listOf("Widget", "Thingummy"),
            rows = listOf(listOf("a", "b")),
        )

        val result = parser.parse(bytes)

        assertThat(result.rows).isEmpty()
        assertThat(result.skipped).anySatisfy { assertThat(it).contains("no header row naming a part number") }
    }

    @Test
    fun `a named sheet can be chosen, because workbooks carry several`() {
        XSSFWorkbook().use { wb ->
            wb.createSheet("Notes").createRow(0).createCell(0).setCellValue("read me first")
            val sheet = wb.createSheet("Prices")
            sheet.createRow(0).also { it.createCell(0).setCellValue("MPN"); it.createCell(1).setCellValue("Price") }
            sheet.createRow(1).also { it.createCell(0).setCellValue("X1"); it.createCell(1).setCellValue(10.0) }
            val bytes = ByteArrayOutputStream().also { wb.write(it) }.toByteArray()

            assertThat(parser.parse(bytes, sheetName = "Prices").rows).hasSize(1)
        }
    }
}
