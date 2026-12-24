package com.rfp.service.tender

/** What a table column holds, read from its heading. */
enum class ColumnRole { ITEM, DESCRIPTION, QTY, UNIT, PRICE, OTHER }

/** Why a row yielded no requirement line; the values of `skip_record.reason` in the Line Contract. */
enum class SkipReason {
    ILLEGIBLE, HEADING, BLANK, COMMERCIAL_TERMS, PAGE_FURNITURE, OTHER;

    val code: String get() = name.lowercase()

    companion object {
        fun of(code: String?): SkipReason = entries.firstOrNull { it.code == code?.trim()?.lowercase() } ?: OTHER
    }
}

/**
 * Where a row is in the file (§0 rule 4). Code fills this from the parse; a model is never asked where it read
 * something, because it would answer.
 *
 * One of three shapes, as in `/contracts/tender-line.schema.json`: a page, a spreadsheet cell, or a position in a
 * Word file, which has no pages until something lays it out.
 */
data class RowAnchor(
    val page: Int? = null,
    /** `[x0, y0, x1, y1]` in PDF points from the bottom-left, the crop renderer's input. */
    val bbox: List<Double>? = null,
    val sheet: String? = null,
    val cell: String? = null,
    /** 1-based position among a Word file's paragraphs and tables. */
    val block: Int? = null,
    val tableId: String? = null,
    val row: Int? = null,
) {
    fun toMap(): Map<String, Any> = when {
        sheet != null && cell != null -> mapOf("sheet" to sheet, "cell" to cell)
        page != null -> listOfNotNull("page" to page, tableId?.let { "table_id" to it }, row?.let { "row" to it },
            bbox?.let { "bbox" to it }).toMap()
        else -> listOfNotNull("block" to (block ?: 1), tableId?.let { "table_id" to it }, row?.let { "row" to it }).toMap()
    }
}

/**
 * One row of the source document, numbered. These numbers are what makes line loss detectable: extraction must
 * account for every id, so a row that vanished is an id nobody claimed (§5.1 V1).
 */
data class SourceRow(
    /** 1-based, in document order, unique within the document. */
    val id: Int,
    /** The cells as printed. A paragraph is a single cell. */
    val cells: List<String>,
    /** [cells] with merged and ditto values filled in from the row they came from. */
    val resolved: List<String> = cells,
    /** Role per cell; empty when the row sits under no recognised heading. */
    val roles: List<ColumnRole> = emptyList(),
    /** The column headings this row sits under, as printed. */
    val headers: List<String> = emptyList(),
    val anchor: RowAnchor,
    /** Set when code alone can tell this row is not a requirement: a repeated heading, a rule, a watermark. */
    val autoSkip: SkipReason? = null,
    /** Hidden in the spreadsheet. Read anyway and flagged, because a hidden row can still be a requirement. */
    val hidden: Boolean = false,
    /** Id of the row a merged or ditto cell takes its value from. */
    val inheritsFrom: Int? = null,
    /** A ditto mark with nothing above it to repeat. */
    val unresolvedDitto: Boolean = false,
    /** The quantity cell is merged over several rows, so one number covers all of them. */
    val sharedQty: Boolean = false,
    /** Typed out from a picture by a model, so quoting from it proves less than quoting from the file. */
    val fromImage: Boolean = false,
    /** Read from the picture twice, with the same result to the last digit. */
    val confirmed: Boolean = false,
    /** This row, the heading over it, or a row it takes a value from was read from a picture and not confirmed. */
    val doubtful: Boolean = false,
) {
    /** Verbatim, except that price cells are left out: a price never reaches a model (§0 rule 9). */
    val rawText: String get() = joined(cells)

    /** What a source span may be quoted from: the row with its merged and ditto cells filled in. */
    val evidence: String get() = joined(resolved)

    fun value(role: ColumnRole): String? =
        roles.indexOf(role).takeIf { it >= 0 }?.let { resolved.getOrNull(it) }?.trim()?.takeIf { it.isNotEmpty() }

    private fun joined(values: List<String>): String = values
        .filterIndexed { i, text -> text.isNotBlank() && roles.getOrNull(i) != ColumnRole.PRICE }
        .joinToString(" | ") { it.trim() }
}

/** A document as E1 and E2 leave it: rows for the interpreter, and what could not be read as text. */
data class TenderStructure(
    val format: String,
    val rows: List<SourceRow>,
    /** Pages with no usable text layer that nothing could read either. */
    val unreadPages: List<Int> = emptyList(),
    val pageCount: Int? = null,
    /** Why [unreadPages] were not read, for the person who has to do something about it. */
    val unreadReason: String? = null,
) {
    /** Rows the interpreter has to account for. */
    val open: List<SourceRow> get() = rows.filter { it.autoSkip == null }
}
