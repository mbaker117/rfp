package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import java.util.TreeSet

/**
 * The order codes a page prints, found without knowing the maker's format: capitals and digits run together, with at least
 * four digits. They are what an answer is checked against. A model that says "no products" about a page full of codes, or
 * stops halfway down it, gives an answer that looks complete, and only the page itself can show that it is not.
 */
internal object PrintedCodes {
    fun normal(text: String): String = text.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /** Digits become 9 and letters A: codes of one catalog share a few shapes, and standards or phone numbers do not have them. */
    fun shape(code: String): String = code.map { if (it.isDigit()) '9' else 'A' }.joinToString("")

    /**
     * By normal form, as printed, in the order of the page.
     * @param shapes of codes this catalog is known to use; a plain number is only taken for a code when it has one of them
     */
    fun of(text: String, shapes: Set<String> = emptySet()): Map<String, String> {
        val found = linkedMapOf<String, String>()
        TOKEN.findAll(text).forEach { m -> normal(m.value).let { if (isCode(it, shapes)) found.putIfAbsent(it, m.value) } }
        return found
    }

    /** How often [identifier] stands in [text], whatever spaces and hyphens either puts inside it. */
    fun timesPrinted(identifier: String, text: String): Int {
        val signs = normal(identifier).ifEmpty { return 0 }
        val pattern = signs.toCharArray().joinToString("""[\s\-./]*""", """(?<![A-Za-z0-9])""", """(?![A-Za-z0-9])""")
        return Regex(pattern, RegexOption.IGNORE_CASE).findAll(text).count()
    }

    private fun isCode(code: String, shapes: Set<String>): Boolean {
        val digits = code.count { it.isDigit() }
        return when {
            code.length !in 6..25 || digits < 4 -> false
            digits == code.length -> shape(code) in shapes
            else -> !QUANTITY.matches(code)
        }
    }

    private val TOKEN = Regex("""(?<![A-Za-z0-9.,/\-])[A-Z0-9]+(?:-[A-Z0-9]+)*(?![A-Za-z0-9/\-]|[.,]\d)""")
    /** "1200RPM", "1000VAC" */
    private val QUANTITY = Regex("""\d+[A-Z]{1,4}\d?""")
}

/** The codes products were read for. */
internal class ReadCodes private constructor(private val codes: TreeSet<String>, val shapes: Set<String>, /** Those of the supplier's own item numbers. */ val itemShapes: Set<String>) {
    constructor() : this(TreeSet(), emptySet(), emptySet())

    /** A page can print less of a code than the model puts together from it, when a few of its signs are drawn apart. */
    operator fun contains(code: String): Boolean = code in codes || code.length >= PREFIX && codes.ceiling(code)?.startsWith(code) == true

    /** With the numbers [products] are ordered by. */
    fun with(products: List<ParsedProduct>): ReadCodes {
        val own = products.flatMap { p -> listOfNotNull(p.attributes["item_no"]?.toString(), p.mpn) }.map(PrintedCodes::normal).filter { it.isNotEmpty() }
        return ReadCodes(TreeSet(codes).apply { addAll(own); products.forEach { addAll(tokens(it.name)) } }, shapes + own.map(PrintedCodes::shape),
            itemShapes + products.mapNotNull { p -> p.attributes["item_no"]?.toString()?.let { PrintedCodes.shape(PrintedCodes.normal(it)) } })
    }

    /** With every code [products] mention, such as the capacitor a motor needs. */
    fun withMentions(products: List<ParsedProduct>): ReadCodes =
        ReadCodes(TreeSet(codes).apply { products.forEach { p -> p.attributes.values.forEach { v: Any? -> v?.let { addAll(tokens(it.toString())) } } } }, shapes, itemShapes).with(products)

    /** The codes of [line] that were read, short ones too: "5ELN0" is an order number although no rule could tell so. */
    fun namedIn(line: String): List<String> = line.split(SPLIT).map(PrintedCodes::normal).filter { t -> t.length >= SHORTEST && t.any { it.isDigit() } && t.any { it.isLetter() } && t in this }

    private fun tokens(text: String) = (text.split(SPLIT) + text).map(PrintedCodes::normal).filter { it.length >= 6 }

    private companion object {
        const val PREFIX = 8
        const val SHORTEST = 5
        val SPLIT = Regex("""[\s,;()\[\]|]+""")
    }
}

/** What an answer leaves out of one page. */
internal data class Unread(val page: Int, val text: String, val missing: Map<String, String>, val printed: Int) {
    /** A few codes without a product are accessories, standards and cross-references; this many are rows nobody read. */
    val isLoss: Boolean get() = missing.size >= FEW && missing.size * 10 >= printed

    /** Without the codes that are written like none of [read], which may be standards or type designations. */
    fun knownOnly(read: ReadCodes): Unread = if (read.shapes.isEmpty()) this else copy(missing = missing.filterKeys { PrintedCodes.shape(it) in read.shapes })

    companion object {
        const val FEW = 5
        fun of(page: Int, text: String, read: ReadCodes): Unread {
            val printed = PrintedCodes.of(text, read.shapes)
            val missing = printed.filterKeys { it !in read }.toMutableMap()
            // A maker's model beside an item number that was read belongs to a row that was read. An item number never does: a line can run through several tables.
            if (missing.isNotEmpty()) text.lineSequence().forEach { line ->
                val shapes = read.namedIn(line).map(PrintedCodes::shape).toSet()
                if (shapes.isNotEmpty()) PrintedCodes.of(line, read.shapes).keys.map { it to PrintedCodes.shape(it) }.forEach { (code, shape) -> if (shape !in shapes && shape !in read.itemShapes) missing -= code }
            }
            return Unread(page, text, missing, printed.size)
        }
    }
}
