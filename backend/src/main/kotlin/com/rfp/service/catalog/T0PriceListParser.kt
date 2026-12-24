package com.rfp.service.catalog

import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.Row
import org.apache.poi.ss.usermodel.WorkbookFactory
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.math.BigDecimal

/**
 * Reads a distributor's own price list (spec §4.1 tier **T0**).
 *
 * T0 is the commercial spine and the only authoritative source for three things: **identity** (which SKUs exist),
 * **sellable** (that the distributor actually sells them) and **price**. §4.1 is blunt about why it comes first —
 * *"if the distributor doesn't sell it, it doesn't exist for matching; principals' full ranges are noise"*.
 *
 * Deliberately deterministic: no LLM touches a price list. The columns are few, the file is the distributor's
 * own, and a model that mis-reads a price costs money directly. Where a header cannot be recognised the row is
 * reported rather than guessed.
 */
class T0PriceListParser {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * One row of a price list. [mpn] is the identity; everything else may be absent.
     *
     * Note what is *not* here: no specifications. A price list says what is sold and for how much, and reading
     * attributes out of a product description would be a T3 parse wearing T0's authority.
     */
    data class T0Row(
        val mpn: String,
        val name: String?,
        val price: BigDecimal?,
        val currency: String?,
        /** Null when the file says nothing; false only when it explicitly marks the line discontinued. */
        val sellable: Boolean?,
        val rowNumber: Int,
        val sheet: String,
    )

    data class T0Result(
        val rows: List<T0Row>,
        /** Header the parser could not place, reported so a column is never silently ignored. */
        val unmappedHeaders: List<String>,
        /** Rows skipped, with the reason — a missing MPN is not a product, but it is worth saying so. */
        val skipped: List<String>,
    ) {
        val mpns: Set<String> get() = rows.map { it.mpn }.toSet()
    }

    fun parse(bytes: ByteArray, sheetName: String? = null): T0Result {
        WorkbookFactory.create(ByteArrayInputStream(bytes)).use { workbook ->
            val sheet = sheetName?.let { workbook.getSheet(it) } ?: workbook.getSheetAt(0)
                ?: return T0Result(emptyList(), emptyList(), listOf("the workbook has no sheets"))

            val headerRow = (0..minOf(sheet.lastRowNum, HEADER_SEARCH_ROWS)).asSequence()
                .mapNotNull { sheet.getRow(it) }
                .firstOrNull { row -> columnsOf(row).any { it.second == Column.MPN } }
                ?: return T0Result(
                    emptyList(), emptyList(),
                    listOf("no header row naming a part number was found in the first ${HEADER_SEARCH_ROWS + 1} rows"),
                )

            val mapped = columnsOf(headerRow)
            val byColumn = mapped.filter { it.second != null }.associate { it.first to it.second!! }
            val unmapped = mapped.filter { it.second == null }
                .mapNotNull { sheet.getRow(headerRow.rowNum).getCell(it.first)?.let(::text) }
                .filter { it.isNotBlank() }

            val rows = mutableListOf<T0Row>()
            val skipped = mutableListOf<String>()

            for (r in (headerRow.rowNum + 1)..sheet.lastRowNum) {
                val row = sheet.getRow(r) ?: continue
                val values = byColumn.entries.associate { (index, column) -> column to row.getCell(index) }

                val mpn = values[Column.MPN]?.let(::text)?.trim()
                if (mpn.isNullOrBlank()) {
                    if (row.any { it.cellType != CellType.BLANK }) skipped += "row ${r + 1}: no part number"
                    continue
                }

                rows += T0Row(
                    mpn = mpn,
                    name = values[Column.NAME]?.let(::text)?.trim()?.takeIf { it.isNotBlank() },
                    price = values[Column.PRICE]?.let(::number),
                    currency = values[Column.CURRENCY]?.let(::text)?.trim()?.uppercase()?.takeIf { it.isNotBlank() },
                    sellable = values[Column.STATUS]?.let(::text)?.let(::sellableFrom),
                    rowNumber = r + 1,
                    sheet = sheet.sheetName,
                )
            }

            if (unmapped.isNotEmpty()) {
                log.info("T0 price list has {} unrecognised column(s): {}", unmapped.size, unmapped)
            }
            return T0Result(rows, unmapped, skipped)
        }
    }

    private enum class Column { MPN, NAME, PRICE, CURRENCY, STATUS }

    private fun columnsOf(row: Row): List<Pair<Int, Column?>> =
        (0 until row.lastCellNum.coerceAtLeast(0)).map { index ->
            index to row.getCell(index)?.let { classify(text(it)) }
        }

    /**
     * Maps a header to a column by a synonym lexicon. Distributors write the same column a dozen ways, and the
     * list is deliberately conservative: an unrecognised header is reported, never guessed at by position.
     */
    private fun classify(header: String?): Column? {
        val h = header?.trim()?.lowercase()?.replace(Regex("[^a-z0-9]+"), " ")?.trim() ?: return null
        return when {
            h in MPN_HEADERS || h.contains("part no") || h.contains("part number") ||
                h.contains("catalog") || h.contains("catalogue") || h.contains("item no") -> Column.MPN
            h in NAME_HEADERS || h.contains("description") -> Column.NAME
            h in PRICE_HEADERS || h.contains("price") || h.contains("list") -> Column.PRICE
            h in CURRENCY_HEADERS -> Column.CURRENCY
            h in STATUS_HEADERS -> Column.STATUS
            else -> null
        }
    }

    /**
     * Only an explicit statement makes a product unsellable. Anything unrecognised stays null — "we cannot tell"
     * is not "we do not sell it", and reading an unknown status as false would silently drop the SKU from every
     * match.
     */
    private fun sellableFrom(raw: String?): Boolean? {
        val s = raw?.trim()?.lowercase() ?: return null
        return when {
            s.isEmpty() -> null
            DISCONTINUED.any { s.contains(it) } -> false
            ACTIVE.any { s.contains(it) } -> true
            else -> null
        }
    }

    private fun text(cell: Cell?): String? = when (cell?.cellType) {
        null, CellType.BLANK -> null
        CellType.STRING -> cell.stringCellValue
        CellType.NUMERIC -> BigDecimal(cell.numericCellValue).stripTrailingZeros().toPlainString()
        CellType.BOOLEAN -> cell.booleanCellValue.toString()
        CellType.FORMULA -> runCatching { cell.stringCellValue }.getOrElse {
            runCatching { BigDecimal(cell.numericCellValue).stripTrailingZeros().toPlainString() }.getOrNull()
        }
        else -> null
    }

    private fun number(cell: Cell?): BigDecimal? = when (cell?.cellType) {
        CellType.NUMERIC -> BigDecimal(cell.numericCellValue)
        CellType.FORMULA -> runCatching { BigDecimal(cell.numericCellValue) }.getOrNull()
        CellType.STRING -> SpecNumbersBridge.parse(cell.stringCellValue)
        else -> null
    }

    private companion object {
        const val HEADER_SEARCH_ROWS = 10

        val MPN_HEADERS = setOf("mpn", "sku", "code", "product code", "order code", "model", "ref", "reference")
        val NAME_HEADERS = setOf("name", "product", "product name", "title")
        val PRICE_HEADERS = setOf("unit price", "list price", "net price", "cost")
        val CURRENCY_HEADERS = setOf("currency", "ccy", "cur")
        val STATUS_HEADERS = setOf("status", "availability", "lifecycle", "active", "stock status")

        val DISCONTINUED = listOf("discontinu", "obsolete", "delete", "withdraw", "end of life", "eol", "inactive")
        val ACTIVE = listOf("active", "available", "current", "in stock", "stocked", "yes")
    }
}

/**
 * Catalog number parsing stays in one place: `SpecNumbers` already reads catalog fractions ("13 3/8") and
 * refuses dual ratings ("115/230"), which is exactly the behaviour a price list needs too.
 */
private object SpecNumbersBridge {
    fun parse(raw: String?): BigDecimal? =
        com.rfp.service.SpecNumbers.parse(raw)?.let { BigDecimal.valueOf(it) }
}
