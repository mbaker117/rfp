package com.rfp.service.documents

import org.apache.poi.ss.usermodel.CellCopyPolicy
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.xssf.usermodel.XSSFCell
import org.apache.poi.xssf.usermodel.XSSFSheet
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.*
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTRow
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream

/** A template that breaks its contract, or a document that cannot fill it. [problems] are for the person who has to fix it. */
class TemplateException(val problems: List<String>) : RuntimeException(problems.joinToString(" "))

/**
 * What a template of one kind may contain (§7: strict placeholder contract). [once] stand anywhere; [perRow] stand
 * together in one table row, which is repeated. [required] must be there, or the document would lose something it may
 * not lose: above all the mark that it is a draft.
 */
enum class TemplateContract(val kind: DocumentKind, val once: Set<String>, val perRow: Set<String>, val required: Set<String>) {
    LETTER(DocumentKind.LETTER, HEAD + "letter", emptySet(), setOf("draft", "letter")),
    MATRIX_DOCX(DocumentKind.MATRIX_DOCX, HEAD, MATRIX_ROW, setOf("draft") + MATRIX_NEEDED),
    MATRIX_XLSX(DocumentKind.MATRIX_XLSX, HEAD, MATRIX_ROW, setOf("draft") + MATRIX_NEEDED),
    QUOTE(DocumentKind.QUOTE, HEAD, QUOTE_ROW, setOf("draft", "item", "description", "qty", "verdict", "deviations"));

    val word: Boolean get() = kind.file.endsWith(".docx")
    val code: String get() = kind.code

    companion object {
        fun of(code: String): TemplateContract = entries.firstOrNull { it.code == code } ?: throw NoSuchElementException("There is no template of kind '$code'")
    }
}

private val HEAD = setOf("draft", "project", "reference", "client", "consultant", "bidder", "signatory", "date", "revision", "tender_file")
private val MATRIX_NEEDED = setOf("item", "requirement", "required", "offered", "verdict")
private val MATRIX_ROW = MATRIX_NEEDED + setOf("description", "product", "remark", "source")
private val QUOTE_ROW = setOf("item", "description", "qty", "unit", "make_mpn", "product", "verdict", "deviations", "alternates", "decision", "also_needed", "flags", "as_printed")

/** Fills a company's own template. Whatever cannot be filled is an error; nothing is left blank in silence. */
object Templates {
    private val PLACEHOLDER = Regex("""\{\{\s*([^{}]*?)\s*}}""")

    /** Everything wrong with [bytes] as a template of this kind; empty when it may be used. */
    fun problems(contract: TemplateContract, bytes: ByteArray): List<String> {
        val found = try { if (contract.word) word(bytes) { scan(it) } else excel(bytes) { scan(it) } } catch (e: TemplateException) { return e.problems }
        val names = found.once + found.rows.flatten()
        return listOfNotNull(
            (found.once.filter { it !in contract.once && it !in contract.perRow } + found.rows.flatten().filter { it !in contract.once && it !in contract.perRow }).distinct().takeIf { it.isNotEmpty() }
                ?.let { "Unknown placeholders: ${it.joinToString { n -> "{{$n}}" }}. Known are ${(contract.once + contract.perRow).joinToString { n -> "{{$n}}" }}." },
            (contract.required - names.toSet()).takeIf { it.isNotEmpty() }?.let { "Missing placeholders: ${it.joinToString { n -> "{{$n}}" }}." },
            found.once.filter { it in contract.perRow }.distinct().takeIf { it.isNotEmpty() }?.let { "These belong in one table row, which is repeated: ${it.joinToString { n -> "{{$n}}" }}." },
            "Only one row may be repeated; ${found.rows.size} contain row placeholders.".takeIf { found.rows.size > 1 },
            "A placeholder is not closed: write {{project}}, with two braces on each side.".takeIf { found.broken },
            "${found.hidden} placeholder(s) stand where they cannot be filled, such as a text box. Move them into the text or a table.".takeIf { found.hidden > 0 },
        )
    }

    fun fill(contract: TemplateContract, bytes: ByteArray, d: Dossier, issue: Issue): ByteArray {
        problems(contract, bytes).takeIf { it.isNotEmpty() }?.let { throw TemplateException(it) }
        val w = Wording(d.project.language, d.project.digits)
        val once = head(d, issue, w)
        val used = (if (contract.word) word(bytes) { scan(it) } else excel(bytes) { scan(it) }).once.toSet()
        used.filter { once[it] == null }.takeIf { it.isNotEmpty() }?.let { missing ->
            throw TemplateException(listOf("The template \"${w[TITLES.getValue(contract)]}\" needs ${missing.joinToString { "\"${it.replace('_', ' ')}\"" }}, and nothing is filled in there."))
        }
        val rows = when (contract) { TemplateContract.LETTER -> emptyList(); TemplateContract.QUOTE -> d.lines.map { QuoteWorkbook.values(it, w) }; else -> ComplianceMatrix.values(d, w) }
        val title = w[TITLES.getValue(contract)]
        return if (contract.word) word(bytes) { doc ->
            WordFiller(w, once, rows).fill(doc)
            OfficeFiles.finish(doc, title, d, issue)
        } else excel(bytes) { wb ->
            ExcelFiller(once, rows).fill(wb)
            OfficeFiles.finish(wb, title, d, issue)
        }
    }

    private val TITLES = mapOf(TemplateContract.LETTER to "letter", TemplateContract.MATRIX_DOCX to "matrix", TemplateContract.MATRIX_XLSX to "matrix", TemplateContract.QUOTE to "quote")

    private fun head(d: Dossier, issue: Issue, w: Wording): Map<String, String?> = mapOf(
        // Empty in a final document, which is the one blank that means something.
        "draft" to if (issue.draft) w["draft"] else "",
        "project" to d.project.name, "reference" to d.project.reference, "client" to d.project.client, "consultant" to d.project.consultant, "bidder" to d.project.bidder,
        "signatory" to d.project.signatory, "date" to w.date(issue.date), "revision" to w.number(issue.revision), "tender_file" to d.tenderFile.file, "letter" to d.letter?.body,
    )

    /** [once]: placeholders outside the repeated row. [rows]: those of each row that has any row placeholder. */
    private class Found(val once: List<String>, val rows: List<List<String>>, val broken: Boolean, val hidden: Int)

    private fun names(text: String) = PLACEHOLDER.findAll(text).map { it.groupValues[1] }.toList()
    private fun broken(text: String) = PLACEHOLDER.replace(text, "").let { "{{" in it || "}}" in it }
    private val ANY_ROW = MATRIX_ROW + QUOTE_ROW

    private fun <T> word(bytes: ByteArray, body: (XWPFDocument) -> T): T = opened("a Word (.docx)") { XWPFDocument(ByteArrayInputStream(bytes)) }.use(body)
    private fun <T> excel(bytes: ByteArray, body: (XSSFWorkbook) -> T): T = opened("an Excel (.xlsx)") { XSSFWorkbook(ByteArrayInputStream(bytes)) }.use(body)
    /** The libraries throw many things at a file that is not what it says. */
    private fun <T> opened(what: String, open: () -> T): T = try { open() } catch (e: Exception) { throw TemplateException(listOf("This is not $what file that can be opened.")) }

    private fun scan(doc: XWPFDocument): Found {
        val rows = tables(doc).flatMap { it.rows }.map { row -> row to row.tableCells.flatMap { c -> c.paragraphs.flatMap { names(own(it)) } } }
        val repeated = rows.filter { (_, names) -> names.any { it in ANY_ROW } }
        val paragraphs = paragraphs(doc)
        val all = paragraphs.flatMap { names(own(it)) }
        val left = all.toMutableList().also { list -> repeated.flatMap { it.second }.forEach(list::remove) }
        return Found(left, repeated.map { it.second }, paragraphs.any { broken(own(it)) }, (inFile(doc) - all.size).coerceAtLeast(0))
    }

    /** Placeholders in the file itself, text boxes included, which the library does not show. */
    private fun inFile(doc: XWPFDocument): Int = java.io.ByteArrayOutputStream().also(doc::write).toByteArray().let { bytes ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.filter { it.name.startsWith("word/") && it.name.endsWith(".xml") }.sumOf {
                // A text box is stored twice, for old and new versions of Word.
                val xml = zip.readBytes().toString(Charsets.UTF_8).replace(Regex("<mc:Fallback>.*?</mc:Fallback>", RegexOption.DOT_MATCHES_ALL), "")
                names(xml.replace("</w:p>", "\n").replace(Regex("<[^>]+>"), "")).size
            }
        }
    }

    private fun scan(wb: XSSFWorkbook): Found {
        val rows = wb.sheetIterator().asSequence().flatMap { it.asSequence() }.map { row -> row.filter { it.cellType == CellType.STRING }.map { it.stringCellValue } }.toList()
        val (repeated, others) = rows.partition { row -> row.any { cell -> names(cell).any { it in ANY_ROW } } }
        return Found(others.flatten().flatMap(::names), repeated.map { row -> row.flatMap(::names) }, rows.flatten().any(::broken), 0)
    }

    private fun tables(doc: XWPFDocument): List<XWPFTable> {
        fun nested(t: XWPFTable): List<XWPFTable> = listOf(t) + t.rows.flatMap { r -> r.tableCells.flatMap { c -> c.tables.flatMap(::nested) } }
        return (doc.tables + doc.headerList.flatMap { it.tables } + doc.footerList.flatMap { it.tables }).flatMap(::nested)
    }

    /** The words of a paragraph that can be changed. The library's own text also has what stands in a text box on it. */
    private fun own(p: XWPFParagraph): String = p.runs.joinToString("", transform = ::own)
    private fun own(run: XWPFRun): String = run.ctr.newCursor().let { c ->
        try {
            generateSequence(c.toFirstChild()) { if (it) c.toNextSibling() else null }.takeWhile { it }.joinToString("") {
                when (c.name.localPart) { "t" -> c.textValue; "tab" -> "\t"; "br", "cr" -> "\n"; else -> "" }
            }
        } finally { c.close() }
    }

    private fun paragraphs(doc: XWPFDocument): List<XWPFParagraph> =
        doc.paragraphs + doc.headerList.flatMap { it.paragraphs } + doc.footerList.flatMap { it.paragraphs } + tables(doc).flatMap { t -> t.rows.flatMap { r -> r.tableCells.flatMap { it.paragraphs } } }

    private class WordFiller(private val w: Wording, private val once: Map<String, String?>, private val rows: List<Map<String, Any?>>) {
        fun fill(doc: XWPFDocument) {
            val pattern = tables(doc).firstNotNullOfOrNull { table ->
                table.rows.indexOfFirst { row -> row.tableCells.any { c -> c.paragraphs.any { p -> names(own(p)).any { it in ANY_ROW } } } }.takeIf { it >= 0 }?.let { table to it }
            }
            val later = pattern?.let { (table, at) -> table.getRow(at).tableCells.flatMap { it.paragraphs } }.orEmpty().toSet()
            paragraphs(doc).filter { it !in later }.forEach { fill(it, once) }
            // Last, because the library loses track of a table whose rows are changed under it.
            pattern?.let { (table, at) -> repeat(table, at) }
        }

        private fun repeat(table: XWPFTable, at: Int) {
            val pattern = table.getRow(at).ctRow.copy() as CTRow
            rows.forEachIndexed { i, values ->
                val copy = table.ctTbl.insertNewTr(at + 1 + i)
                copy.set(pattern)
                XWPFTableRow(copy, table).tableCells.flatMap { it.paragraphs }.forEach { fill(it, once + values) }
            }
            table.ctTbl.removeTr(at)
        }

        /** Word cuts text into runs as it likes, so a placeholder can lie across several. The first one's look is kept. */
        private fun fill(p: XWPFParagraph, values: Map<String, Any?>) {
            while (true) {
                val runs = p.runs.toList()
                val text = runs.map(::own)
                val match = PLACEHOLDER.find(text.joinToString("")) ?: return
                var before = 0
                val starts = text.map { t -> before.also { before += t.length } }
                val first = text.indices.last { starts[it] <= match.range.first && text[it].isNotEmpty() }
                val last = text.indices.last { starts[it] <= match.range.last && text[it].isNotEmpty() }
                val head = text[first].take(match.range.first - starts[first])
                val tail = text[last].drop(match.range.last + 1 - starts[last])
                val value = values[match.groupValues[1]]?.toString() ?: throw TemplateException(listOf("Nothing is known for {{${match.groupValues[1]}}}."))
                val look = runs[first].ctr.rPr?.copy()
                (last downTo first + 1).forEach { p.removeRun(it) }
                write(runs[first], head)
                var at = first + 1
                val rtl = p.ctp.pPr?.isSetBidi == true || w.rtl
                fun add(part: String, arabic: Boolean?) {
                    val run = p.insertNewRun(at++) ?: p.createRun()
                    look?.let { run.ctr.addNewRPr().set(it) }
                    if (arabic != null) {
                        val rpr = run.ctr.rPr ?: run.ctr.addNewRPr()
                        repeat(rpr.sizeOfRtlArray()) { rpr.removeRtl(0) }
                        if (arabic) rpr.addNewRtl()
                    }
                    write(run, part)
                }
                // A value with braces of its own is text and not another placeholder.
                if (value.isNotEmpty()) segments(value.replace("{{", "{\u200B{").replace("}}", "}\u200B}"), rtl).forEach { add(it.text, it.arabic) }
                if (tail.isNotEmpty()) add(tail, null)
            }
        }

        private fun write(run: XWPFRun, text: String) {
            val r = run.ctr
            repeat(r.sizeOfTArray()) { r.removeT(0) }
            repeat(r.sizeOfTabArray()) { r.removeTab(0) }
            repeat(r.sizeOfBrArray()) { r.removeBr(0) }
            Regex("[\n\t]|[^\n\t]+").findAll(text).forEach { when (it.value) { "\n" -> run.addBreak(); "\t" -> run.addTab(); else -> run.setText(it.value) } }
        }
    }

    private class ExcelFiller(private val once: Map<String, String?>, private val rows: List<Map<String, Any?>>) {
        fun fill(wb: XSSFWorkbook) {
            wb.sheetIterator().asSequence().map { it as XSSFSheet }.forEach { sheet ->
                sheet.firstOrNull { row -> row.any { c -> c.cellType == CellType.STRING && names(c.stringCellValue).any { it in ANY_ROW } } }?.let { repeat(sheet, it.rowNum) }
                sheet.forEach { row -> row.forEach { fill(it as XSSFCell, once) } }
            }
            wb.setForceFormulaRecalculation(true)
        }

        private fun repeat(sheet: XSSFSheet, at: Int) {
            val more = rows.size - 1
            if (more > 0) {
                if (sheet.lastRowNum > at) sheet.shiftRows(at + 1, sheet.lastRowNum, more, true, false)
                val policy = CellCopyPolicy.Builder().cellFormula(true).cellStyle(true).cellValue(true).copyHyperlink(true).mergeHyperlink(false).rowHeight(true).condenseRows(false).mergedRegions(true).build()
                (1..more).forEach { sheet.copyRows(at, at, at + it, policy) }
                // A sum over the repeated row alone means a sum over all its copies, as when rows are inserted by hand.
                val own = Regex("""(\$?[A-Z]{1,3}\$?)${at + 1}:(\$?[A-Z]{1,3}\$?)${at + 1}(?!\d)""")
                sheet.filter { it.rowNum !in at..at + more }.flatMap { it.toList() }.filter { it.cellType == CellType.FORMULA && own.containsMatchIn(it.cellFormula) }
                    .forEach { it.cellFormula = own.replace(it.cellFormula) { m -> "${m.groupValues[1]}${at + 1}:${m.groupValues[2]}${at + 1 + more}" } }
            }
            if (rows.isEmpty()) sheet.getRow(at).forEach { if (it.cellType == CellType.STRING && names(it.stringCellValue).isNotEmpty()) it.setBlank() }
            rows.forEachIndexed { i, values -> sheet.getRow(at + i).forEach { fill(it as XSSFCell, once + values) } }
        }

        private fun fill(cell: XSSFCell, values: Map<String, Any?>) {
            if (cell.cellType != CellType.STRING) return
            val text = cell.stringCellValue
            val names = names(text)
            if (names.isEmpty()) return
            val alone = PLACEHOLDER.matchEntire(text.trim())?.let { values[it.groupValues[1]] }
            // A quantity stays a number, so that the template's own formulas can use it.
            if (alone is BigDecimal) return cell.setCellValue(alone.toDouble())
            cell.setCellValue(PLACEHOLDER.replace(text) { m -> (values[m.groupValues[1]] ?: throw TemplateException(listOf("Nothing is known for {{${m.groupValues[1]}}}."))).toString() }.take(QuoteWorkbook.MAX_CELL))
        }
    }

    /** A plain template to start from, which keeps the contract. */
    fun sample(contract: TemplateContract, language: String): ByteArray {
        val w = Wording(language, "latin")
        val heads = HEAD.filter { it != "draft" && it != "signatory" }
        fun label(name: String) = when (name) { "project" -> w["project"]; else -> w[name] }
        if (contract.word) return XWPFDocument().use { doc ->
            val word = WordText(w)
            word.write(doc.createParagraph(), "{{draft}}", bold = true, color = "9C1C1C")
            heads.forEach { word.write(doc.createParagraph(), "${label(it)}: {{$it}}") }
            if (contract == TemplateContract.LETTER) listOf("{{letter}}", w["letter.sincerely"], "{{signatory}}").forEach { word.write(doc.createParagraph(), it, size = 11) }
            else {
                val columns = contract.perRow.toList()
                val table = doc.createTable(2, columns.size)
                if (w.rtl) table.ctTbl.tblPr.addNewBidiVisual()
                columns.forEachIndexed { i, name ->
                    word.write(table.getRow(0).getCell(i).paragraphs[0], w[COLUMN[name] ?: name], bold = true)
                    word.write(table.getRow(1).getCell(i).paragraphs[0], "{{$name}}", size = 9)
                }
            }
            java.io.ByteArrayOutputStream().also(doc::write).toByteArray()
        }
        return XSSFWorkbook().use { wb ->
            val sheet = wb.createSheet("1")
            sheet.isRightToLeft = w.rtl
            sheet.createRow(0).createCell(0).setCellValue("{{draft}}")
            heads.forEachIndexed { i, name -> sheet.createRow(i + 1).apply { createCell(0).setCellValue(label(name)); createCell(1).setCellValue("{{$name}}") } }
            val at = heads.size + 2
            val columns = contract.perRow.toList()
            val (head, row) = sheet.createRow(at) to sheet.createRow(at + 1)
            columns.forEachIndexed { i, name -> head.createCell(i).setCellValue(w[COLUMN[name] ?: name]); row.createCell(i).setCellValue("{{$name}}") }
            if (contract == TemplateContract.QUOTE) {
                fun col(i: Int) = org.apache.poi.ss.util.CellReference.convertNumToColString(i)
                val (qty, price, total) = Triple(col(columns.indexOf("qty")), col(columns.size), col(columns.size + 1))
                head.createCell(columns.size).setCellValue(w["unit_price"]); head.createCell(columns.size + 1).setCellValue(w["total"])
                row.createCell(columns.size)
                row.createCell(columns.size + 1).cellFormula = "IF(OR($price${at + 2}=\"\",$qty${at + 2}=\"\"),\"\",$qty${at + 2}*$price${at + 2})"
                sheet.createRow(at + 2).createCell(columns.size + 1).cellFormula = "SUM($total${at + 2}:$total${at + 2})"
            }
            java.io.ByteArrayOutputStream().also(wb::write).toByteArray()
        }
    }

    private val COLUMN = mapOf("product" to "offered_product")
}
