package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.rfp.domain.AttributeDef
import com.rfp.service.PropertyNames
import com.rfp.service.tender.Units

/** Properties whose failure can injure someone or get a submittal rejected; never set aside to find a product (§6.2). */
object SafetyCritical {
    fun byName(name: String): Boolean = NAMES.containsMatchIn(name) || PropertyNames.isBreakingCapacity(name)

    private val NAMES = Regex("""(^|_)(breaking_capacity|short_circuit|interrupting_rating|voltage|pressure_rating|working_pressure|max_pressure|ip_rating|insulation_class|thermal_class|fire_rating|hazardous|explosion)""")
}

/**
 * Quantities that have to fit, whatever `attribute_def.match_op` says. A model fills that in per class, and it often reads a
 * size as "at least" or "at most": then a 60 A fuse answers a request for 17.5 A, and a 228 in belt one for 56 in. What decides
 * here is the kind of quantity, taken from the unit and the last word of the property's name, so it holds for any catalog.
 *
 * Load, torque, power, flow, pressure, temperature, voltage and the like are left as the class defines them, and so is a
 * limit (`max_bore_dia_in`, `amp_range_min_a`): for those more, or less, really can be better.
 */
object HasToFit {
    /** [Requirement.FITS], [Requirement.NEAR], or null for a quantity the class decides about. */
    fun of(def: AttributeDef): String? {
        val words = def.name.lowercase().split('_').filter { it.isNotEmpty() }
        if (def.matchOp !in DIRECTED || words.any { it in LIMITS }) return null
        val className = def.productClass.name
        val unit = Units.ofProperty(def.name).takeIf { words.size > 1 }
        return when {
            unit?.let(Units::dimension) == "speed" || words == listOf("rpm") -> Requirement.NEAR.takeUnless { speedLimit(words, className) }
            unit?.let(Units::dimension) == "frequency" -> Requirement.FITS
            unit?.let(Units::dimension) == "length" || words.last() in LENGTHS -> Requirement.FITS.takeUnless { words.any { it in REACHES } || words.first() == "head" && words.size == 2 }
            unit in SECTIONS || words.last() in COUNTS || words.last() in CAPACITANCE -> Requirement.FITS
            // A bigger contactor will do. A bigger fuse no longer protects anything.
            unit?.let(Units::dimension) == "current" || words.any { it in CURRENTS } -> Requirement.FITS.takeIf { protects(words, className) }
            else -> null
        }
    }

    /** The speed a motor turns at, which the catalog may give as that of its field instead. */
    fun runs(name: String, className: String): Boolean {
        val words = name.lowercase().split('_').filter { it.isNotEmpty() }
        return words.lastOrNull() == "rpm" && words.none { it in LIMITS || it == "output" || it == "input" } && !StandIn.isFieldSpeed(name) && !speedLimit(words, className)
    }

    /** The speed a bearing, coupling or grinding wheel can take, or what may be put into a reducer. */
    private fun speedLimit(words: List<String>, className: String) =
        "at" in words || ACCESSORY.containsMatchIn(className) || "nameplate" !in words && "output" !in words && TAKES_SPEED.containsMatchIn(className)

    private fun protects(words: List<String>, className: String) =
        words.none { it in FAULTS } && (words.any { it in TRIPS } || PROTECTIVE.containsMatchIn(className) && !HOLDER.containsMatchIn(className))

    private val DIRECTED = setOf("gte", "lte")
    private val LIMITS = setOf("max", "min", "maximum", "minimum", "limit", "limiting", "allowable", "permissible", "range")
    private val LENGTHS = setOf("dia", "diameter", "od", "id", "bore", "length", "width", "height", "depth", "thickness", "pitch", "ratio", "size")
    private val REACHES = setOf("travel", "reach", "distance", "clearance", "tolerance", "lift", "visibility", "altitude", "misalignment")
    private val SECTIONS = setOf("mm2", "awg")
    private val COUNTS = setOf("poles", "pole", "phase", "phases", "teeth", "groove", "grooves", "rib", "ribs", "core", "cores", "strands", "rows")
    private val CAPACITANCE = setOf("mfd", "uf", "nf", "pf", "capacitance")
    private val CURRENTS = setOf("amps", "amp", "ampere", "amperes", "amperage", "current")
    private val FAULTS = setOf("ka", "breaking", "interrupting", "short", "withstand", "making", "icu", "ics", "icw", "leakage")
    private val TRIPS = setOf("trip", "tripping", "fuse")
    private val PROTECTIVE = Regex("""fuse|breaker|\b(mccb|mcb|acb|rcbo|rccb)|overload|starter heater|thermal unit""", RegexOption.IGNORE_CASE)
    private val HOLDER = Regex("""(block|holder|base|carrier|contacts?|kit|cover|enclosure|accessory|accessories)$""", RegexOption.IGNORE_CASE)
    private val ACCESSORY = Regex("""(kit|accessory|accessories)$""", RegexOption.IGNORE_CASE)
    private val TAKES_SPEED = Regex("""coupling|bearing|wheel|dis[ck]|blade|brake|clutch|joint|belt|chain|pulley|sheave|sprocket|reducer|gearbox|encoder|cutter|drill|\bbit|brush""", RegexOption.IGNORE_CASE)
}

/** One thing the tender asks for, ready to be compared. */
data class Requirement(
    val name: String,
    /** `eq`, `gte`, `lte`, `gt`, `lt`, `range_contains`, `superset`, `brand`, [FITS], [NEAR], [SLIP] or [UNDEFINED]. */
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
    /** The property that answers for this speed when a product does not state it, see [StandIn]. */
    val fieldSpeed: String? = null,
    /** `ac` or `dc`, when the tender says which for a voltage. */
    val current: String? = null,
) {
    /** How a product's text ends when it states the other one. A pattern for SQL, made only from these two words. */
    val otherCurrent: String? get() = when (current) { "ac" -> "d[.]?c[.]?"; "dc" -> "a[.]?c[.]?"; else -> null }

    /**
     * The words asked for, when a longer name could be a kind of it: "Male Plain" is male. Only for properties that name a kind,
     * because brass-plated steel is not brass. A longer name is never wrong and seldom right by itself, since "Copper Clad
     * Aluminium" starts with copper too; [HardFilter] decides which. Plain letters, so nothing in it needs escaping.
     */
    val kind: String? get() {
        if (op != "eq" || value.num != null || !KIND.containsMatchIn(name) || THING.containsMatchIn(name)) return null
        val asked = value.txt.replace(Regex("""[\s‐‑-]+"""), " ").trim()
        return if (asked.length >= 3 && asked.all { it in 'a'..'z' || it == ' ' }) asked else null
    }

    /** What was asked for, as a client would read it. */
    val text: String get() = SIGNS[op].orEmpty() + plain(stated).let { if (current != null && BARE.matches(it)) "$it V ${current.uppercase()}" else withUnit(it) }

    /** [value] with the unit it is compared in, when it is a bare number. */
    fun withUnit(value: String): String = if (unit != null && BARE.matches(value)) "$value $unit" else value

    companion object {
        const val BRAND = "brand"
        /** A number whose property the class does not define: nobody has said whether more of it is better or worse. */
        const val UNDEFINED = "undefined"
        /** The size asked for, but for rounding between units, see [HasToFit]. */
        const val FITS = "fits"
        /** About the number asked for: a speed, or a size the tender calls approximate. */
        const val NEAR = "near"
        /** The speed of the field for the speed under load, which is up to a tenth lower. */
        const val SLIP = "slip"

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
                    StandIn.isFieldSpeed(name) && value.num != null -> SLIP
                    // A class that asks for exactly this value, as gearmotors do for their speed, is left at that.
                    def != null -> HasToFit.of(def)?.let { if (comparators[asked] == "approx") NEAR else it } ?: def.matchOp
                    else -> "eq"
                }
                // "At least" means nothing for a word, so such a pair is compared for equality.
                Requirement(name, if (op in NUMERIC && value.num == null) "eq" else op, value, stated, fixed, safety,
                    informational = def?.requiredForCompliance == false && !fixed, unit = def?.canonicalUnit?.let { PropertyNames.unit(name) ?: it }, known = def != null,
                    fieldSpeed = StandIn.FIELD_SPEED.takeIf { value.num != null && op in SPEEDS && def != null && HasToFit.runs(name, def.productClass.name) },
                    current = if (value.num != null && Units.ofProperty(name)?.let(Units::dimension) == "voltage") IndexValue.current("$stated ${printed[asked].orEmpty()}") else null)
            }
        }

        private val KIND = Regex("""(^|_)(type|style)$""")
        private val THING = Regex("""accessory|product|item""")

        private val SIGNS = mapOf("gte" to ">=", "gt" to ">", "lte" to "<=", "lt" to "<")
        private val BARE = Regex("""[\d.,/ –-]+""")
        private fun plain(value: Any?): String = when (value) {
            is Double -> if (value % 1.0 == 0.0 && Math.abs(value) < 1e15) value.toLong().toString() else java.math.BigDecimal(value.toString()).toPlainString()
            is java.math.BigDecimal -> value.toPlainString()
            else -> value.toString().trim()
        }

        private val STATED = setOf("gte", "lte", "gt", "lt")
        internal val NUMERIC = STATED + "range_contains" + NEAR + FITS + SLIP
        private val SPEEDS = setOf("eq", NEAR, FITS)
    }
}
