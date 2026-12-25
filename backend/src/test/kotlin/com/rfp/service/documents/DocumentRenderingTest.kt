package com.rfp.service.documents

import com.rfp.service.MatchReason
import com.rfp.service.matching.Answer
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DocumentRenderingTest {
    private fun rows(bytes: ByteArray, header: String): List<Map<String, String>> = XSSFWorkbook(bytes.inputStream()).use { wb -> table(wb.getSheetAt(0), header) }
    private fun table(sheet: Sheet, header: String): List<Map<String, String>> {
        val top = sheet.first { it.getCell(0)?.toString() == header }
        return ((top.rowNum + 1)..sheet.lastRowNum).mapNotNull(sheet::getRow).map { r -> top.associate { it.stringCellValue to (r.getCell(it.columnIndex)?.toString() ?: "") } }
    }

    private fun words(bytes: ByteArray) = XWPFDocument(bytes.inputStream()).use { doc -> doc.paragraphs.map { it.text } + doc.tables.flatMap { t -> t.rows.flatMap { r -> r.tableCells.map { it.text } } } }

    @Test
    fun `the quote leaves the price to a person and adds up what they fill in`() {
        val d = Dossiers.dossier()
        XSSFWorkbook(QuoteWorkbook.render(d, Dossiers.issue(d)).inputStream()).use { wb ->
            val sheet = wb.getSheetAt(0)
            val top = sheet.first { it.getCell(0)?.toString() == "Item" }
            val col = top.associate { it.stringCellValue to it.columnIndex }
            val lines = (1..4).map { sheet.getRow(top.rowNum + it) }
            assertThat(lines).allSatisfy { row ->
                val price = row.getCell(col.getValue("Unit price"))
                assertThat(price.cellType).isEqualTo(CellType.BLANK)
                assertThat((price.cellStyle as XSSFCellStyle).fillForegroundColorColor.argbHex).isEqualTo("FFFFFF00")
            }
            val formulas = wb.creationHelper.createFormulaEvaluator()
            val total = sheet.getRow(top.rowNum + 5).getCell(col.getValue("Total"))
            assertThat(formulas.evaluate(total).numberValue).isZero()
            lines[0].getCell(col.getValue("Unit price")).setCellValue(10.5)
            lines[1].getCell(col.getValue("Unit price")).setCellValue(2.0)
            formulas.clearAllCachedResultValues()
            assertThat(formulas.evaluate(total).numberValue).isEqualTo(24 * 10.5 + 2.5 * 2)
            assertThat(sheet.dataValidations.single().validationConstraint.explicitListValues).containsExactly("Offer", "Offer alternative", "No bid")
            assertThat(sheet.paneInformation.isFreezePane).isTrue()
        }
    }

    @Test
    fun `the quote says for every line what is offered, what is open and what else is needed`() {
        val d = Dossiers.dossier()
        val (good, bad, missing, unquoted) = rows(QuoteWorkbook.render(d, Dossiers.issue(d)), "Item")
        assertThat(good).containsEntry("Compliance", "Compliant").containsEntry("Make and part number", "Schneider NSX100F").containsEntry("Decision", "Offer")
            .containsEntry("Alternatives", "T1N Breaker T1 (Deviation)").containsEntry("Also needed", "RH-100\nXX-9 (not offered by the chosen suppliers)").containsEntry("Flags", "")
            .containsEntry("As printed in the tender", "1.1 | MCCB 4P 100A 25kA | 24 | nos")
        assertThat(bad["Deviations and open points"]).isEqualTo("Breaking capacity: Offered 25 kA, below the required ≥ 50 kA.\nDepth: The manufacturer's data on file does not state this.")
        assertThat(bad["Flags"]).isEqualTo("Safety-related deviation")
        assertThat(missing).containsEntry("Product", "No suitable product").containsEntry("Deviations and open points", "The required make is not carried").containsEntry("Qty", "").containsEntry("Decision", "")
        assertThat(missing["Description"]).describedAs("text from a tender is never a formula").isEqualTo("=HYPERLINK(\"http://x\")")
        assertThat(unquoted).containsEntry("Product", "Not quoted").containsEntry("Decision", "No bid")
    }

    @Test
    fun `an old catalog is mentioned wherever its product is, and nowhere else`() {
        fun old(line: DossierLine) = line.copy(product = line.product!!.copy(catalogChecked = java.time.LocalDate.of(2026, 8, 3)))
        val d = Dossiers.dossier(lines = listOf(old(Dossiers.good), Dossiers.deviating))
        val note = "The supplier's catalog was last checked on 03/08/2026"
        assertThat(rows(QuoteWorkbook.render(d, Dossiers.issue(d)), "Item").take(2).map { it["Flags"] }).containsExactly(note, "Safety-related deviation")
        assertThat(rows(ComplianceMatrix.xlsx(d, Dossiers.issue(d)), "Item").map { note in it.getValue("Offered product") }).containsExactly(true, true, false, false)
        assertThat(words(ComplianceMatrix.docx(d, Dossiers.issue(d))).count { note in it }).isEqualTo(1)
        assertThat(SubmittalPack.gapRows(d, Wording("en", "latin")).filter { it.second == note }.map { it.first.lineNo }).containsExactly("1.1")
        assertThat(d.blockers()).describedAs("it is said, and stops nothing").isEmpty()
        assertThat(Dossier.parse(d.toJson())).isEqualTo(d)
        assertThat(Dossiers.dossier().toJson()).describedAs("a fresh catalog leaves earlier revisions as they were").doesNotContain("catalogChecked")
    }

    @Test
    fun `the matrix has a row for every requirement and at least one for every line`() {
        val d = Dossiers.dossier()
        val matrix = rows(ComplianceMatrix.xlsx(d, Dossiers.issue(d)), "Item")
        assertThat(matrix.map { it["Item"] to it["Compliance"] }).containsExactly("1.1" to "Compliant", "1.1" to "Compliant", "1.2" to "Deviation", "1.2" to "Cannot be confirmed", "1.3" to "Not offered", "1.4" to "Not offered")
        assertThat(matrix[2]).containsEntry("Required", "≥ 50 kA").containsEntry("Offered", "25 kA").containsEntry("Source", "catalog.pdf, p. 12")
        assertThat(matrix[3]).containsEntry("Offered", "-").containsEntry("Source", "")
        val word = words(ComplianceMatrix.docx(d, Dossiers.issue(d)))
        assertThat(word).contains("Compliance and deviation matrix", "Project: Hospital extension", "MCCB 4P 100A 25kA", "Offered 25 kA, below the required ≥ 50 kA.", "The required make is not carried", "Not quoted")
        assertThat(word).noneMatch { it.contains("DRAFT") }
    }

    @Test
    fun `an Arabic document runs right to left and keeps part numbers readable`() {
        val d = Dossiers.dossier("ar", "arabic")
        XSSFWorkbook(QuoteWorkbook.render(d, Dossiers.issue(d)).inputStream()).use { wb ->
            val sheet = wb.getSheetAt(0)
            assertThat(sheet.isRightToLeft).isTrue()
            val row = sheet.getRow(sheet.first { it.getCell(0)?.toString() == "البند" }.rowNum + 1)
            assertThat(row.getCell(2).numericCellValue).describedAs("still a number, shown in the other digits").isEqualTo(24.0)
            assertThat(row.getCell(2).cellStyle.dataFormatString).startsWith("[$-2000401]")
        }
        XWPFDocument(ComplianceMatrix.docx(d, Dossiers.issue(d)).inputStream()).use { doc ->
            assertThat(doc.tables[0].ctTbl.tblPr.isSetBidiVisual).isTrue()
            assertThat(doc.paragraphs.filter { it.text.isNotEmpty() }).allSatisfy { assertThat(it.ctp.pPr.isSetBidi).isTrue() }
            val cell = doc.tables[0].rows.flatMap { it.tableCells }.first { it.text.startsWith("قاطع تيار MCCB") }.paragraphs[0]
            assertThat(cell.runs.map { it.text() to (it.ctr.rPr.sizeOfRtlArray() > 0) }).containsExactly("قاطع تيار " to true, "MCCB" to false, " بقدرة قطع " to true, "50kA" to false)
            assertThat(doc.paragraphs.map { it.text }).contains("المراجعة: ٢", "التاريخ: ٠٥/٠١/٢٠٢٧")
        }
    }

    @Test
    fun `a sign stays with its value, and spaces go with the sentence`() {
        assertThat(segments("المطلوب ${LRM}≥ 50 kA$LRM.", rtl = true).map { it.text to it.arabic }).containsExactly("المطلوب " to true, "≥ 50 kA" to false, "." to true)
        assertThat(segments("Breaker قاطع, 3P", rtl = false).map { it.text to it.arabic }).containsExactly("Breaker " to false, "قاطع" to true, ", 3P" to false)
        assertThat(segments("", rtl = true).map { it.text }).containsExactly("")
        val english = Dossiers.dossier()
        XWPFDocument(ComplianceMatrix.docx(english, Dossiers.issue(english)).inputStream()).use { doc ->
            val cells = doc.tables[0].rows.flatMap { it.tableCells }.map { it.paragraphs[0] }
            assertThat(cells.filter { it.ctp.pPr?.isSetBidi == true }.map { it.text }).describedAs("only the Arabic sentence").containsExactly("قاطع تيار MCCB بقدرة قطع 50kA")
        }
    }

    @Test
    fun `what keeps it a draft is printed on it`() {
        val untraced = Dossiers.good.copy(lineNo = "9", decided = false, needsReview = true, results = listOf(Dossiers.result("poles", "Poles", "4", "4", Answer.COMPLIANT, source = null)))
        val d = Dossiers.dossier(lines = listOf(Dossiers.good, untraced)).let { it.copy(project = it.project.copy(bidder = " ")) }
        assertThat(d.blockers()).containsExactly(Blocker("details_missing"), Blocker("requirement_in_review", listOf("9")), Blocker("undecided", listOf("9")), Blocker("value_untraced", listOf("9")))
        assertThat(words(ComplianceMatrix.docx(d, Dossiers.issue(d)))).contains("DRAFT - NOT FOR SUBMISSION", "Values without a source on file, items: 9", "No source on file for this value.")
        assertThat(rows(QuoteWorkbook.render(d, Dossiers.issue(d)), "Item")[1]["Flags"]).contains("not confirmed", "no source")
        assertThat(Dossiers.dossier(lines = emptyList()).blockers().map { it.code }).containsExactly("no_lines")
        assertThat(QuoteWorkbook.render(Dossiers.dossier(lines = emptyList()), Dossiers.issue(d))).isNotEmpty()
        assertThat(Dossiers.dossier().blockers()).describedAs("a missing product is said openly, and blocks nothing").isEmpty()
    }

    @Test
    fun `the same snapshot gives the same bytes at any time, and says what it was made from`() {
        val d = Dossiers.dossier("ar", "arabic")
        val snapshot = Snapshot(d, Dossiers.issue(d))
        val again = Snapshot.parse(snapshot.toJson())
        assertThat(again).isEqualTo(snapshot)
        assertThat(again.dossier.hash()).isEqualTo(snapshot.issue.inputHash)
        val makers = listOf(QuoteWorkbook::render, ComplianceMatrix::xlsx, ComplianceMatrix::docx)
        val first = makers.map { it(snapshot.dossier, snapshot.issue) }
        Thread.sleep(2100)      // a zip entry's time has a resolution of two seconds
        assertThat(makers.map { it(again.dossier, again.issue) }).usingElementComparator { a, b -> if (a.contentEquals(b)) 0 else 1 }.isEqualTo(first)
        XSSFWorkbook(first[0].inputStream()).use { wb ->
            val custom = wb.properties.customProperties
            assertThat(custom.getProperty("Specta-Input-Hash").lpwstr).isEqualTo(d.hash())
            assertThat(custom.getProperty("Specta-Tender-File-Hash").lpwstr).isEqualTo("a".repeat(64))
        }
        assertThat(d.copy(lines = d.lines.dropLast(1)).hash()).isNotEqualTo(d.hash())
    }

    @Test
    fun `there are words for everything the matcher can say`() {
        assertThat(MatchReason.entries.map { "reason.${it.code}" } + listOf("product_missing_attr", "no_attribute_def", "value_not_comparable", "below_requirement", "above_limit", "wrong_value").map { "cause.$it" })
            .allSatisfy { assertThat(Wording.TEXT).containsKey(it) }
        assertThat(Wording.TEXT.values).allSatisfy { (en, ar) -> assertThat(en).isNotBlank(); assertThat(ar.any { it.isArabicLetter() }).isTrue() }
    }
}
