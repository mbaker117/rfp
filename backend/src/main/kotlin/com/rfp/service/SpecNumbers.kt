package com.rfp.service

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Reads a spec value as a number: plain numbers, numeric strings, and the mixed fractions catalogs print
 * ("13 3/8", "12 3⁄8" with the fraction slash, "1-7/8", "5/8"). Only proper fractions with catalog-style
 * denominators (up to 64) count, so a dual rating such as "115/230" is not mistaken for 0.5.
 *
 * A fraction is printed in its lowest terms, or in tenths ("3 2/10", as fuses are). Anything else with a stroke is two
 * ratings: "50/60" Hz is not 0.83, and "12/24" V is not half a volt.
 *
 * "00" is not zero. Motor starters and cable gauges have the sizes 0, 00 and 000, which are different products.
 */
object SpecNumbers {
    private val MIXED = Regex("""^(\d+)(?:[\s-]+(\d+)/(\d+))?$""")
    private val FRACTION = Regex("""^(\d+)/(\d+)$""")
    private const val MAX_DENOMINATOR = 64
    private const val TENTHS = 10
    /** 1/64 is 0.015625. */
    private const val MAX_WRITTEN_OUT = 6
    private val ZEROS = Regex("0{2,}")

    /** A size written as a row of zeros, which only its text tells apart from the others. */
    fun isZerosCode(text: String): Boolean = ZEROS.matches(text)

    fun parse(value: Any?): Double? {
        when (value) {
            null, is Boolean -> return null
            is Number -> return value.toDouble()
        }
        val s = value.toString().trim().replace('⁄', '/')
        if (s.isEmpty() || isZerosCode(s)) return null
        s.toDoubleOrNull()?.let { return it }
        FRACTION.matchEntire(s)?.let { m -> return fraction(m.groupValues[1], m.groupValues[2]) }
        MIXED.matchEntire(s)?.let { m ->
            val whole = m.groupValues[1].toDouble()
            if (m.groupValues[2].isEmpty()) return whole
            return fraction(m.groupValues[2], m.groupValues[3])?.let { whole + it }
        }
        return null
    }

    /**
     * Whether [value] is [exact] cut or rounded to the two or more decimals it is written with: 0.333 is 1/3, which no decimal
     * writes out. A fraction that a decimal does write out, such as 1/8, has to be given in full.
     */
    fun isRounded(value: Double, exact: Double): Boolean {
        if (!value.isFinite() || !exact.isFinite()) return false
        val said = BigDecimal.valueOf(value)
        val full = BigDecimal.valueOf(exact)
        return said.scale() in 2 until full.scale() && full.scale() > MAX_WRITTEN_OUT &&
            listOf(RoundingMode.HALF_UP, RoundingMode.DOWN).any { full.setScale(said.scale(), it).compareTo(said) == 0 }
    }

    private fun fraction(numerator: String, denominator: String): Double? {
        val n = numerator.toInt()
        val d = denominator.toInt()
        return if (d in 1..MAX_DENOMINATOR && n < d && (d == TENTHS || gcd(n, d) == 1)) n.toDouble() / d else null
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
