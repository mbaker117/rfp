package com.rfp.service.documents

import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class TemplatesTest {
    private val letter = DossierLetter("First.\n\nSecond, with {{project}} in it.", approved = true, current = true)
    private fun dossier(language: String = "en", lines: List<DossierLine>? = null) =
        Dossiers.dossier(language, if (language == "ar") "arabic" else "latin").let { it.copy(letter = letter, lines = lines ?: it.lines) }

    private fun word(vararg paragraphs: String, more: (XWPFDocument) -> Unit = {}): ByteArray = XWPFDocument().use { doc ->
        paragraphs.forEach { doc.createParagraph().createRun().setText(it) }
        more(doc)
        ByteArrayOutputStream().also(doc::write).toByteArray()
    }
    private fun excel(build: (XSSFWorkbook) -> Unit): ByteArray = XSSFWorkbook().use { wb -> build(wb); ByteArrayOutputStream().also(wb::write).toByteArray() }
    private fun fill(contract: TemplateContract, bytes: ByteArray, d: Dossier = dossier()) = Templates.fill(contract, bytes, d, Dossiers.issue(d))
    private fun paragraphs(bytes: ByteArray) = XWPFDocument(bytes.inputStream()).use { doc -> doc.paragraphs.map { it.text } }

    @Test
    fun `the samples keep their own contract and can be filled`() {
        TemplateContract.entries.forEach { contract ->
            listOf("en", "ar").forEach { language ->
                val sample = Templates.sample(contract, language)
                assertThat(Templates.problems(contract, sample)).describedAs("$contract $language").isEmpty()
                val filled = fill(contract, sample, dossier(language))
                assertThat(filled).describedAs("the same bytes each time").isEqualTo(fill(contract, sample, dossier(language)))
                val text = if (contract.word) XWPFDocument(filled.inputStream()).use { doc -> doc.paragraphs.joinToString { it.text } + doc.tables.joinToString { it.text } }
                    else XSSFWorkbook(filled.inputStream()).use { wb -> wb.getSheetAt(0).joinToString { r -> r.joinToString { it.toString() } } }
                assertThat(text.replace("{\u200B{project}\u200B}", "")).contains("Hospital extension").doesNotContain("{{").doesNotContain("}}")
            }
        }
    }

    @Test
    fun `a placeholder Word cut into pieces is found, and the text around it keeps its look`() {
        val template = word("{{draft}}", "{{letter}}") { doc ->
            doc.createParagraph().apply {
                createRun().apply { setText("Project: {{pro"); isBold = true }
                createRun().apply { setText("ject"); isItalic = true }
                createRun().setText("}} (")
                createRun().apply { setText("rev {{revision}}/{{ revision }}); end"); isItalic = true }
            }
        }
        XWPFDocument(fill(TemplateContract.LETTER, template).inputStream()).use { doc ->
            val p = doc.paragraphs[2]
            assertThat(p.text).isEqualTo("Project: Hospital extension (rev 2/2); end")
            assertThat(p.runs.first { it.text().contains("Hospital") }.isBold).isTrue()
            assertThat(p.runs.last().isItalic).isTrue()
            assertThat(doc.paragraphs[0].text).describedAs("nothing where a final document has no draft notice").isEmpty()
            assertThat(doc.paragraphs[1].text).describedAs("braces in the letter are words, not placeholders").isEqualTo("First.\n\nSecond, with {\u200B{project}\u200B} in it.")
        }
    }

    @Test
    fun `everything wrong with a template is said at once`() {
        fun problems(contract: TemplateContract, bytes: ByteArray) = Templates.problems(contract, bytes).joinToString(" ")
        assertThat(problems(TemplateContract.LETTER, word("Dear {{client}}, {{price}} {{projekt}}"))).contains("Unknown placeholders: {{price}}, {{projekt}}", "Missing placeholders: {{draft}}, {{letter}}")
        assertThat(problems(TemplateContract.LETTER, word("{{draft}} {{letter}} {{project}"))).contains("not closed")
        assertThat(problems(TemplateContract.LETTER, "hello".toByteArray())).contains("not a Word (.docx) file")
        assertThat(problems(TemplateContract.QUOTE, word("x"))).contains("not an Excel")
        assertThat(problems(TemplateContract.MATRIX_DOCX, word("{{draft}}", "{{item}} {{requirement}} {{required}} {{offered}} {{verdict}}"))).contains("belong in one table row")
        assertThat(problems(TemplateContract.QUOTE, excel { wb -> val s = wb.createSheet(); s.createRow(0).createCell(0).setCellValue("{{draft}} {{item}} {{description}} {{qty}}"); s.createRow(1).createCell(0).setCellValue("{{verdict}} {{deviations}}") })).contains("Only one row may be repeated")
    }

    @Test
    fun `a placeholder in a text box is refused, because it could not be filled`() {
        val template = word("{{draft}} {{letter}}") { doc ->
            val run = doc.createParagraph().createRun()
            val box = """<w:pict xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:v="urn:schemas-microsoft-com:vml"><v:shape><v:textbox><w:txbxContent><w:p><w:r><w:t>{{client}}</w:t></w:r></w:p></w:txbxContent></v:textbox></v:shape></w:pict>"""
            run.ctr.addNewPict().set(org.apache.xmlbeans.XmlObject.Factory.parse(box).selectPath("*")[0])
        }
        assertThat(Templates.problems(TemplateContract.LETTER, template).joinToString()).contains("1 placeholder(s) stand where they cannot be filled")
    }

    @Test
    fun `what the template needs and nobody filled in stops the document`() {
        val template = word("{{draft}}{{letter}}", "{{reference}} {{consultant}} {{client}}")
        val d = dossier().let { it.copy(project = it.project.copy(reference = null, consultant = null)) }
        assertThatThrownBy { fill(TemplateContract.LETTER, template, d) }.isInstanceOf(TemplateException::class.java).hasMessageContaining("\"reference\", \"consultant\"")
        assertThatThrownBy { fill(TemplateContract.LETTER, word("no placeholders")) }.isInstanceOf(TemplateException::class.java)
    }

    @Test
    fun `a draft is marked in a template too`() {
        val d = dossier().let { it.copy(project = it.project.copy(bidder = null)) }
        assertThat(paragraphs(fill(TemplateContract.LETTER, word("{{draft}}", "{{letter}}"), d))[0]).isEqualTo("DRAFT - NOT FOR SUBMISSION")
    }

    @Test
    fun `the matrix row is repeated for every requirement, and what stands around the table stays`() {
        val template = word("{{draft}}", "Before {{project}}") { doc ->
            val table = doc.createTable(3, 5)
            listOf("item", "requirement", "required", "offered", "verdict").forEachIndexed { i, name -> table.getRow(0).getCell(i).text = name; table.getRow(1).getCell(i).text = "{{$name}}" }
            table.getRow(1).getCell(0).color = "FFEEDD"
            table.getRow(2).getCell(0).text = "For {{client}}"
            doc.createParagraph().createRun().setText("After")
        }
        XWPFDocument(fill(TemplateContract.MATRIX_DOCX, template).inputStream()).use { doc ->
            val rows = doc.tables[0].rows.map { r -> r.tableCells.map { it.text } }
            assertThat(rows.map { it[0] }).containsExactly("item", "1.1", "1.1", "1.2", "1.2", "1.3", "1.4", "For Ministry")
            assertThat(rows[3]).containsExactly("1.2", "Breaking capacity", "≥ 50 kA", "25 kA", "Deviation")
            assertThat(doc.tables[0].getRow(4).getCell(0).color).isEqualTo("FFEEDD")
            assertThat(doc.paragraphs.map { it.text }).contains("Before Hospital extension", "After")
        }
    }

    @Test
    fun `an Excel template keeps its formulas working when its row is repeated`() {
        val template = excel { wb ->
            val s = wb.createSheet("Offer")
            s.createRow(0).createCell(0).setCellValue("{{draft}}")
            s.createRow(3).apply { listOf("{{item}}", "{{description}} / {{unit}}", "{{qty}}").forEachIndexed { i, v -> createCell(i).setCellValue(v) }; createCell(3).setCellValue(10.0); createCell(4).cellFormula = "C4*D4"; createCell(5).setCellValue("{{verdict}}{{deviations}}") }
            s.createRow(4).apply { createCell(3).setCellValue("Total {{project}}"); createCell(4).cellFormula = "SUM(E4:E4)" }
            s.createRow(5).createCell(4).cellFormula = "E5*2"
        }
        XSSFWorkbook(fill(TemplateContract.QUOTE, template, dossier(lines = listOf(Dossiers.good, Dossiers.deviating, Dossiers.unquoted))).inputStream()).use { wb ->
            val s = wb.getSheetAt(0)
            assertThat((3..5).map { s.getRow(it).getCell(0).stringCellValue }).containsExactly("1.1", "1.2", "1.4")
            assertThat(s.getRow(3).getCell(2).cellType).isEqualTo(CellType.NUMERIC)
            assertThat(s.getRow(6).getCell(3).stringCellValue).isEqualTo("Total Hospital extension")
            val formulas = wb.creationHelper.createFormulaEvaluator()
            assertThat(formulas.evaluate(s.getRow(6).getCell(4)).numberValue).isEqualTo((24 + 2.5 + 1) * 10)
            assertThat(formulas.evaluate(s.getRow(7).getCell(4)).numberValue).isEqualTo((24 + 2.5 + 1) * 20)
        }
        assertThat(fill(TemplateContract.QUOTE, template, dossier(lines = emptyList()))).isNotEmpty()
    }

    @Test
    fun `an Arabic value in a template runs from right to left, and a part number in it does not`() {
        val d = dossier("ar").let { it.copy(project = it.project.copy(name = "مبنى A-12 الجديد")) }
        XWPFDocument(fill(TemplateContract.LETTER, word("{{draft}}{{letter}}", "{{project}}"), d).inputStream()).use { doc ->
            assertThat(doc.paragraphs[1].runs.filter { it.text().isNotEmpty() }.map { it.text() to (it.ctr.rPr?.let { r -> r.sizeOfRtlArray() > 0 } ?: false) })
                .containsExactly("مبنى " to true, "A-12" to false, " الجديد" to true)
        }
    }

    @Test
    fun `a template saved from one of our own documents can be used`() {
        val d = dossier()
        val first = fill(TemplateContract.LETTER, word("{{draft}}", "{{letter}}"), d)
        val again = XWPFDocument(first.inputStream()).use { doc -> doc.createParagraph().createRun().setText("{{draft}} {{letter}}"); ByteArrayOutputStream().also(doc::write).toByteArray() }
        XWPFDocument(fill(TemplateContract.LETTER, again, d.copy(tenderId = 2)).inputStream()).use { doc ->
            assertThat(doc.properties.customProperties.getProperty("Specta-Input-Hash").lpwstr).isEqualTo(d.copy(tenderId = 2).hash())
        }
    }
}
