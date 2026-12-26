package com.rfp.service.tender

import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.ValueNormalizer
import kotlin.math.abs

/**
 * V2 of §5.1: a value the model cannot point to does not exist.
 *
 * Two checks. The quoted span has to be in the row, and the value has to be in the span. The second is not in the
 * spec's wording and matters as much: "120" quoted correctly beside a value of 1200 passes the first.
 */
object Grounding {

    fun normalize(text: String): String = ValueNormalizer.latinDigits(text).lowercase()
        .replace('²', '2').replace('³', '3').replace(Regex("""[|\s]+"""), " ").trim()

    /** Whether [span] is quoted from [text]: a normalised similarity of 0.9, with every digit exact. */
    fun isQuoted(span: String, text: String): Boolean {
        val needle = normalize(span)
        val hay = normalize(text)
        if (needle.isEmpty()) return false
        if (containsWhole(needle, hay)) return true
        if (needle.length < MIN_FUZZY) return false
        val digits = needle.filter(Char::isDigit)
        val slack = (needle.length * 0.1).toInt()
        return (0..(hay.length - needle.length + slack).coerceAtLeast(0)).any { start ->
            (needle.length - slack..needle.length + slack).any { size ->
                val end = start + size
                end <= hay.length && hay.substring(start, end).let { window ->
                    window.filter(Char::isDigit) == digits && distance(needle, window, slack) <= slack
                }
            }
        }
    }

    /** Contained without cutting a number in half: "6" is not quoted from "160". */
    private fun containsWhole(needle: String, hay: String): Boolean {
        var at = hay.indexOf(needle)
        while (at >= 0) {
            val end = at + needle.length
            val cutsBefore = needle.first().isDigit() && at > 0 && (hay[at - 1].isDigit() || (hay[at - 1] in ".," && at > 1 && hay[at - 2].isDigit()))
            val cutsAfter = needle.last().isDigit() && end < hay.length &&
                (hay[end].isDigit() || (hay[end] in ".," && end + 1 < hay.length && hay[end + 1].isDigit()))
            if (!cutsBefore && !cutsAfter) return true
            at = hay.indexOf(needle, at + 1)
        }
        return false
    }

    /** Every number [text] can be read as stating, including fractions ("1 1/2") and number words ("twin"). */
    fun numbersIn(text: String): List<Double> {
        val clean = normalize(text)
        val plain = NUMBER.findAll(clean).filterNot { SpecNumbers.isZerosCode(it.value) }.flatMap { match ->
            val raw = match.value
            listOfNotNull(raw.replace(",", "").toDoubleOrNull(), ValueNormalizer.number(raw)?.toDouble())
        }
        val fractions = FRACTION.findAll(clean).mapNotNull { SpecNumbers.parse(it.value) }
        val words = WORD.findAll(clean).mapNotNull { NUMBER_WORDS[it.value] }
        return (plain + fractions + words).toList()
    }

    /** The number a word like "twin" or "single" stands for, when the text is exactly that word. */
    fun numberWord(text: String): Double? = NUMBER_WORDS[normalize(text)]

    fun statesNumber(value: Double, text: String): Boolean = numbersIn(text).any { same(it, value) } ||
        FRACTION.findAll(normalize(text)).any { m -> SpecNumbers.parse(m.value)?.let { SpecNumbers.isRounded(value, it) } ?: false }

    /** Whether every number in [text] is also in [source]: a description may rephrase, but not introduce a figure. */
    fun addsNoNumber(text: String, source: String): Boolean {
        val known = numbersIn(source)
        val printed = NUMBER.findAll(normalize(source)).map { it.value }.toSet()
        return NUMBER.findAll(normalize(text)).all { match ->
            if (SpecNumbers.isZerosCode(match.value)) return@all match.value in printed
            val value = match.value.replace(",", "").toDoubleOrNull() ?: return@all true
            known.any { same(it, value) }
        }
    }

    /** Whether a text value is what its span says, ignoring spacing and case ("IP 54" is "IP54"). */
    fun statesText(value: String, span: String): Boolean = squeeze(value).let { it.isNotEmpty() && it in squeeze(span) }

    private fun squeeze(text: String) = normalize(text).filter { it.isLetterOrDigit() }

    private fun same(a: Double, b: Double) = a.isFinite() && b.isFinite() && abs(a - b) <= maxOf(abs(a), abs(b)) * 1e-6

    private fun distance(a: String, b: String, limit: Int): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            if (current.min() > limit) return limit + 1
            previous = current
        }
        return previous[b.length]
    }

    private const val MIN_FUZZY = 10
    private val NUMBER = Regex("""\d+(?:[.,]\d+)*""")
    private val FRACTION = Regex("""(?:\d+[\s-]+)?\d+/\d+""")
    private val WORD = Regex("""\p{L}+""")
    private val NUMBER_WORDS: Map<String, Double> = mapOf(
        1.0 to "one single أحادي احادي واحد", 2.0 to "two twin double dual ثنائي اثنان", 3.0 to "three triple ثلاثي ثلاثة",
        4.0 to "four quad quadruple رباعي أربعة", 5.0 to "five خمسة", 6.0 to "six ستة", 7.0 to "seven", 8.0 to "eight", 9.0 to "nine", 10.0 to "ten", 12.0 to "twelve",
    ).flatMap { (number, words) -> words.split(' ').map { it to number } }.toMap()
}
