package com.rfp.service.tender

/** A row of any grid, before its meaning is worked out. */
data class GridRow(
    val cells: List<String>,
    val anchor: RowAnchor,
    val hidden: Boolean = false,
    /** Column to the index, in the same grid, of the row whose vertically merged cell covers this one. */
    val mergedFrom: Map<Int, Int> = emptyMap(),
    /** Set by a reader that already knows the row is not a requirement, such as a watermark. */
    val autoSkip: SkipReason? = null,
    val fromImage: Boolean = false,
    val confirmed: Boolean = false,
)

data class Heading(val cells: List<String>, val roles: List<ColumnRole>, val doubtful: Boolean = false)

/**
 * Turns grids into numbered [SourceRow]s: finds the heading row, fills merged and ditto cells from above, and drops
 * nothing. Shared by every format, so a ditto means the same thing in Excel and in Word.
 */
class TableRows {
    private val rows = mutableListOf<SourceRow>()
    val all: List<SourceRow> get() = rows

    /** The heading in force. Kept between grids: a table that continues on the next page repeats no headings. */
    private var heading: Heading? = null

    fun forgetHeading() { heading = null }

    fun paragraph(text: String, anchor: RowAnchor) {
        if (text.isNotBlank()) add(SourceRow(rows.size + 1, listOf(text.trim()), anchor = anchor, autoSkip = furniture(text)))
    }

    /**
     * [exactColumns] is false for a PDF, whose cells are runs of text rather than real columns: a role is then
     * assigned only when the row has as many runs as the heading, and its quantity run really is a number.
     */
    fun grid(grid: List<GridRow>, exactColumns: Boolean = true) {
        val idByIndex = mutableMapOf<Int, Int>()
        val resolvedByIndex = mutableMapOf<Int, List<String>>()
        val doubtfulIds = mutableSetOf<Int>()
        var previous: SourceRow? = null

        // A grid whose width differs from the heading in force is another table, not a continuation of it.
        val width = grid.maxOfOrNull { it.cells.size } ?: return
        if (exactColumns && heading?.let { it.cells.size != width } == true) heading = null

        grid.forEachIndexed { index, row ->
            if (row.cells.all { it.isBlank() }) return@forEachIndexed
            val id = rows.size + 1
            idByIndex[index] = id

            val newRoles = if (row.autoSkip == null) TableHeadings.rolesOf(row.cells) else null
            if (newRoles != null) {
                // The first heading and every repeat of it: neither is a requirement, and both are accounted for.
                heading = Heading(row.cells, newRoles, doubtful = row.fromImage && !row.confirmed)
                resolvedByIndex[index] = row.cells
                add(SourceRow(id, row.cells, anchor = row.anchor, autoSkip = SkipReason.PAGE_FURNITURE, hidden = row.hidden))
                previous = null
                return@forEachIndexed
            }

            val roles = rolesFor(row, exactColumns)
            val resolved = row.cells.toMutableList()
            var inheritsFrom: Int? = null
            val sources = mutableSetOf<Int>()
            var unresolved = false
            var sharedQty = false

            row.mergedFrom.forEach { (column, from) ->
                if (column >= resolved.size || resolved[column].isNotBlank()) return@forEach
                when (roles.getOrNull(column)) {
                    // One number spanning three rows is one quantity, not three; repeating it would treble the order.
                    ColumnRole.QTY -> sharedQty = true
                    ColumnRole.ITEM, ColumnRole.PRICE -> Unit
                    else -> resolvedByIndex[from]?.getOrNull(column)?.takeIf { it.isNotBlank() }?.let {
                        resolved[column] = it
                        inheritsFrom = idByIndex[from]?.also(sources::add)
                    }
                }
            }
            row.cells.forEachIndexed { column, text ->
                if (!Dittos.isDitto(text) || roles.getOrNull(column) == ColumnRole.PRICE) return@forEachIndexed
                val above = previous?.resolved?.getOrNull(column)?.takeIf { it.isNotBlank() }
                if (above == null) {
                    unresolved = true
                } else {
                    resolved[column] = above
                    inheritsFrom = previous?.id?.also(sources::add)
                }
            }

            // A misread heading mislabels every column under it, and a misread cell spreads to every ditto below it.
            val doubtful = (row.fromImage && !row.confirmed) || (roles.isNotEmpty() && heading?.doubtful == true) || sources.any { it in doubtfulIds }
            if (doubtful) doubtfulIds += id

            val built = SourceRow(
                id = id,
                cells = row.cells,
                resolved = resolved,
                roles = roles,
                headers = if (roles.isEmpty()) emptyList() else heading?.cells.orEmpty(),
                anchor = row.anchor,
                autoSkip = row.autoSkip ?: furniture(row.cells.joinToString(" ")),
                hidden = row.hidden,
                inheritsFrom = inheritsFrom,
                unresolvedDitto = unresolved,
                sharedQty = sharedQty,
                fromImage = row.fromImage,
                confirmed = row.confirmed,
                doubtful = doubtful,
            )
            resolvedByIndex[index] = resolved
            add(built)
            if (built.autoSkip == null) previous = built
        }
    }

    private fun rolesFor(row: GridRow, exactColumns: Boolean): List<ColumnRole> {
        val roles = heading?.roles ?: return emptyList()
        if (exactColumns) return roles
        if (row.cells.size != roles.size) return emptyList()
        val qty = roles.indexOf(ColumnRole.QTY)
        return if (qty >= 0 && Quantities.parse(row.cells[qty]) == null) emptyList() else roles
    }

    private fun add(row: SourceRow) { rows += row }

    private fun furniture(text: String): SkipReason? =
        if (RULE.matches(text) || PAGE_NUMBER.matches(text.trim())) SkipReason.PAGE_FURNITURE else null

    private companion object {
        val RULE = Regex("""[\s\-_=|.*–—]+""")
        val PAGE_NUMBER = Regex("""(page|صفحة)\s*[\d٠-٩]+(\s*(of|/|من)\s*[\d٠-٩]+)?""", RegexOption.IGNORE_CASE)
    }
}
