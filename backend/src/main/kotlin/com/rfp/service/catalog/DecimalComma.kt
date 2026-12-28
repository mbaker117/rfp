package com.rfp.service.catalog

/**
 * Catalogs that print 1.310,00 and 0,37. A document writes its numbers one way throughout, so the whole of it is asked and not
 * one value: "0,37" alone could be a list. A model reads such a page rightly and still copies some figures as they are printed.
 */
object DecimalComma {
    fun usedIn(text: String): Boolean {
        val commas = COMMA.findAll(text).take(ENOUGH * RATIO).count()
        return commas >= ENOUGH && commas >= POINT.findAll(text).take(ENOUGH).count() * RATIO
    }

    /** [attributes] with the figures of such a document written with a point. Numbers of orders and parts are left alone. */
    fun plain(attributes: Map<String, Any>): Map<String, Any> = attributes.mapValues { (name, value) ->
        if (value is String && ',' in value && FIGURES.matches(value) && !(name == "mpn" || name.endsWith("item_no"))) NUMBER.replace(value) { it.value.replace(".", "").replace(',', '.') } else value
    }

    private const val ENOUGH = 10
    private const val RATIO = 10
    private val COMMA = Regex("""(?<![\d.,])(?:\d{1,3}(?:\.\d{3})+|\d+),\d{1,2}(?![\d]|[.,]\d)""")
    private val POINT = Regex("""(?<![\d.,])(?:\d{1,3}(?:,\d{3})+|\d+)\.\d{1,2}(?![\d]|[.,]\d)""")
    private val NUMBER = Regex("""(?:\d{1,3}(?:\.\d{3})+|\d+),\d+""")
    private val FIGURES = Regex("""\d+(?:[.,]\d+)*(?:\s*[/×x–-]\s*\d+(?:[.,]\d+)*)*""")
}
