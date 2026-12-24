package com.rfp.service.tender

/**
 * V7's garble score (§5.1): the share of characters that no real text contains. A PDF whose font has no usable
 * character map extracts as private-use symbols, replacement marks or `(cid:41)`, and reads as confident nonsense.
 */
object Garble {
    fun score(text: String): Double {
        val visible = text.filterNot { it.isWhitespace() }
        if (visible.isEmpty()) return 0.0
        val codes = CID.findAll(visible).sumOf { it.value.length }
        val broken = visible.count { it == '\uFFFD' || it.isISOControl() || Character.getType(it) == PRIVATE_USE || Character.getType(it) == UNASSIGNED }
        return (codes + broken).toDouble() / visible.length
    }

    /** A page this broken is read from its picture instead. */
    const val PAGE_LIMIT = 0.2
    /** A line this broken is flagged. */
    const val LINE_LIMIT = 0.05

    private val CID = Regex("""\(cid:\d+\)""")
    private val PRIVATE_USE = Character.PRIVATE_USE.toInt()
    private val UNASSIGNED = Character.UNASSIGNED.toInt()
}
