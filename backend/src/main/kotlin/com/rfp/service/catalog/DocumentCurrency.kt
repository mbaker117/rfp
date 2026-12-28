package com.rfp.service.catalog

/**
 * The currency of a price list, taken from what the document prints. A model asked for the currency of a page whose sign it
 * cannot read answers with a likely one: a rupee sign that arrives as "`" came back as JOD. So its answer counts only when
 * the document names that currency too.
 */
internal class DocumentCurrency(private val text: String) {
    /** How often each currency is named beside a number or in a line about prices. */
    val named: Map<String, Int> = count(text)
    /** The one currency of the document; a stray mention of another does not make it a second. */
    val only: String? = single(named)
    private val literal = mutableMapOf<String, Boolean>()

    /** The currency of a price in [part] for which a model said [stated], or null when the document leaves it open. */
    fun of(stated: String?, part: String): String? {
        val said = stated?.trim()?.takeIf { it.isNotEmpty() }?.let { s -> MARKS.entries.firstOrNull { it.value.word.matches(s) || it.value.sign.matches(s) }?.key ?: s.uppercase() }
        return when {
            only != null -> only
            named.isEmpty() -> said ?: HOME
            said != null && (said in named || literal.getOrPut(said) { Regex("(?<![A-Za-z])${Regex.escape(said)}(?![A-Za-z])").containsMatchIn(text) }) -> said
            else -> single(count(part))
        }
    }

    /** [sign] is a currency wherever it stands; [word] only beside a number or a word for price. */
    private class Mark(sign: String, word: String) {
        val sign = Regex(sign)
        val word = Regex(word)
        // Not inside a code: "56JD16" and "SR201" name no currency.
        val beside = Regex("""(?<![A-Za-z\d])(?:$word)(?:\s{1,2}\d|\d[\d,]*\.\d{2,3}(?!\d))|(?<![A-Za-z\d.,])\d[\d.,]*\s{0,2}(?:$word)(?![A-Za-z\d])""")
        val alone = Regex("""(?<![A-Za-z\d])(?:$word)(?![A-Za-z\d])""")
    }

    companion object {
        const val HOME = "JOD"
        private const val NEVER = "(?!)"
        private val MARKS = linkedMapOf(
            "JOD" to Mark("دينار أردني|د\\.أ", "JOD|JDs?|دينار"), "USD" to Mark("\\$", "USD|دولار"), "EUR" to Mark("€", "EUR|Euros?|يورو"),
            "GBP" to Mark("£", "GBP"), "INR" to Mark("₹|₨", "INR|Rs\\.?|Rupees?"), "AED" to Mark(NEVER, "AED|Dhs?\\.?|درهم"), "SAR" to Mark("﷼", "SAR|SR|ريال"),
            "EGP" to Mark(NEVER, "EGP|L\\.E\\.?|جنيه"), "KWD" to Mark("د\\.ك", "KWD"), "QAR" to Mark(NEVER, "QAR"), "BHD" to Mark(NEVER, "BHD"), "OMR" to Mark(NEVER, "OMR"),
            "ILS" to Mark("₪", "ILS|NIS"), "TRY" to Mark("₺", "TRY|TL"), "CNY" to Mark(NEVER, "CNY|RMB"), "JPY" to Mark(NEVER, "JPY"), "CHF" to Mark(NEVER, "CHF"),
        )
        private val PRICE = Regex("""(?i)\bprices?\b|\bMRP\b|\bL\.?P\.?(?![A-Za-z])|\bcurrency\b|\bcost\b|سعر|أسعار|السعر""")

        private fun count(text: String): Map<String, Int> {
            val about = text.lineSequence().filter { PRICE.containsMatchIn(it) }.joinToString("\n")
            return MARKS.mapValues { (_, m) -> m.sign.findAll(text).count() + m.beside.findAll(text).count() + m.alone.findAll(about).count() }.filterValues { it > 0 }
        }

        private fun single(named: Map<String, Int>): String? = named.maxByOrNull { it.value }?.takeIf { it.value * 10 >= named.values.sum() * 9 }?.key
    }
}
