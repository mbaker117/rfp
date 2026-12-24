package com.rfp.service.catalog.docling

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.SpecNumbers
import kotlin.math.abs

/**
 * Finds the table cell a stored value was read from (§4.2 A3's `{page, table_id, row, cell}` anchor, rule 4).
 *
 * Docling supplies *where things are*, not *what they say*: the values come from the extraction step, and this
 * looks each one up in the tables of the page it came from. Measured on a real distributor catalog, Docling runs
 * neighbouring products together in one row (`"19YW03 56JC15"`), so a record built from its rows mixes two
 * products' specs, while its cell boxes still enclose the right text.
 *
 * It prefers no anchor to a wrong one. A reviewer trusts the crop beside a value, so a crop of a different `1`
 * from the same row is worse than the whole page: every ambiguous case returns null and the caller anchors to the
 * page instead.
 */
class TableCellLocator(
    private val tables: List<ParsedTable>,
    private val lexicon: Map<String, String> = HeaderSchemaInduction.DEFAULT_LEXICON,
) {
    /** The table row that carries one product, and the column its identifier was found in. */
    data class ProductRow(val table: ParsedTable, val identity: TableCell)

    data class CellAnchor(val page: Int, val tableId: String, val cell: TableCell) {
        fun toJson(): String {
            val node = MAPPER.createObjectNode()
            node.put("page", page)
            node.put("table_id", tableId)
            node.put("row", cell.row)
            cell.bbox?.let { box -> node.putArray("bbox").apply { box.forEach { add(it) } } }
            return MAPPER.writeValueAsString(node)
        }
    }

    /** Header text per table and column, worked out once: a page asks for it for every value of every product. */
    private val headers = tables.associateWith { it.headers() }

    /**
     * The row holding [identifier], or null when no row does or several might.
     *
     * An item number also appears in other rows as a cross-reference ("capacitor required: 2MDV4"), so a cell under
     * an identity header wins over one that is not.
     */
    fun rowOf(identifier: String): ProductRow? {
        val wanted = identifier.trim().lowercase()
        if (wanted.isEmpty()) return null
        val hits = tables.flatMap { table ->
            table.cells.filter { !it.isHeader && wanted in tokens(it.text) }.map { ProductRow(table, it) }
        }
        val underIdentityHeader = hits.filter { hit ->
            val header = normalize(headers.getValue(hit.table)[hit.identity.column].orEmpty())
            HeaderSchemaInduction.IDENTITY_HEADERS.any { it in header }
        }
        val best = underIdentityHeader.ifEmpty { hits }
        // The same number in two columns of one row (Mfr. Model and Item No.) is one row, not an ambiguity.
        return best.lastOrNull()?.takeIf { best.distinctBy { hit -> hit.table.tableId to hit.identity.row }.size == 1 }
    }

    /** The cell of [row] that states [value] for [attribute], or null when none does or it is unclear which. */
    fun cellOf(row: ProductRow, attribute: String, value: Any): CellAnchor? {
        if (value is Boolean) return null    // a feature flag is inferred from wording, never printed as "true"
        val headerByColumn = headers.getValue(row.table)
        val candidates = row.table.cells.filter { cell ->
            !cell.isHeader && cell.row == row.identity.row && cell.bbox != null &&
                sameBand(cell, row.identity) && states(cell.text, value)
        }
        if (candidates.isEmpty()) return null

        val ranked = candidates.groupBy { affinity(headerByColumn[it.column].orEmpty(), attribute) }
        val bestScore = ranked.keys.max()
        val best = ranked.getValue(bestScore)
        val chosen = when {
            // Repeating column groups give several equally good columns; the product's own is the nearest one
            // before its item number, because catalogs print the item number at the end of its group.
            bestScore > 0 -> best.filter { it.column <= row.identity.column }.maxByOrNull { it.column }
                ?: best.minByOrNull { it.column }
            // Nothing in the header supports it, so the value has to be unmistakable on its own.
            best.size == 1 && distinctive(value) -> best.single()
            else -> null
        } ?: return null
        return CellAnchor(row.table.page, row.table.tableId, chosen)
    }

    private fun sameBand(a: TableCell, b: TableCell): Boolean {
        val x = a.bbox ?: return false
        val y = b.bbox ?: return true
        return x[1] < y[3] && y[1] < x[3]
    }

    private fun affinity(header: String, attribute: String): Int {
        val normalized = normalize(header)
        if (normalized.isEmpty()) return 0
        if (lexicon[normalized] == attribute) return LEXICON_MATCH
        val headerWords = normalized.split(' ')
        // A header abbreviates ("Ins. Class", "Shaft Dia."), so a word matches the start of a longer one.
        return attribute.lowercase().split('_').filter { it.length > 1 && it !in WEAK_WORDS }.count { word ->
            headerWords.any { h -> h == word || (h.length >= 3 && word.length >= 3 && (word.startsWith(h) || h.startsWith(word))) }
        }
    }

    private fun states(cellText: String, value: Any): Boolean {
        val text = joinFractions(cellText)
        SpecNumbers.parse(value)?.let { return holdsNumber(text, it) }
        val wanted = tokens(joinFractions(value.toString()))
        if (wanted.isEmpty()) return false
        return tokens(text).windowed(wanted.size).any { found ->
            // The unit is part of the printed cell and not of the stored value: "115/208-230V" states "115/208-230".
            found.dropLast(1) == wanted.dropLast(1) && (found.last() == wanted.last() ||
                (wanted.last().last().isDigit() && found.last().removePrefix(wanted.last()).let { it != found.last() && it in UNIT_SUFFIXES }))
        }
    }

    private fun holdsNumber(text: String, wanted: Double): Boolean = NUMBER.findAll(text).any { match ->
        val suffix = match.groupValues[2].lowercase()
        if (suffix.isNotEmpty() && suffix !in UNIT_SUFFIXES) return@any false   // "48Z" is a frame, not 48
        val raw = match.groupValues[1]
        val number = SpecNumbers.parse(raw.replace(",", "")) ?: return@any false
        // 1/6 is stored rounded, as 0.167; every other number has to be the same number.
        val tolerance = if ('/' in raw) FRACTION_ROUNDING else 0.0
        abs(number - wanted) <= abs(wanted) * tolerance + 1e-9
    }

    private fun distinctive(value: Any): Boolean {
        val significant = value.toString().filter { it.isLetterOrDigit() }.trimStart('0')
        return if (SpecNumbers.parse(value) != null) significant.removeSuffix("0").length >= 3 else significant.length >= 4
    }

    /** `"9 13 /16"` is how the text layer spaces 9 13/16. */
    private fun joinFractions(text: String) = text.replace(SPACED_FRACTION, "$1/$2")

    private fun tokens(text: String): List<String> =
        text.lowercase().split(TOKEN_BREAK).map { it.trim('.', '-', '/') }.filter { it.isNotEmpty() }

    private fun normalize(text: String) = text.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private companion object {
        val MAPPER = ObjectMapper()
        const val LEXICON_MATCH = 100
        const val FRACTION_ROUNDING = 0.005
        val SPACED_FRACTION = Regex("""(\d)\s*/\s*(\d)""")
        val TOKEN_BREAK = Regex("""[^\p{L}\p{N}./-]+""")
        /** A number standing on its own, with any letters printed against it. Mixed fractions come first. */
        val NUMBER = Regex("""(?<![\w./-])(\d+[ -]\d+/\d+|\d+/\d+|\d[\d,]*(?:\.\d+)?|\.\d+)([A-Za-z%°]*)(?![\w/])""")
        val UNIT_SUFFIXES = setOf("v", "a", "w", "hp", "kw", "kva", "va", "hz", "ma", "ka", "mm", "cm", "m", "in", "ft",
            "kg", "g", "lb", "lbs", "mfd", "rpm", "psi", "bar", "cfm", "k", "c", "f", "%", "°", "°c", "°f", "vac", "vdc")
        /** Unit words in an attribute name, which say nothing about which column it is. */
        val WEAK_WORDS = setOf("in", "mm", "cm", "ft", "kg", "lb", "pct", "no", "max", "min", "rated", "nominal")
    }
}
