package com.rfp.service

/**
 * What the name of a property says, without asking a model: which names are one property, which can never be, and the unit.
 *
 * A catalog names a property anew on every page. A model is asked about the names of a class after an import, but it overlooks
 * some, and rare names have no definition and are not shown to it. What follows from the words alone is decided here, for any
 * catalog. Whether two names may be joined is still up to the products: one that states two different values has two properties.
 */
object PropertyNames {

    /** The breaking capacity a name speaks of. The three are different figures of one breaker and never the same property. */
    private enum class Grade { ULTIMATE, SERVICE, NOMINAL }

    /** [grade] is null for a plain "breaking capacity", [condition] is the voltage in the name, as in `breaking_capacity_415v_ka`. */
    private data class Breaking(val grade: Grade?, val condition: String?)

    /** Groups of [names] that by their words are one property; the products have the last word. */
    fun groups(names: Collection<String>): List<List<String>> =
        names.groupBy(::key).values.filter { it.size > 1 }

    /** The names of [names] that give the breaking capacity a buyer asks for: the ultimate one, and those that do not say which. */
    fun breakingCapacities(names: Collection<String>): List<String> {
        val read = names.associateWith(::breaking).filterValues { it != null }
        // Beside a nominal capacity a plain name can mean either.
        if (read.values.any { it!!.grade == Grade.NOMINAL }) return read.filterValues { it!!.grade == Grade.ULTIMATE }.keys.toList()
        return read.filterValues { it!!.grade == null || it.grade == Grade.ULTIMATE }.keys.toList()
    }

    /** Whether [name] is a breaking capacity of any kind, under whatever name. */
    fun isBreakingCapacity(name: String): Boolean = breaking(name) != null

    /** [translations] (old name to new) without those that would put ratings at two voltages under one name and lose which is which. */
    fun keepingVoltages(translations: Map<String, String>): Map<String, String> {
        val mixed = translations.entries.groupBy({ it.value }, { breakingVoltage(it.key) }).filterValues { it.filterNotNull().distinct().size > 1 }.keys
        return translations.filter { (old, new) -> new !in mixed || breakingVoltage(old) == null }
    }

    /** Whether [name] says which of the breaking capacities it means. */
    fun saysWhich(name: String): Boolean = breaking(name)?.grade != null

    /** Two names that state different things, whatever a model says: Icu and Ics, or a rating at 240 V and one at 480 V. */
    fun apart(a: String, b: String): Boolean {
        val (one, other) = condition(a) to condition(b)
        if (one != null && other != null && one != other) return true
        val (x, y) = (breaking(a) ?: return false) to (breaking(b) ?: return false)
        return x.grade != null && y.grade != null && x.grade != y.grade
    }

    /** The voltage a breaking capacity in [name] holds for, when the name says so. */
    fun breakingVoltage(name: String): String? = breaking(name)?.condition

    /** The property among [names] that states the voltage breaking capacities hold for. */
    fun voltageProperty(names: Collection<String>): String =
        names.filter { n -> words(n).let { w -> "voltage" in w && w.any { it in BREAKS } && w.all { it in BREAKING_WORDS || it == "voltage" || it == "v" } } }.minOrNull() ?: "breaking_capacity_voltage_v"

    /** The one of [known] that [asked] is another name for, or null when there is none or more than one. */
    fun find(asked: String, known: Collection<String>): String? {
        known.filter { key(it) == key(asked) }.singleOrNull()?.let { return it }
        val said = breaking(asked)?.takeIf { it.grade != Grade.SERVICE && it.grade != Grade.NOMINAL } ?: return null
        // The voltage would be lost with the name, so a name that states one waits for a person or a known alias.
        if (said.condition != null) return null
        val all = breakingCapacities(known)
        val meant = if (said.grade == null) all else all.filter(::saysWhich).ifEmpty { all }
        return meant.singleOrNull()?.takeIf { breaking(it)?.condition == null }
    }

    /** The unit [name] says its number is in, which outranks what a model put down for it. */
    fun unit(name: String): String? {
        val plain = name.lowercase()
        fun suffix(of: String) = AttributeSchemaService.UNIT_SUFFIXES.entries.firstOrNull { of.endsWith("_${it.key}") }?.value
        return suffix(plain) ?: suffix(plain.removeSuffix("_max").removeSuffix("_min")) ?: LEADING[plain.substringBefore('_')]?.takeIf { '_' in plain }
    }

    private fun key(name: String): String {
        val all = words(name)
        // Only in front: the "no" of `no_aux_contacts` is a normally open contact.
        val counted = if (all.size > 2 && all[0] in setOf("number", "no", "num") && all[1] == "of") all.drop(2) else all
        return counted.map { w -> SPELLINGS[w] ?: if (w.length > 3 && w.endsWith("s") && !w.endsWith("ss")) w.dropLast(1) else w }.sorted().joinToString(" ")
    }

    private fun words(name: String): List<String> = name.lowercase().split('_', ' ', '-').filter { it.isNotEmpty() }

    private fun breaking(name: String): Breaking? {
        val all = words(name)
        val said = all.filterNot { VOLTAGE.matches(it) }
        if (said.lastOrNull() != "ka" || said.any { it !in BREAKING_WORDS }) return null
        val names = said.any { it in BREAKS } || "short" in said && "capacity" in said
        if (!names) return null
        val grade = when {
            "ics" in said || "service" in said -> Grade.SERVICE
            "icn" in said -> Grade.NOMINAL
            "icu" in said || "ultimate" in said -> Grade.ULTIMATE
            else -> null
        }
        return Breaking(grade, condition(name))
    }

    private fun condition(name: String): String? =
        words(name).mapNotNull { VOLTAGE.matchEntire(it) }.singleOrNull()?.let { it.groupValues[1] + if (it.groupValues[2] == "dc" || "dc" in words(name)) " dc" else "" }

    private val VOLTAGE = Regex("""(\d{2,5})v(ac|dc)?""")
    private val BREAKS = setOf("breaking", "interrupting", "rupturing", "icu", "ics", "icn")
    private val BREAKING_WORDS = BREAKS + setOf("capacity", "rating", "rated", "short", "circuit", "current", "ultimate", "service", "ac", "at", "ka")
    private val SPELLINGS = mapOf("rating" to "rated", "amps" to "amp", "dia" to "diameter", "temp" to "temperature", "max" to "maximum", "min" to "minimum")
    /** A unit in front, as in `hp_3_phase_240v`. */
    private val LEADING = mapOf("hp" to "hp", "kw" to "kW", "amps" to "A")
}
