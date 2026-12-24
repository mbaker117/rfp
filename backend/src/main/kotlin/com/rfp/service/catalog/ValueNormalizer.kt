package com.rfp.service.catalog

import java.math.BigDecimal

/**
 * Stage A4 of §4.2: turning what a document *says* into what the matcher can *compare*.
 *
 * Four problems, each of which silently corrupts a number rather than failing loudly:
 *
 * - **Arabic-Indic digits.** `٢٤` is twenty-four. Left as text it becomes a quantity of zero or none, and the
 *   proposal under-orders. Jordanian tenders and catalogs use them routinely, often mixed with Latin digits in
 *   one cell.
 * - **Ranges.** `"63–100 A adjustable"` is two numbers. Collapsed to one it becomes a breaker that is either
 *   over- or under-specified, and §3 gives `value_num_hi` precisely so it need not be.
 * - **Decimal ambiguity.** `1,234` is one thousand two hundred and thirty-four in Amman and one-point-two-three-
 *   four in Paris. Guessing wrong is a factor of a thousand, in the direction nobody checks.
 * - **The Arabic decimal separator** U+066B, which looks like a comma and is not one.
 *
 * Everything here is deterministic. A4 is the stage where a model's output stops being prose and becomes data,
 * so a model must not be the thing doing it.
 */
object ValueNormalizer {

    /**
     * How a document writes its numbers. §4.2 A4 resolves `,`/`.` ambiguity *"by locale profile of the
     * document"* rather than per value, because a single document is internally consistent and a per-value guess
     * is not.
     */
    enum class DecimalStyle {
        /** `1,234.56` — comma groups, dot decides the fraction. */
        DOT,
        /** `1.234,56` — the European form. */
        COMMA,
        /** Decide from the string itself. Right for a mixed corpus, less safe than knowing. */
        UNKNOWN,
    }

    /** Latin digits for every Arabic-Indic and Extended Arabic-Indic digit, and `٫` for the decimal point. */
    fun latinDigits(raw: String): String = buildString {
        raw.forEach { ch ->
            when (ch) {
                in '٠'..'٩' -> append('0' + (ch - '٠'))   // Arabic-Indic ٠-٩
                in '۰'..'۹' -> append('0' + (ch - '۰'))   // Extended (Persian/Urdu) ۰-۹
                '٫' -> append('.')                                   // Arabic decimal separator ٫
                '٬' -> Unit                                          // Arabic thousands separator ٬: dropped
                else -> append(ch)
            }
        }
    }

    /** True when the text contains digits of a non-Latin script, which is worth recording on the document. */
    fun hasNonLatinDigits(raw: String): Boolean =
        raw.any { it in '٠'..'٩' || it in '۰'..'۹' }

    /**
     * A single number, with grouping removed and the decimal separator resolved.
     *
     * Returns null rather than a guess for anything that is not one number: a dual rating (`115/230`) is two
     * claims, and resolving it to either would invent a requirement the document never made.
     */
    fun number(raw: String?, style: DecimalStyle = DecimalStyle.UNKNOWN): BigDecimal? {
        val text = raw?.let(::latinDigits)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (DUAL_RATING.containsMatchIn(text)) return null
        val cleaned = stripGrouping(text, style) ?: return null
        return runCatching { BigDecimal(cleaned) }.getOrNull()
    }

    /**
     * A value that may be a range.
     *
     * `"63-100 A adjustable"` yields `63..100`; `"min. 25 kA"` yields a single 25 with [Range.comparator] `gte`,
     * because *"at least 25"* and *"exactly 25"* are different requirements and the matcher needs to know which.
     */
    fun range(raw: String?, style: DecimalStyle = DecimalStyle.UNKNOWN): Range? {
        val text = raw?.let(::latinDigits)?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        RANGE.find(text)?.let { match ->
            val low = number(match.groupValues[1], style)
            val high = number(match.groupValues[2], style)
            if (low != null && high != null && high >= low) {
                return Range(low, high, "range", unitIn(text))
            }
        }

        val comparator = when {
            AT_LEAST.containsMatchIn(text) -> "gte"
            AT_MOST.containsMatchIn(text) -> "lte"
            else -> "eq"
        }
        val single = NUMBER.find(text)?.value?.let { number(it, style) } ?: return null
        return Range(single, null, comparator, unitIn(text))
    }

    data class Range(
        val low: BigDecimal,
        /** Null for a single value; the upper bound of a stated range otherwise. */
        val high: BigDecimal?,
        /** `eq`, `gte`, `lte` or `range` — what the document asked for, not what the product offers. */
        val comparator: String,
        val unit: String?,
    )

    /**
     * Removes digit grouping and normalises the decimal mark.
     *
     * The [DecimalStyle.UNKNOWN] rules are the interesting part, and each one exists because the naive reading
     * is wrong: a separator followed by exactly three digits *and nothing else* is grouping (`1,234`), a
     * separator with one or two trailing digits is a decimal (`12,5`), and both marks present means the last one
     * is the decimal (`1.234,56` and `1,234.56` are both unambiguous).
     */
    private fun stripGrouping(text: String, style: DecimalStyle): String? {
        val core = NUMBER_WITH_SEPARATORS.find(text)?.value ?: return null
        val hasDot = '.' in core
        val hasComma = ',' in core

        return when {
            !hasDot && !hasComma -> core
            hasDot && hasComma -> {
                // Whichever comes last is the decimal mark; the other is grouping.
                val decimal = if (core.lastIndexOf('.') > core.lastIndexOf(',')) '.' else ','
                core.filter { it.isDigit() || it == decimal || it == '-' }.replace(decimal, '.')
            }
            style == DecimalStyle.DOT -> if (hasComma) core.replace(",", "") else core
            style == DecimalStyle.COMMA -> if (hasComma) core.replace(",", ".") else core.replace(".", "")
            else -> {
                val mark = if (hasDot) '.' else ','
                val after = core.substringAfterLast(mark)
                // Exactly three trailing digits with no further separator reads as grouping, which is the
                // convention both styles share; anything else is a fraction.
                if (after.length == 3 && after.all { it.isDigit() }) core.filter { it.isDigit() || it == '-' }
                else core.filter { it.isDigit() || it == mark || it == '-' }.replace(mark, '.')
            }
        }
    }

    private fun unitIn(text: String): String? =
        UNIT.find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    private val NUMBER = Regex("""-?\d+(?:[.,]\d+)?""")
    /**
     * The grouped form requires **at least one** group separator, so it cannot win with a short match. With `*`
     * it matched only "125" of "12500" and the value came out a hundredfold small.
     */
    private val NUMBER_WITH_SEPARATORS = Regex("""-?\d{1,3}(?:[.,]\d{3})+(?:[.,]\d+)?|-?\d+(?:[.,]\d+)?""")
    /** An en dash, em dash, hyphen or the word "to" between two numbers. */
    private val RANGE = Regex("""(-?\d+(?:[.,]\d+)?)\s*(?:[-–—]|to|إلى)\s*(\d+(?:[.,]\d+)?)""", RegexOption.IGNORE_CASE)
    // The word forms need a word boundary; the symbols must not have one. A `\b` before a non-word character
    // never matches, so "≥ 25 kA" silently read as "exactly 25" — the requirement inverted, quietly.
    private val AT_LEAST = Regex("""\bmin\.?|\bminimum|\bat least|\bnot less than|>=|≥""", RegexOption.IGNORE_CASE)
    private val AT_MOST = Regex("""\bmax\.?|\bmaximum|\bat most|\bnot more than|\bup to|<=|≤""", RegexOption.IGNORE_CASE)
    private val UNIT = Regex("""\d\s*([A-Za-zµΩ°][A-Za-z0-9µΩ°/²³.]{0,9})""")
    /**
     * `115/230 V` and `230/400V`: two ratings, not a fraction. Deliberately not matched as a number at all —
     * `SpecNumbers` makes the same refusal for the same reason.
     */
    private val DUAL_RATING = Regex("""\d+\s*/\s*\d+""")
}
