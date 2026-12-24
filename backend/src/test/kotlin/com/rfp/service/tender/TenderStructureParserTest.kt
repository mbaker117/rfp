package com.rfp.service.tender

import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.Workbook
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge
import java.io.ByteArrayOutputStream
import java.math.BigDecimal

class TenderStructureParserTest {

    private val parser = TenderStructureParser()
    private val fixtures = FixtureLoader().load().associateBy { it.slug }

    private fun parse(slug: String): TenderStructure {
        val (bytes, ext) = FixtureDocuments.bytesFor(fixtures.getValue(slug).fixture)
        return parser.parse(bytes, ext)
    }

    private fun TenderStructure.item(no: String) = open.single { it.value(ColumnRole.ITEM) == no }

    private fun bytes(book: Workbook) = ByteArrayOutputStream().also { out -> book.use { it.write(out) } }.toByteArray()

    private fun sheet(vararg rows: List<Any?>, change: (org.apache.poi.ss.usermodel.Sheet) -> Unit = {}): ByteArray {
        val book = XSSFWorkbook()
        val sheet = book.createSheet("BOQ")
        rows.forEachIndexed { r, row ->
            val target = sheet.createRow(r)
            row.forEachIndexed { c, v ->
                when (v) {
                    null -> Unit
                    is Number -> target.createCell(c).setCellValue(v.toDouble())
                    else -> target.createCell(c).setCellValue(v.toString())
                }
            }
        }
        change(sheet)
        return bytes(book)
    }

    private val head = listOf("Item", "Description", "Qty", "Unit")

    // ------------------------------------------------------------- fixtures

    @Test
    fun `every fixture item is a row with its quantity read by code`() {
        fixtures.values.filter { it.fixture.requires.isEmpty() }.forEach { fixture ->
            val structure = parse(fixture.slug)
            fixture.expectedLines.forEach { want ->
                val row = structure.open.firstOrNull {
                    it.value(ColumnRole.ITEM)?.let(com.rfp.service.catalog.ValueNormalizer::latinDigits) == want.lineNo
                }
                // 9.7 is printed over three lines, so its quantity is not on the line with its number.
                if (want.lineNo == "9.7") return@forEach
                assertThat(row).describedAs("%s %s", fixture.slug, want.lineNo).isNotNull()
                assertThat(Quantities.parse(row!!.value(ColumnRole.QTY))?.value?.toDouble())
                    .describedAs("%s %s qty", fixture.slug, want.lineNo).isEqualTo(want.qty)
                assertThat(row.value(ColumnRole.UNIT)).isEqualTo(want.qtyUnit)
            }
        }
    }

    @Test
    fun `row ids are unique and in document order`() {
        fixtures.keys.forEach { slug ->
            val rows = parse(slug).rows
            assertThat(rows.map { it.id }).describedAs(slug).isEqualTo((1..rows.size).toList())
        }
    }

    @Test
    fun `a merged class reaches every row beneath it and says where it came from`() {
        val structure = parse("merged-cells")

        val row = structure.item("2.3")
        assertThat(row.evidence).startsWith("MCCB | 2.3")
        assertThat(row.rawText).startsWith("2.3")          // verbatim: the class is not printed on this row
        assertThat(row.inheritsFrom).isEqualTo(structure.item("2.1").id)
        assertThat(structure.item("2.5").inheritsFrom).isEqualTo(structure.item("2.4").id)
        assertThat(row.anchor.toMap()).isEqualTo(mapOf("sheet" to "BOQ-Electrical", "cell" to "B4"))
    }

    @Test
    fun `dittos take the value above, chain by chain, and stop when a value is printed again`() {
        val structure = parse("dittos")

        assertThat(structure.item("1.4").evidence).contains("XLPE/SWA/PVC copper cable").contains("| XLPE |")
        assertThat(structure.item("1.4").inheritsFrom).isEqualTo(structure.item("1.3").id)
        assertThat(structure.item("1.5").inheritsFrom).isNull()
    }

    @Test
    fun `an item split over a page break keeps all its lines, still under the first page's headings`() {
        val rows = parse("page-spanning-table").open
        val start = rows.indexOfFirst { it.cells.first() == "9.7" }

        assertThat(rows[start].anchor.page).isEqualTo(2)
        assertThat(rows[start + 1].rawText).isEqualTo("limit rods and flanged ends to BS 4504")
        assertThat(rows.drop(start).first { it.cells == listOf("6", "No.") }.anchor.page).isEqualTo(3)
        assertThat(rows.single { it.cells.first() == "9.12" }.value(ColumnRole.QTY)).isEqualTo("35")
    }

    @Test
    fun `a watermark is a row of its own and never part of a line`() {
        val rows = parse("stamps-watermarks").rows

        assertThat(rows.filter { it.autoSkip == SkipReason.PAGE_FURNITURE }.map { it.rawText }).contains("DRAFT", "SUPERSEDED")
        assertThat(rows.filter { it.autoSkip == null }).noneMatch { "DRAFT" in it.rawText }
    }

    @Test
    fun `a scanned page is handed on, not read as empty`() {
        val structure = parse("rotated-scan")

        assertThat(structure.visionPages).containsExactly(1)
        val sideways = structure.open.single { it.cells.first() == "11.6" }
        assertThat(sideways.anchor.page).isEqualTo(2)
        assertThat(sideways.anchor.bbox).describedAs("no box on a turned page: it would crop the wrong place").isNull()
    }

    @Test
    fun `a PDF row's box holds that row`() {
        val (bytes, _) = FixtureDocuments.bytesFor(fixtures.getValue("page-spanning-table").fixture)
        val box = parser.parse(bytes, "pdf").open.single { it.cells.first() == "9.3" }.anchor.bbox!!

        org.apache.pdfbox.Loader.loadPDF(bytes).use { document ->
            val page = document.getPage(0)
            val area = org.apache.pdfbox.text.PDFTextStripperByArea()
            area.addRegion("row", java.awt.geom.Rectangle2D.Double(
                box[0] - 1, page.mediaBox.height - box[3] - 1, box[2] - box[0] + 2, box[3] - box[1] + 1))
            area.extractRegions(page)
            assertThat(area.getTextForRegion("row")).contains("9.3", "Butterfly valve").doesNotContain("9.2", "9.4")
        }
    }

    // ----------------------------------------------------------- spreadsheets

    @Test
    fun `price columns are kept out of what a model can see`() {
        val row = parser.parse(sheet(
            listOf("Item", "Description", "Qty", "Unit", "Unit Price", "Amount (JOD)"),
            listOf("1.1", "Gate valve 80 mm", 14, "No.", 77.35, 1082.9),
        ), "xlsx").open.single()

        assertThat(row.rawText).isEqualTo("1.1 | Gate valve 80 mm | 14 | No.")
        assertThat(row.evidence).doesNotContain("77.35", "1082.9")
    }

    @Test
    fun `a specification column named flow rate is not a price`() {
        assertThat(TableHeadings.roleOf("Flow rate")).isEqualTo(ColumnRole.OTHER)
        assertThat(TableHeadings.roleOf("Rate")).isEqualTo(ColumnRole.PRICE)
        assertThat(TableHeadings.roleOf("Unit rate")).isEqualTo(ColumnRole.PRICE)
        assertThat(TableHeadings.roleOf("Rated current")).isEqualTo(ColumnRole.OTHER)
        assertThat(TableHeadings.roleOf("Item type")).isEqualTo(ColumnRole.OTHER)
        assertThat(TableHeadings.roleOf("سعر الوحدة")).isEqualTo(ColumnRole.PRICE)
    }

    @Test
    fun `an item number keeps its zero and a rounded quantity keeps its fraction`() {
        val row = parser.parse(sheet(head, listOf(4.1, "Thermostat", 2.5, "m")) { sheet ->
            val formats = sheet.workbook.creationHelper.createDataFormat()
            fun format(column: Int, pattern: String) {
                sheet.getRow(1).getCell(column).cellStyle = sheet.workbook.createCellStyle().apply { dataFormat = formats.getFormat(pattern) }
            }
            format(0, "0.00"); format(2, "0")
        }, "xlsx").open.single()

        assertThat(row.value(ColumnRole.ITEM)).isEqualTo("4.10")
        assertThat(Quantities.parse(row.value(ColumnRole.QTY))?.value).isEqualByComparingTo("2.5")
    }

    @Test
    fun `a hidden row is read and marked, and a formula gives its value`() {
        val structure = parser.parse(sheet(head, listOf("1", "Cable", 10, "m"), listOf("2", "Tray", null, "m")) { sheet ->
            sheet.getRow(2).createCell(2).cellFormula = "C2*3"
            sheet.workbook.creationHelper.createFormulaEvaluator().evaluateAll()
            sheet.getRow(2).zeroHeight = true
        }, "xlsx")

        assertThat(structure.item("2").hidden).isTrue()
        assertThat(structure.item("2").value(ColumnRole.QTY)).isEqualTo("30")
        assertThat(structure.item("1").hidden).isFalse()
    }

    @Test
    fun `one quantity merged over several rows is not repeated on each`() {
        val structure = parser.parse(sheet(head, listOf("1", "Pump", 2, "Set"), listOf("2", "Its starter", null, "Set")) {
            it.addMergedRegion(CellRangeAddress(1, 2, 2, 2))
        }, "xlsx")

        assertThat(structure.item("2").value(ColumnRole.QTY)).isNull()
        assertThat(structure.item("2").sharedQty).isTrue()
    }

    @Test
    fun `a ditto with nothing above it is reported rather than resolved`() {
        val row = parser.parse(sheet(head, listOf("1", "-do-", 2, "Set")), "xlsx").open.single()

        assertThat(row.unresolvedDitto).isTrue()
        assertThat(row.inheritsFrom).isNull()
    }

    @Test
    fun `a heading repeated further down is accounted for, not offered as an item`() {
        val structure = parser.parse(sheet(head, listOf("1", "Cable", 10, "m"), head, listOf("2", "Tray", 5, "m")), "xlsx")

        assertThat(structure.open.map { it.value(ColumnRole.ITEM) }).containsExactly("1", "2")
        assertThat(structure.rows).hasSize(4)
    }

    @Test
    fun `an old xls is read, even when it is named xlsx`() {
        val book = HSSFWorkbook()
        val sheet = book.createSheet("BOQ")
        listOf(head, listOf("1", "Cable", "10", "m")).forEachIndexed { r, row ->
            sheet.createRow(r).also { target -> row.forEachIndexed { c, v -> target.createCell(c).setCellValue(v) } }
        }

        assertThat(parser.parse(bytes(book), "xlsx").item("1").value(ColumnRole.QTY)).isEqualTo("10")
    }

    // ------------------------------------------------------------------ Word

    @Test
    fun `a Word table keeps vertical merges, and a second table with no headings continues the first`() {
        val document = XWPFDocument()
        fun table(rows: List<List<String>>) = document.createTable(rows.size, rows.first().size).also { t ->
            rows.forEachIndexed { r, row -> row.forEachIndexed { c, v -> t.getRow(r).getCell(c).text = v } }
        }
        val first = table(listOf(listOf("Item", "Type", "Description", "Qty"), listOf("1", "MCCB", "63 A", "4"), listOf("2", "", "100 A", "6")))
        listOf(1 to STMerge.RESTART, 2 to STMerge.CONTINUE).forEach { (r, kind) ->
            first.getRow(r).getCell(1).ctTc.addNewTcPr().addNewVMerge().`val` = kind
        }
        document.createParagraph().createRun().setText("(continued)")
        table(listOf(listOf("3", "Contactor", "25 A", "8")))

        val structure = parser.parse(ByteArrayOutputStream().also { document.write(it) }.toByteArray(), "docx")

        assertThat(structure.item("2").evidence).isEqualTo("2 | MCCB | 100 A | 6")
        assertThat(structure.item("3").value(ColumnRole.QTY)).isEqualTo("8")
        assertThat(structure.item("3").anchor.toMap()).isEqualTo(mapOf("block" to 3, "table_id" to "t2", "row" to 0))
    }

    // ------------------------------------------------------------------- PDF

    @Test
    fun `a page holding one short line is read, not taken for furniture`() {
        val pdf = PDDocument().use { document ->
            val page = PDPage(PDRectangle.A4).also(document::addPage)
            PDPageContentStream(document, page).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 10f)
                stream.newLineAtOffset(40f, 700f)
                stream.showText("9.9 Ball valve 25 mm 60 No.")
                stream.endText()
            }
            ByteArrayOutputStream().also { document.save(it) }.toByteArray()
        }

        assertThat(parser.parse(pdf, "pdf").open.map { it.rawText }).containsExactly("9.9 Ball valve 25 mm 60 No.")
    }

    @Test
    fun `garbled text is recognised, and Arabic is not garbled`() {
        assertThat(Garble.score("(cid:41)(cid:12)(cid:7) valve")).isGreaterThan(Garble.PAGE_LIMIT)
        assertThat(Garble.score("\uE001\uE002\uFFFD\uFFFD ok")).isGreaterThan(Garble.PAGE_LIMIT)
        assertThat(Garble.score("قاطع تيار مصبوب ٤ أقطاب 4 x 16 mm²")).isZero()
    }

    @Test
    fun `quantities are read strictly`() {
        fun value(text: String) = Quantities.parse(text)?.value
        assertThat(value("1,200")).isEqualByComparingTo(BigDecimal(1200))
        assertThat(value("1.500")).isEqualByComparingTo("1.5")
        assertThat(value("٢٫٥")).isEqualByComparingTo("2.5")
        assertThat(Quantities.parse("250 m")).isEqualTo(Quantity(BigDecimal(250), "m"))
        listOf("see note 3", "12,5", "4 x 16", "L.S.", "", "1/2").forEach { assertThat(value(it)).describedAs(it).isNull() }
    }
}
