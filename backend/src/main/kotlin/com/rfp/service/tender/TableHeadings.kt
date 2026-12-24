package com.rfp.service.tender

import com.rfp.service.catalog.ValueNormalizer

/** Reads BOQ column headings, in English and Arabic. Deterministic: §8.1 keeps models out of document structure. */
object TableHeadings {

    fun roleOf(heading: String): ColumnRole {
        val h = normalize(heading)
        return when {
            h.isEmpty() -> ColumnRole.OTHER
            QTY.containsMatchIn(h) -> ColumnRole.QTY
            // Before UNIT, because "unit price" is a price. Anchored, because "flow rate" is a specification.
            PRICE.containsMatchIn(h) -> ColumnRole.PRICE
            UNIT.matches(h) -> ColumnRole.UNIT
            ITEM.matches(h) -> ColumnRole.ITEM
            DESCRIPTION.containsMatchIn(h) -> ColumnRole.DESCRIPTION
            else -> ColumnRole.OTHER
        }
    }

    /**
     * The roles of a heading row, or null when the row is not one. Two recognised headings are required, one of them
     * a description or a quantity, and no cell may be a number: "Item 4 | Unit" in a body row is not a heading.
     */
    fun rolesOf(cells: List<String>): List<ColumnRole>? {
        if (cells.any { NUMERIC.matches(ValueNormalizer.latinDigits(it.trim())) }) return null
        if (cells.any { it.length > MAX_HEADING_CHARS }) return null
        val roles = cells.map(::roleOf)
        val known = roles.filter { it != ColumnRole.OTHER }.distinct()
        if (known.size < 2) return null
        if (ColumnRole.DESCRIPTION !in known && ColumnRole.QTY !in known) return null
        return roles
    }

    fun normalize(text: String): String =
        text.lowercase().replace(Regex("""[\s_:*]+"""), " ").trim()

    private const val MAX_HEADING_CHARS = 60
    private val NUMERIC = Regex("""[\d.,]+""")
    private val QTY = Regex("""\bq'?ty\b|\bquantit(y|ies)\b|كمية|الكميه|^العدد$""")
    private val PRICE = Regex(
        """^(unit |total |net |gross )?(rate|price|amount|cost|total)\b|\b(price|amount)\b|سعر|المبلغ|الاجمالي|الإجمالي|القيمة|^(jod|jd|usd)$"""
    )
    private val UNIT = Regex("""units?|u\.?o\.?m\.?|unit of measure(ment)?|الوحدة|وحدة|وحدة القياس""")
    private val ITEM = Regex(
        """(item|sr|s|ref|serial|line|boq|bill|pos)?[ .]*(no|nr|number|ref|#|n)?\.?|item( code)?|s/n|sl\.? ?no\.?|رقم|الرقم|البند|بند|رقم البند|م|ت|التسلسل"""
    )
    private val DESCRIPTION = Regex("""descri|particulars|scope of|specification|الوصف|وصف|بيان|البيان|المواصفات""")
}

/** A cell that means "the same as the row above". */
object Dittos {
    fun isDitto(cell: String): Boolean = MARK.matches(cell.trim().lowercase())

    private val MARK = Regex(
        """[-–—\s]*(do|ditto)[.\s]*[-–—\s]*|[-–—\s]*(["”“″〃]|''|,,)[-–—\s]*|(same )?as above\.?|كما (سبق|ذكر|أعلاه|ورد)( أعلاه)?|نفس (السابق|ما سبق)|أيضاً?"""
    )
}
