package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.rfp.domain.AttributeDef

/** Properties whose failure can injure someone or get a submittal rejected; never set aside to find a product (§6.2). */
object SafetyCritical {
    fun byName(name: String): Boolean = NAMES.containsMatchIn(name)

    private val NAMES = Regex("""(^|_)(breaking_capacity|short_circuit|interrupting_rating|voltage|pressure_rating|working_pressure|max_pressure|ip_rating|insulation_class|fire_rating|hazardous|explosion)""")
}

/** One thing the tender asks for, ready to be compared. */
data class Requirement(
    val name: String,
    /** `eq`, `gte`, `lte`, `gt`, `lt`, `range_contains`, `superset` or `brand`. */
    val op: String,
    val value: IndexValue,
    /** As the line states it, for display. */
    val stated: Any?,
    /** Never set aside, however few products that leaves. */
    val fixed: Boolean,
) {
    companion object {
        const val BRAND = "brand"

        /**
         * [attributes] is the matcher's view of the line; [contract] the full Line Contract, which knows whether the
         * tender said "at least" (null for a line extracted before it existed).
         */
        fun of(attributes: Map<String, Any?>, contract: JsonNode?, defs: Map<String, AttributeDef>): List<Requirement> {
            val comparators = contract?.get("attributes")?.associate { it.path("name").asText() to it.path("comparator").asText("eq") }.orEmpty()
            return attributes.mapNotNull { (name, stated) ->
                val value = IndexValue.of(name, stated) ?: return@mapNotNull null
                if (name == BRAND) return@mapNotNull Requirement(name, BRAND, value, stated, fixed = true)
                val def = defs[name]
                val op = when {
                    value.numHi != null -> "range_contains"
                    // The tender's own "min." or "max." outranks the usual sense of the property.
                    comparators[name] in STATED && value.num != null -> comparators.getValue(name)
                    else -> def?.matchOp ?: "eq"
                }
                // "At least" means nothing for a word, so such a pair is compared for equality.
                Requirement(name, if (op in NUMERIC && value.num == null) "eq" else op, value, stated,
                    fixed = def?.required == true || (def?.safetyCritical ?: SafetyCritical.byName(name)))
            }
        }

        private val STATED = setOf("gte", "lte", "gt", "lt")
        internal val NUMERIC = STATED + "range_contains"
    }
}
