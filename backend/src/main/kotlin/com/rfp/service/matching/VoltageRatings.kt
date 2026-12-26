package com.rfp.service.matching

import com.rfp.service.tender.Units

/**
 * The voltages of a value that states several: `600V AC/300V DC`, `24V AC; 24V DC`, `115/230 V`. A rating that names
 * neither AC nor DC counts as both, as a single voltage without one does.
 */
data class VoltageRatings(val ac: List<Double>, val dc: List<Double>) {
    companion object {
        /** Null unless all of [text] is read: a range or a remark left over could change what the numbers mean. */
        fun of(name: String, text: String): VoltageRatings? {
            if (Units.ofProperty(name)?.let(Units::dimension) != "voltage") return null
            val clean = text.lowercase().trim()
            if (!ALL.matches(clean)) return null
            val ac = mutableListOf<Double>()
            val dc = mutableListOf<Double>()
            var label = ""
            // From the end, because "208/240V AC" and "24, 120 V AC" say it once, after the last number.
            GROUP.findAll(clean).toList().asReversed().forEach { m ->
                val (number, unit, current) = m.destructured
                if (unit.isNotEmpty() || current.isNotEmpty()) label = current
                if ("ac" in label || label.isEmpty()) ac += number.toDouble()
                if ("dc" in label || label.isEmpty()) dc += number.toDouble()
            }
            return VoltageRatings(ac.distinct().sorted(), dc.distinct().sorted())
        }

        private const val RATING = """(\d+(?:\.\d+)?)\s*(volts?|v)?\s*(ac\s*/\s*dc|ac|dc)?"""
        private val GROUP = Regex(RATING)
        // A comma needs a space after it, or 1,200 V would be 1 V and 200 V.
        private val ALL = Regex("""$RATING(?:\s*(?:[/;&]|,\s|\bor\b|\band\b)\s*$RATING)*""")
    }
}
