package com.rfp.service.documents

import com.rfp.service.matching.Answer
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.wp.usermodel.HeaderFooterType
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.*
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth
import java.math.BigInteger

/** Requirement by requirement: what was asked, what is offered, and whether that complies (§7, output 2). */
object ComplianceMatrix {

    /** One printed row; a line without requirements still has one, so that no item is missing from the matrix. */
    private data class Entry(val label: String, val required: String, val offered: String, val verdict: Answer?, val verdictText: String, val remark: String, val source: String)

    private fun entries(line: DossierLine, w: Wording): List<Entry> = when {
        line.product == null -> listOf(Entry("", "", "", null, w["not_offered"], if (line.outcome == Outcome.NO_BID) w["no_bid"] else w.reason(line.reason), ""))
        line.results.isEmpty() -> listOf(Entry("", "", "", Answer.UNVERIFIABLE, w["unverifiable"], w["nothing_to_check"], ""))
        else -> line.results.map { Entry(w.label(it), it.required, it.offered ?: "-", it.verdict, w.verdict(it.verdict), w.remark(it), w.source(it.source)) }
    }

    /** The same rows for a company's own template. */
    internal fun values(d: Dossier, w: Wording): List<Map<String, Any?>> = d.lines.flatMap { line ->
        entries(line, w).map { e ->
            mapOf("item" to line.lineNo, "description" to line.description, "product" to w.offered(line), "requirement" to e.label, "required" to e.required, "offered" to e.offered,
                "verdict" to e.verdictText, "remark" to e.remark, "source" to e.source)
        }
    }

    fun xlsx(d: Dossier, issue: Issue): ByteArray {
        val w = Wording(d.project.language, d.project.digits)
        XSSFWorkbook().use { wb ->
            val styles = Styles(wb, w)
            val sheet = wb.createSheet(w["verdict"])
            sheet.isRightToLeft = w.rtl
            val top = sheet.heading(w["matrix"], d, issue, w, styles)
            val columns = listOf("item" to 8, "description" to 40, "offered_product" to 32, "requirement" to 24, "required" to 18, "offered" to 18, "verdict" to 16, "remark" to 40, "source" to 28)
            sheet.createRow(top).let { row -> columns.forEachIndexed { i, (key, width) -> row.createCell(i).apply { setCellValue(w[key]); cellStyle = styles.header }; sheet.setColumnWidth(i, width * 256) } }
            var r = top
            d.lines.forEach { line ->
                entries(line, w).forEach { e ->
                    val row = sheet.createRow(++r)
                    // Item and product are repeated on every row, or a filter on "Deviation" would lose them.
                    listOf(line.lineNo, line.description, w.offered(line), e.label, e.required, e.offered, e.verdictText, e.remark, e.source).forEachIndexed { i, text ->
                        row.createCell(i).apply { setCellValue(text.take(QuoteWorkbook.MAX_CELL)); cellStyle = if (i == 6) styles.verdict(e.verdict) else styles.text }
                    }
                }
            }
            sheet.createFreezePane(1, top + 1)
            sheet.setAutoFilter(CellRangeAddress(top, r.coerceAtLeast(top + 1), 0, columns.size - 1))
            sheet.printSetup.apply { landscape = true; fitWidth = 1; fitHeight = 0 }
            sheet.fitToPage = true
            sheet.repeatingRows = CellRangeAddress(top, top, -1, -1)
            return OfficeFiles.finish(wb, w["matrix"], d, issue)
        }
    }

    fun docx(d: Dossier, issue: Issue): ByteArray {
        val w = Wording(d.project.language, d.project.digits)
        XWPFDocument().use { doc ->
            doc.document.body.addNewSectPr().apply {
                addNewPgSz().apply { orient = STPageOrientation.LANDSCAPE; this.w = BigInteger.valueOf(A4_LONG); h = BigInteger.valueOf(A4_SHORT) }
                addNewPgMar().apply { listOf<(Any) -> Unit>(::setTop, ::setBottom, ::setLeft, ::setRight).forEach { it(BigInteger.valueOf(MARGIN)) } }
            }
            val word = WordText(w)
            footer(doc, d, issue, w, word)
            word.write(doc.createParagraph(), w["matrix"], bold = true, size = 16)
            if (issue.draft) {
                word.write(doc.createParagraph(), w["draft"], bold = true, color = "9C1C1C")
                d.blockers().forEach { word.write(doc.createParagraph(), w.blocker(it), color = "9C1C1C") }
            }
            details(d, issue, w).forEach { (label, value) -> word.write(doc.createParagraph(), "$label: $value") }

            doc.createParagraph()
            val table = doc.createTable(1, WIDTHS.size)
            table.ctTbl.tblPr.apply { if (w.rtl) addNewBidiVisual(); (tblW ?: addNewTblW()).apply { this.w = BigInteger.valueOf(WIDTHS.sum()); type = STTblWidth.DXA } }
            table.getRow(0).apply {
                isRepeatHeader = true
                listOf("item", "requirement", "required", "offered", "verdict", "remark").forEachIndexed { i, key -> cell(this, i, w[key], word, bold = true, color = "FFFFFF", fill = "1F3A5F") }
            }
            d.lines.forEach { line ->
                table.createRow().apply {
                    isCantSplitRow = true
                    cell(this, 0, line.lineNo, word, bold = true, fill = GROUP)
                    cell(this, 1, line.description, word, bold = true, fill = GROUP)
                    cell(this, 4, w.verdict(line.verdict), word, bold = true, fill = fill(line.verdict) ?: GROUP)
                    cell(this, 5, w.offered(line), word, bold = true, fill = GROUP)
                    span(this, 1, 3)
                }
                entries(line, w).forEach { e ->
                    table.createRow().apply {
                        isCantSplitRow = true
                        listOf("", e.label, e.required, e.offered).forEachIndexed { i, text -> cell(this, i, text, word) }
                        cell(this, 4, e.verdictText, word, fill = fill(e.verdict))
                        cell(this, 5, e.remark, word)
                    }
                }
            }
            return OfficeFiles.finish(doc, w["matrix"], d, issue)
        }
    }

    private fun footer(doc: XWPFDocument, d: Dossier, issue: Issue, w: Wording, word: WordText) {
        val p = doc.createFooter(HeaderFooterType.DEFAULT).createParagraph()
        word.write(p, listOfNotNull(d.project.name, "${w["revision"]} ${w.number(issue.revision)}", w["draft"].takeIf { issue.draft }).joinToString("  |  ") + "  |  ", size = 8)
        p.ctp.addNewFldSimple().apply { instr = "PAGE"; addNewR().apply { addNewRPr().addNewSz().`val` = BigInteger.valueOf(16); addNewT().stringValue = "1" } }
    }

    private fun cell(row: XWPFTableRow, i: Int, text: String, word: WordText, bold: Boolean = false, color: String? = null, fill: String? = null) {
        val cell = row.getCell(i)
        cell.setWidth(WIDTHS[i].toString())
        fill?.let(cell::setColor)
        word.write(cell.paragraphs.first(), text, bold, 9, color)
    }

    /** Joins [count] cells from [from], and removes those it covers. */
    private fun span(row: XWPFTableRow, from: Int, count: Int) {
        val pr = row.getCell(from).ctTc.let { it.tcPr ?: it.addNewTcPr() }
        pr.addNewGridSpan().`val` = BigInteger.valueOf(count.toLong())
        row.getCell(from).setWidth(WIDTHS.subList(from, from + count).sum().toString())
        repeat(count - 1) { row.removeCell(from + 1) }
    }

    private fun fill(v: Answer?) = when (v) { Answer.COMPLIANT -> "DDF2E3"; Answer.DEVIATION -> "F9D9D6"; Answer.UNVERIFIABLE -> "FFF1CC"; null -> null }

    private const val GROUP = "EEF2F7"
    private const val A4_LONG = 16838L
    private const val A4_SHORT = 11906L
    private const val MARGIN = 850L
    /** In twentieths of a point; together the width between the margins. */
    private val WIDTHS = listOf(900L, 3200L, 2300L, 2300L, 1900L, 4538L)
}

/** Writes text into Word so that both directions read correctly (§7: RTL-safe runs). */
internal class WordText(private val w: Wording) {
    fun write(p: XWPFParagraph, text: String, bold: Boolean = false, size: Int = 10, color: String? = null) {
        val pr = p.ctp.let { it.pPr ?: it.addNewPPr() }
        // An Arabic sentence in an English document still runs from right to left.
        val rtl = w.rtl || text.firstOrNull { it.isLetter() }?.isArabicLetter() == true
        if (rtl && !pr.isSetBidi) pr.addNewBidi()
        p.spacingAfter = 40
        // The end of the paragraph has a size too, and an empty cell is as tall as that.
        (pr.rPr ?: pr.addNewRPr()).let { if (it.sizeOfSzArray() == 0) it.addNewSz().`val` = BigInteger.valueOf(size * 2L) }
        segments(text, rtl).forEach { segment ->
            val run = p.createRun()
            run.isBold = bold
            run.fontSize = size
            color?.let(run::setColor)
            val rpr = run.ctr.let { it.rPr ?: it.addNewRPr() }
            (if (rpr.sizeOfRFontsArray() > 0) rpr.getRFontsArray(0) else rpr.addNewRFonts()).apply { ascii = FONT; hAnsi = FONT; cs = FONT }
            if (segment.arabic) {
                rpr.addNewRtl()
                if (bold) rpr.addNewBCs()
                rpr.addNewSzCs().`val` = BigInteger.valueOf(size * 2L)
            }
            segment.text.split('\n').forEachIndexed { i, part -> if (i > 0) run.addBreak(); run.setText(part) }
        }
    }

    private companion object { const val FONT = "Arial" }
}
