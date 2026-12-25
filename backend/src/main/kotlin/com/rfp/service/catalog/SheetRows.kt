package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.SpecNumbers
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.apache.poi.ss.util.CellReference
import java.io.ByteArrayInputStream

/** The rows of a spreadsheet, for finding the one a product was read from. */
internal class SheetRows private constructor(private val rows: List<Row>) {

    /** [cells]: text by column. */
    class Row(val sheet: String, val number: Int, val cells: Map<Int, String>) {
        /** The only cell that states [value]; the row when none does, or when several do and picking one would be a guess. */
        fun placeOf(value: Any): CatalogAnchorService.Place {
            val cell = cells.entries.filter { states(it.value, value) }.singleOrNull()
            val anchor = mapOf("sheet" to sheet, "row" to number) + if (cell != null) mapOf("cell" to CellReference.convertNumToColString(cell.key) + number) else emptyMap()
            return CatalogAnchorService.Place(JSON.writeValueAsString(anchor), cell?.value?.take(MAX_SPAN), cell != null)
        }
    }

    private val byText: Map<String, List<Row>> = rows.flatMap { row -> row.cells.values.map { key(it) }.distinct().map { it to row } }.groupBy({ it.first }, { it.second })

    /** The row that holds one of [identifiers] as a cell of its own; of several, the one that states most of [values]. */
    fun find(identifiers: List<String>, values: Collection<Any>): Row? = identifiers.firstNotNullOfOrNull { id ->
        byText[key(id)]?.let { found -> if (found.size == 1) found.single() else found.maxBy { row -> values.count { v -> row.cells.values.any { states(it, v) } } } }
    }

    companion object {
        private val JSON = ObjectMapper()
        private const val MAX_SPAN = 500
        /** `1,140` as a cell shows it. */
        private val THOUSANDS = Regex("""\d{1,3}(,\d{3})+(\.\d+)?""")

        fun of(bytes: ByteArray): SheetRows = WorkbookFactory.create(ByteArrayInputStream(bytes)).use { wb ->
            val format = DataFormatter()
            val formulas = wb.creationHelper.createFormulaEvaluator()
            SheetRows(wb.sheetIterator().asSequence().flatMap { sheet ->
                sheet.asSequence().map { row ->
                    Row(sheet.sheetName, row.rowNum + 1, row.associate { c ->
                        c.columnIndex to runCatching { format.formatCellValue(c, formulas) }.getOrDefault("").trim()
                    }.filterValues { it.isNotEmpty() })
                }
            }.filter { it.cells.isNotEmpty() }.toList())
        }

        private fun key(s: String) = s.trim().uppercase()

        /** The import converts units, so "4 in" does not state 101.6: such a value keeps its row, which is still true. */
        private fun states(cell: String, value: Any): Boolean {
            if (key(cell) == key(value.toString())) return true
            val number = SpecNumbers.parse(value) ?: return false
            return SpecNumbers.parse(if (THOUSANDS.matches(cell)) cell.replace(",", "") else cell)?.let { Math.abs(it - number) <= 1e-9 * maxOf(1.0, Math.abs(number)) } ?: false
        }
    }
}
