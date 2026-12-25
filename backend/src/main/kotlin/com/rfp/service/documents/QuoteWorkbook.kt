package com.rfp.service.documents

import com.rfp.service.matching.Answer
import org.apache.poi.ss.usermodel.*
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.ss.util.CellRangeAddressList
import org.apache.poi.ss.util.CellReference
import org.apache.poi.xssf.usermodel.XSSFCellStyle
import org.apache.poi.xssf.usermodel.XSSFColor
import org.apache.poi.xssf.usermodel.XSSFSheet
import org.apache.poi.xssf.usermodel.XSSFWorkbook

/** Cell styles both workbooks use. */
internal class Styles(private val wb: XSSFWorkbook, private val w: Wording) {
    private fun style(change: XSSFCellStyle.() -> Unit): XSSFCellStyle = wb.createCellStyle().apply {
        verticalAlignment = VerticalAlignment.TOP; wrapText = true
        listOf<(BorderStyle) -> Unit>(::setBorderTop, ::setBorderBottom, ::setBorderLeft, ::setBorderRight).forEach { it(BorderStyle.HAIR) }
        change()
    }
    private fun XSSFCellStyle.fill(rgb: Int) {
        setFillForegroundColor(XSSFColor(byteArrayOf((rgb shr 16).toByte(), (rgb shr 8).toByte(), rgb.toByte()), null)); fillPattern = FillPatternType.SOLID_FOREGROUND
    }

    val title: XSSFCellStyle = wb.createCellStyle().apply { setFont(wb.createFont().apply { bold = true; fontHeightInPoints = 14 }) }
    val warning: XSSFCellStyle = wb.createCellStyle().apply { setFont(wb.createFont().apply { bold = true; color = IndexedColors.DARK_RED.index }) }
    val header = style { fill(0x1F3A5F); setFont(wb.createFont().apply { bold = true; color = IndexedColors.WHITE.index }) }
    val text = style { }
    val quantity = style { dataFormat = wb.createDataFormat().getFormat(w.excelInteger) }
    val money = style { dataFormat = wb.createDataFormat().getFormat("#,##0.000") }
    /** Yellow and empty: only a person fills it. */
    val price = style { dataFormat = wb.createDataFormat().getFormat("#,##0.000"); fill(0xFFFF00) }
    private val compliant = style { fill(0xDDF2E3) }
    private val deviation = style { fill(0xF9D9D6) }
    private val unsure = style { fill(0xFFF1CC) }

    fun verdict(v: Answer?) = when (v) { Answer.COMPLIANT -> compliant; Answer.DEVIATION -> deviation; Answer.UNVERIFIABLE -> unsure; null -> text }
}

/** Title, project and draft notice; returns the first free row. */
internal fun XSSFSheet.heading(title: String, d: Dossier, issue: Issue, w: Wording, styles: Styles): Int {
    var r = 0
    createRow(r++).createCell(0).apply { setCellValue(title); cellStyle = styles.title }
    if (issue.draft) {
        createRow(r++).createCell(0).apply { setCellValue(w["draft"]); cellStyle = styles.warning }
        d.blockers().forEach { createRow(r++).createCell(0).setCellValue(w.blocker(it)) }
    }
    details(d, issue, w).forEach { (label, value) -> createRow(r++).createCell(0).setCellValue("$label: $value") }
    return r + 1
}

/** What stands at the top of every document. */
internal fun details(d: Dossier, issue: Issue, w: Wording): List<Pair<String, String>> = listOfNotNull(
    d.project.name?.let { w["project"] to it }, d.project.reference?.let { w["reference"] to it }, d.project.client?.let { w["client"] to it },
    d.project.consultant?.let { w["consultant"] to it }, d.project.bidder?.let { w["bidder"] to it },
    w["tender_file"] to d.tenderFile.file.orEmpty(), w["revision"] to w.number(issue.revision), w["date"] to w.date(issue.date),
)

/**
 * The quote a person prices (§7, output 1). The software never prices: the yellow column is left empty and the totals
 * are formulas that wait for it.
 */
object QuoteWorkbook {
    private enum class Col(val key: String, val width: Int) {
        ITEM("item", 8), DESCRIPTION("description", 45), QTY("qty", 9), UNIT("unit", 8), MPN("make_mpn", 24), PRODUCT("product", 32), VERDICT("verdict", 15),
        DEVIATIONS("deviations", 45), ALTERNATES("alternates", 38), PRICE("unit_price", 13), TOTAL("total", 14), DECISION("decision", 16), ALSO("also_needed", 20),
        FLAGS("flags", 30), PRINTED("as_printed", 45)
    }

    fun render(d: Dossier, issue: Issue): ByteArray {
        val w = Wording(d.project.language, d.project.digits)
        XSSFWorkbook().use { wb ->
            val styles = Styles(wb, w)
            val sheet = wb.createSheet(w["quote"])
            sheet.isRightToLeft = w.rtl
            val top = sheet.heading(w["quote"], d, issue, w, styles)
            sheet.createRow(top).let { row -> Col.entries.forEach { c -> row.createCell(c.ordinal).apply { setCellValue(w[c.key]); cellStyle = styles.header }; sheet.setColumnWidth(c.ordinal, c.width * 256) } }
            d.lines.forEachIndexed { i, line -> write(sheet.createRow(top + 1 + i), line, w, styles) }

            val last = top + d.lines.size
            sheet.createFreezePane(2, top + 1)
            sheet.setAutoFilter(CellRangeAddress(top, last.coerceAtLeast(top + 1), 0, Col.entries.size - 1))
            if (d.lines.isNotEmpty()) {
                val total = sheet.createRow(last + 1)
                total.createCell(Col.PRICE.ordinal).apply { setCellValue(w["total"]); cellStyle = styles.header }
                val column = CellReference.convertNumToColString(Col.TOTAL.ordinal)
                total.createCell(Col.TOTAL.ordinal).apply { cellFormula = "SUM($column${top + 2}:$column${last + 1})"; cellStyle = styles.money }
                val help = sheet.dataValidationHelper
                val choices = help.createExplicitListConstraint(DECISIONS.map { w[it] }.toTypedArray())
                sheet.addValidationData(help.createValidation(choices, CellRangeAddressList(top + 1, last, Col.DECISION.ordinal, Col.DECISION.ordinal)).apply { showErrorBox = true })
            }
            sheet.printSetup.apply { paperSize = PrintSetup.A3_PAPERSIZE; landscape = true; fitWidth = 1; fitHeight = 0 }
            sheet.fitToPage = true
            sheet.repeatingRows = CellRangeAddress(top, top, -1, -1)
            return OfficeFiles.finish(wb, w["quote"], d, issue)
        }
    }

    /** What the quote says about a line; also what a company's own template can ask for. */
    internal fun values(line: DossierLine, w: Wording): Map<String, Any?> = mapOf(
        "item" to line.lineNo, "description" to line.description,
        // Left empty when the tender states none: a zero would look like an answer.
        "qty" to (line.qty ?: ""), "unit" to line.unit.orEmpty(),
        "make_mpn" to line.product?.let { listOfNotNull(it.make, it.mpn).joinToString(" ") }.orEmpty(), "product" to (line.product?.name ?: w.outcome(line)),
        "verdict" to w.verdict(line.verdict),
        "deviations" to if (line.product == null) w.reason(line.reason).takeIf { line.outcome == Outcome.NOT_FOUND }.orEmpty() else open(line, w),
        "alternates" to line.alternates.joinToString("\n") { a -> listOfNotNull(a.mpn, a.name).joinToString(" ") + (a.verdict?.let { " (${w.verdict(it)})" } ?: "") },
        "decision" to if (!line.decided) "" else when (line.outcome) { Outcome.PRODUCT -> w["decision.offer"]; Outcome.NO_BID -> w["decision.no_bid"]; Outcome.NOT_FOUND -> "" },
        "also_needed" to line.accessories.joinToString("\n") { w.accessory(it) }, "flags" to (flags(line).map { w["flag.$it"] } + listOfNotNull(w.stale(line))).joinToString("\n"), "as_printed" to line.rawText,
    )

    private fun write(row: Row, line: DossierLine, w: Wording, styles: Styles) {
        val values = values(line, w)
        Col.entries.forEach { c ->
            val cell = row.createCell(c.ordinal).apply { cellStyle = styles.text }
            when (c) {
                Col.QTY -> { line.qty?.let { cell.setCellValue(it.toDouble()) }; cell.cellStyle = styles.quantity }
                Col.PRICE -> cell.cellStyle = styles.price
                Col.TOTAL -> {
                    val (qty, price) = listOf(Col.QTY, Col.PRICE).map { CellReference(row.rowNum, it.ordinal).formatAsString() }
                    cell.cellFormula = "IF(OR($price=\"\",$qty=\"\"),\"\",$qty*$price)"; cell.cellStyle = styles.money
                }
                else -> { cell.setCellValue(values.getValue(c.key).toString().take(MAX_CELL)); if (c == Col.VERDICT) cell.cellStyle = styles.verdict(line.verdict) }
            }
        }
    }

    private fun open(line: DossierLine, w: Wording): String =
        line.results.filter { it.verdict != Answer.COMPLIANT }.joinToString("\n") { "${w.label(it)}: ${w.remark(it)}" }.ifEmpty { if (line.results.isEmpty()) w["nothing_to_check"] else "" }

    internal fun flags(line: DossierLine): List<String> = listOfNotNull(
        "review".takeIf { line.needsReview }, "undecided".takeIf { !line.decided }, "withdrawn".takeIf { line.product?.withdrawn == true },
        "safety".takeIf { line.results.any { it.safety && it.verdict == Answer.DEVIATION } }, "untraced".takeIf { line.results.any { it.untraced } },
    )

    private val DECISIONS = listOf("decision.offer", "decision.alternative", "decision.no_bid")
    /** Excel refuses a longer cell. */
    internal const val MAX_CELL = 32_000
}
