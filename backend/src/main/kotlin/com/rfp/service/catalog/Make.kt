package com.rfp.service.catalog

/**
 * A maker's own price list never says who makes the products, and a model asked for the brand then gives the first thing on the
 * line: "K21R" of the motor "K21R 132 S4". That is a series.
 */
object Make {
    /** [brand] is a code, letters and then a figure, that the product's own type begins with. "3M" and a QA1 rod end "HFR6" are makes. */
    fun isSeries(brand: String?, mpn: String?, name: String?): Boolean {
        val code = brand?.trim()?.takeIf { CODE.matches(it) } ?: return false
        return listOfNotNull(mpn, name).map { it.trim() }.any { type ->
            type.startsWith(code, ignoreCase = true) && type.length > code.length && !type[code.length].isLetterOrDigit()
        }
    }

    /** [attributes] with such a brand under the name it has. */
    fun corrected(attributes: Map<String, Any>, mpn: String?, name: String?): Map<String, Any> {
        val brand = attributes["brand"]?.toString()
        if (!isSeries(brand, mpn, name)) return attributes
        return attributes - "brand" + ("series" to (attributes["series"] ?: brand!!.trim()))
    }

    private val CODE = Regex("""\p{L}+\d[\p{L}\d]*""")
}
