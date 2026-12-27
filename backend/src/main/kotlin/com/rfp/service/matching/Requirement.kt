package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.rfp.domain.AttributeDef
import com.rfp.service.tender.Units

/** Properties whose failure can injure someone or get a submittal rejected; never set aside to find a product (§6.2). */
object SafetyCritical {
    fun byName(name: String): Boolean = NAMES.containsMatchIn(name)

    private val NAMES = Regex("""(^|_)(breaking_capacity|short_circuit|interrupting_rating|voltage|pressure_rating|working_pressure|max_pressure|ip_rating|insulation_class|fire_rating|hazardous|explosion)""")
}

/**
 * The speed a motor runs at, or a speed reducer turns at. More of it is not better: a pump on a 3,520 rpm motor instead of a 1,750 rpm one is driven at
 * twice its speed. Decided here because a model fills in `attribute_def.match_op`, and often reads a speed as "at least" or, for a reducer, "at most".
 */
object RunningSpeed {
    fun of(def: AttributeDef): Boolean = NAMEPLATE.matches(def.name) || (NOMINAL.matches(def.name) && MOTOR.containsMatchIn(def.productClass.name)) ||
        (OUTPUT.matches(def.name) && REDUCER.containsMatchIn(def.productClass.name))

    private val NAMEPLATE = Regex("""(motor_)?nameplate_(speed_)?rpm""")
    /** On a coupling or a grinding wheel the same names are a limit, so they count only for a motor. */
    private val NOMINAL = Regex("""((motor|rated|nominal|full_load|output|shaft)_)*(speed_)?rpm""")
    private val MOTOR = Regex("""motors?$""", RegexOption.IGNORE_CASE)
    /** Only what comes out of a reducer: its input or rated speed is what it can take. */
    private val OUTPUT = Regex("""output_(shaft_)?(speed_)?rpm""")
    private val REDUCER = Regex("""(reducer|gearbox)(e?s)?$""", RegexOption.IGNORE_CASE)
}

/** One thing the tender asks for, ready to be compared. */
data class Requirement(
    val name: String,
    /** `eq`, `gte`, `lte`, `gt`, `lt`, `range_contains`, `superset`, `brand`, [NEAR] or [UNDEFINED]. */
    val op: String,
    val value: IndexValue,
    /** As the line states it, for display. */
    val stated: Any?,
    /** Never set aside, however few products that leaves. */
    val fixed: Boolean,
    /** Failing it can injure someone or get a submittal rejected. */
    val safety: Boolean = false,
    /** Shown with its verdict, and decides nothing (`attribute_def.required_for_compliance`). */
    val informational: Boolean = false,
    val unit: String? = null,
    /** The class defines this property. */
    val known: Boolean = true,
    /** `ac` or `dc`, when the tender says which for a voltage. */
    val current: String? = null,
) {
    /** How a product's text ends when it states the other one. A pattern for SQL, made only from these two words. */
    val otherCurrent: String? get() = when (current) { "ac" -> "d[.]?c[.]?"; "dc" -> "a[.]?c[.]?"; else -> null }

    /**
     * A pattern for SQL that a longer name of the kind asked for meets: "Male Plain" is male. Only for properties that name a
     * kind, because brass-plated steel is not brass, and not when the rest adds a second thing ("ball on motor, needle on
     * case") or makes it another one ("keypad cable"). Made of plain letters, so nothing in it needs escaping.
     */
    val narrower: String? get() {
        if (op != "eq" || value.num != null || !KIND.containsMatchIn(name) || THING.containsMatchIn(name)) return null
        val asked = value.txt.replace(Regex("""[\s‐‑-]+"""), " ").trim()
        return if (asked.length >= 3 && asked.all { it in 'a'..'z' || it == ' ' }) "^$asked(?!.*\\m($MIXES)\\M)[ ][a-z ]+$" else null
    }

    /** What was asked for, as a client would read it. */
    val text: String get() = SIGNS[op].orEmpty() + plain(stated).let { if (current != null && BARE.matches(it)) "$it V ${current.uppercase()}" else withUnit(it) }

    /** [value] with the unit it is compared in, when it is a bare number. */
    fun withUnit(value: String): String = if (unit != null && BARE.matches(value)) "$value $unit" else value

    companion object {
        const val BRAND = "brand"
        /** A number whose property the class does not define: nobody has said whether more of it is better or worse. */
        const val UNDEFINED = "undefined"
        /** About the number asked for, see [RunningSpeed]. */
        const val NEAR = "near"

        /**
         * [attributes] is the matcher's view of the line; [contract] the full Line Contract, which knows whether the
         * tender said "at least" (null for a line extracted before it existed). [names]: what the products call a property the
         * line calls something else.
         */
        fun of(attributes: Map<String, Any?>, contract: JsonNode?, defs: Map<String, AttributeDef>, names: Map<String, String> = emptyMap()): List<Requirement> {
            val comparators = contract?.get("attributes")?.associate { it.path("name").asText() to it.path("comparator").asText("eq") }.orEmpty()
            val printed = contract?.get("attributes")?.associate { it.path("name").asText() to "${it.path("unit").asText("")} ${it.path("source_span").asText("")}" }.orEmpty()
            return attributes.mapNotNull { (asked, stated) ->
                val name = names[asked] ?: asked
                val value = IndexValue.of(name, stated) ?: return@mapNotNull null
                if (name == BRAND) return@mapNotNull Requirement(name, BRAND, value, stated, fixed = true)
                val def = defs[name]
                val safety = def?.safetyCritical ?: SafetyCritical.byName(name)
                val fixed = def?.required == true || safety
                val op = when {
                    value.numHi != null -> "range_contains"
                    // The tender's own "min." or "max." outranks the usual sense of the property.
                    comparators[asked] in STATED && value.num != null -> comparators.getValue(asked)
                    def == null && value.num != null -> UNDEFINED
                    // A class that asks for exactly this speed, as gearmotors do, is left at that.
                    def != null && def.matchOp != "eq" && RunningSpeed.of(def) -> NEAR
                    else -> def?.matchOp ?: "eq"
                }
                // "At least" means nothing for a word, so such a pair is compared for equality.
                Requirement(name, if (op in NUMERIC && value.num == null) "eq" else op, value, stated, fixed, safety,
                    informational = def?.requiredForCompliance == false && !fixed, unit = def?.canonicalUnit, known = def != null,
                    current = if (value.num != null && Units.ofProperty(name)?.let(Units::dimension) == "voltage") IndexValue.current("$stated ${printed[asked].orEmpty()}") else null)
            }
        }

        private val KIND = Regex("""(^|_)(type|style)$""")
        private val THING = Regex("""accessory|product|item""")
        private const val MIXES = "and|or|on|except|not|without|start|run|kit|cable|holder|bracket|cover|adapter|set|spare"

        private val SIGNS = mapOf("gte" to ">=", "gt" to ">", "lte" to "<=", "lt" to "<")
        private val BARE = Regex("""[\d.,/ –-]+""")
        private fun plain(value: Any?): String = when (value) {
            is Double -> if (value % 1.0 == 0.0 && Math.abs(value) < 1e15) value.toLong().toString() else java.math.BigDecimal(value.toString()).toPlainString()
            is java.math.BigDecimal -> value.toPlainString()
            else -> value.toString().trim()
        }

        private val STATED = setOf("gte", "lte", "gt", "lt")
        internal val NUMERIC = STATED + "range_contains" + NEAR
    }
}
