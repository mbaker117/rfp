package com.rfp.service.tender

import com.rfp.service.UnsupportedFileTypeException
import com.rfp.service.catalog.DocumentTriage
import org.apache.pdfbox.Loader
import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.ss.usermodel.SheetVisibility
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.ss.util.CellReference
import org.apache.poi.ss.util.NumberToTextConverter
import org.apache.poi.xwpf.usermodel.IBodyElement
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.apache.poi.xwpf.usermodel.XWPFTableCell
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Stages E1 and E2 of §5.1: work out what the file is and read its structure, with no model involved. The result is a
 * list of numbered rows, each with an anchor; interpretation starts from those and has to account for all of them.
 */
@Service
class TenderStructureParser {

    /** [scans] reads the pages that hold a picture instead of text; without it they are reported as unread. */
    fun parse(bytes: ByteArray, fileType: String, scans: ScanReader? = null): TenderStructure = when (sniff(bytes) ?: fileType.lowercase()) {
        "pdf" -> pdf(bytes, scans)
        "xlsx", "xls" -> spreadsheet(bytes)
        "docx" -> docx(bytes)
        "doc" -> doc(bytes)
        else -> throw UnsupportedFileTypeException(fileType)
    }

    /** What the bytes are, whatever the name says: an .xls renamed .xlsx is common. Null when nothing is recognised. */
    internal fun sniff(bytes: ByteArray): String? = when {
        startsWith(bytes, 0x25, 0x50, 0x44, 0x46) -> "pdf"
        startsWith(bytes, 0x50, 0x4B, 0x03, 0x04) -> ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.take(MAX_ZIP_ENTRIES).firstNotNullOfOrNull { entry ->
                when {
                    entry.name.startsWith("xl/") -> "xlsx"
                    entry.name.startsWith("word/") -> "docx"
                    else -> null
                }
            }
        }
        startsWith(bytes, 0xD0, 0xCF, 0x11, 0xE0) -> {
            val names = org.apache.poi.poifs.filesystem.POIFSFileSystem(ByteArrayInputStream(bytes)).use { it.root.entryNames.toSet() }
            when {
                "WordDocument" in names -> "doc"
                "Workbook" in names || "Book" in names -> "xls"
                else -> null
            }
        }
        else -> null
    }

    private fun startsWith(bytes: ByteArray, vararg magic: Int) =
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it].toByte() }

    // ------------------------------------------------------------------ PDF

    private fun pdf(bytes: ByteArray, scans: ScanReader?): TenderStructure {
        val profile = DocumentTriage.profile(bytes)
        profile.error?.let { throw IllegalArgumentException("The tender $it") }
        val (vision, rest) = profile.pages.partition { it.route == DocumentTriage.Route.T4_VISION }
        // Triage calls a page with a few words and no picture furniture, which is right for a catalog. In a tender
        // those few words can be the last line of a bill, so any text is read.
        val readable = rest.filter { it.characters > 0 }.map { it.page }

        val rows = TableRows()
        val unread = mutableListOf<Int>()
        var reason: String? = null
        Loader.loadPDF(bytes).use { document ->
            val text = PdfLineReader().read(document, readable)
                .filter { page -> Garble.score(page.rows.flatMap { it.cells }.joinToString(" ")) <= Garble.PAGE_LIMIT }
                .associate { it.number to it.rows }
            val pictures = (vision.map { it.page } + (readable - text.keys)).toSet()
            // In page order, scanned or not: an item can start on one page and end on the next.
            (text.keys + pictures).sorted().forEach { number ->
                val page = text[number] ?: when (val scan = scans?.read(document, number)) {
                    is PageScan.Read -> scan.rows
                    is PageScan.Failed -> null.also { reason = scan.reason }
                    null -> null.also { reason = "they have no text layer" }
                }
                if (page == null) unread += number else rows.grid(page, exactColumns = false)
            }
        }
        return TenderStructure("pdf", rows.all, unread, profile.pageCount, reason)
    }

    // ---------------------------------------------------------- spreadsheets

    private fun spreadsheet(bytes: ByteArray): TenderStructure = WorkbookFactory.create(ByteArrayInputStream(bytes)).use { book ->
        val rows = TableRows()
        val formatter = DataFormatter().apply { setUseCachedValuesForFormulaCells(true) }
        book.forEachIndexed { sheetIndex, sheet ->
            rows.forgetHeading()
            val sheetHidden = book.getSheetVisibility(sheetIndex) != SheetVisibility.VISIBLE
            val present = sheet.filter { row -> row.any { text(it, formatter).isNotBlank() } }
            val width = present.maxOfOrNull { it.lastCellNum.toInt() } ?: return@forEachIndexed
            val gridIndex = present.withIndex().associate { (i, row) -> row.rowNum to i }
            val merges = sheet.mergedRegions.filter { it.lastRow > it.firstRow }

            rows.grid(present.map { row ->
                val cells = (0 until width).map { column -> row.getCell(column)?.let { text(it, formatter) }.orEmpty() }
                val first = cells.indexOfFirst { it.isNotBlank() }
                GridRow(
                    cells = cells,
                    anchor = RowAnchor(sheet = sheet.sheetName, cell = CellReference.convertNumToColString(first) + (row.rowNum + 1)),
                    hidden = sheetHidden || row.zeroHeight,
                    mergedFrom = merges.filter { row.rowNum in (it.firstRow + 1)..it.lastRow }
                        .mapNotNull { region -> gridIndex[region.firstRow]?.let { region.firstColumn to it } }.toMap(),
                )
            })
        }
        TenderStructure("xlsx", rows.all)
    }

    /**
     * What the cell shows, unless showing it loses precision. "4.10" typed as a number has to stay "4.10", because it
     * is an item number; 2.5 displayed as "3" has to be 2.5, because it is a quantity.
     */
    private fun text(cell: Cell, formatter: DataFormatter): String {
        val shown = formatter.formatCellValue(cell).trim()
        val type = if (cell.cellType == CellType.FORMULA) cell.cachedFormulaResultType else cell.cellType
        if (type != CellType.NUMERIC || DateUtil.isCellDateFormatted(cell) || '%' in shown) return shown
        val exact = NumberToTextConverter.toText(cell.numericCellValue)
        val same = shown.toBigDecimalOrNull()?.compareTo(exact.toBigDecimalOrNull() ?: return exact) == 0
        return if (same) shown else exact
    }

    // ----------------------------------------------------------------- Word

    private fun docx(bytes: ByteArray): TenderStructure = XWPFDocument(ByteArrayInputStream(bytes)).use { document ->
        val rows = TableRows()
        var tables = 0
        document.bodyElements.forEachIndexed { index, element ->
            when (element) {
                is XWPFParagraph -> rows.paragraph(element.text, RowAnchor(block = index + 1))
                is XWPFTable -> rows.grid(wordTable(element, index + 1, "t${++tables}"))
            }
        }
        TenderStructure("docx", rows.all)
    }

    private fun wordTable(table: XWPFTable, block: Int, tableId: String): List<GridRow> {
        /** Column to the row that started the vertical merge covering it. */
        val open = mutableMapOf<Int, Int>()
        val grid = table.rows.mapIndexed { r, row ->
            val cells = mutableListOf<String>()
            val merged = mutableMapOf<Int, Int>()
            row.tableCells.forEach { cell ->
                val column = cells.size
                val properties = cell.ctTc.tcPr
                val merge = properties?.takeIf { it.isSetVMerge }?.vMerge
                when {
                    merge == null -> open.remove(column)
                    merge.`val` == STMerge.RESTART -> open[column] = r
                    else -> open[column]?.let { merged[column] = it }
                }
                cells += cellText(cell)
                val span = properties?.gridSpan?.`val`?.toInt() ?: 1
                repeat(span - 1) { cells += "" }
            }
            GridRow(cells, RowAnchor(block = block, tableId = tableId, row = r), mergedFrom = merged)
        }
        val width = grid.maxOfOrNull { it.cells.size } ?: 0
        return grid.map { row -> row.copy(cells = row.cells + List(width - row.cells.size) { "" }) }
    }

    /** A cell's own text and that of any table nested in it, which `XWPFTableCell.text` leaves out. */
    private fun cellText(cell: XWPFTableCell): String = cell.bodyElements.mapNotNull { textOf(it) }
        .filter { it.isNotBlank() }.joinToString(" ").replace(WHITESPACE, " ").trim()

    private fun textOf(element: IBodyElement): String? = when (element) {
        is XWPFParagraph -> element.text
        is XWPFTable -> element.rows.joinToString("; ") { row -> row.tableCells.joinToString(" ") { cellText(it) } }
        else -> null
    }

    /** The old binary format, which the .docx reader cannot open at all. */
    private fun doc(bytes: ByteArray): TenderStructure = HWPFDocument(ByteArrayInputStream(bytes)).use { document ->
        val rows = TableRows()
        val range = document.range
        var tables = 0
        var block = 0
        var i = 0
        while (i < range.numParagraphs()) {
            val paragraph = range.getParagraph(i)
            block++
            if (paragraph.isInTable) {
                val table = range.getTable(paragraph)
                val tableId = "t${++tables}"
                val grid = (0 until table.numRows()).map { r ->
                    val row = table.getRow(r)
                    GridRow((0 until row.numCells()).map { clean(row.getCell(it).text()) }, RowAnchor(block = block, tableId = tableId, row = r))
                }
                val width = grid.maxOfOrNull { it.cells.size } ?: 0
                rows.grid(grid.map { it.copy(cells = it.cells + List(width - it.cells.size) { "" }) })
                i += maxOf(table.numParagraphs(), 1)
            } else {
                rows.paragraph(clean(paragraph.text()), RowAnchor(block = block))
                i++
            }
        }
        TenderStructure("doc", rows.all)
    }

    private fun clean(text: String) = text.replace(CONTROL, " ").replace(WHITESPACE, " ").trim()

    private companion object {
        const val MAX_ZIP_ENTRIES = 2_000
        val WHITESPACE = Regex("""\s+""")
        val CONTROL = Regex("""[\u0000-\u001F]""")
    }
}
