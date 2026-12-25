package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.catalog.ClassResolver
import com.rfp.service.catalog.ValueNormalizer

/** Text as rules, aliases and remembered corrections compare it: digits in one script, no case, no punctuation. */
fun phrase(text: String): String = ClassResolver.normalize(ValueNormalizer.latinDigits(text))

/** What a condition is asked about: a line or a product. Null when it does not state [field]. */
fun interface Facts { fun of(field: String): IndexValue? }

/**
 * A condition of the rule language (§6.6):
 *
 *     {"field": "origin", "op": "in", "value": ["Germany", "France"]}
 *     {"all": [..]}   {"any": [..]}   {"not": {..}}
 *
 * Operators: `eq`, `in`, `gte`, `lte`, `contains` (a whole word or phrase).
 * Fields of a line: `text` (all of it), `description`, `class` and its properties. Of a product: `id`, `mpn`, `name`, `brand`, `class`,
 * `supplier` and its properties.
 *
 * [test] answers null when a value is not stated. A rule must not treat "we do not know" as yes or as no.
 */
sealed interface Condition {
    fun test(facts: Facts): Boolean?
    val fields: Set<String>

    data class All(val parts: List<Condition>) : Condition {
        override fun test(facts: Facts) = parts.map { it.test(facts) }.let { if (false in it) false else if (null in it) null else true }
        override val fields get() = parts.flatMap { it.fields }.toSet()
    }
    data class AnyOf(val parts: List<Condition>) : Condition {
        override fun test(facts: Facts) = parts.map { it.test(facts) }.let { if (true in it) true else if (null in it) null else false }
        override val fields get() = parts.flatMap { it.fields }.toSet()
    }
    data class Not(val part: Condition) : Condition {
        override fun test(facts: Facts) = part.test(facts)?.not()
        override val fields get() = part.fields
    }
    data class Leaf(val field: String, val op: String, val values: List<IndexValue>) : Condition {
        override val fields get() = setOf(field)
        override fun test(facts: Facts): Boolean? {
            val have = facts.of(field) ?: return null
            return when (op) {
                "contains" -> values.any { " ${phrase(it.txt)} " in " ${phrase(have.txt)} " }
                "gte" -> (have.numHi ?: have.num ?: return null) >= values.single().num!!
                "lte" -> (have.num ?: return null) <= values.single().num!!
                else -> values.any { same(have, it) }
            }
        }
        private fun same(a: IndexValue, b: IndexValue) = when {
            field == "brand" -> phrase(a.txt).let { x -> phrase(b.txt).let { y -> x == y || x.startsWith("$y ") || y.startsWith("$x ") } }
            a.num != null && b.num != null && a.numHi == null -> a.num == b.num
            field in TEXTS -> phrase(a.txt) == phrase(b.txt)
            else -> a.txt == b.txt
        }
    }

    companion object {
        private val TEXTS = setOf("text", "description", "name", "class", "supplier")
        private val OPS = setOf("eq", "in", "gte", "lte", "contains")
        private val FIELD = Regex("[a-z][a-z0-9_]*")
        private const val MAX_DEPTH = 5
        private const val MAX_PARTS = 50
        private const val MAX_TEXT = 10_000

        /** Strict: a rule with a misspelt key would otherwise do nothing, and nobody would notice. */
        fun parse(node: JsonNode, depth: Int = 0): Condition {
            require(node.isObject) { "A condition is an object" }
            require(depth < MAX_DEPTH) { "Conditions are nested too deeply" }
            val keys = node.fieldNames().asSequence().toSet()
            fun parts(key: String) = node[key].also { require(it.isArray && it.size() in 1..MAX_PARTS) { "'$key' takes a list of 1 to $MAX_PARTS conditions" } }.map { parse(it, depth + 1) }
            return when (keys) {
                setOf("all") -> All(parts("all"))
                setOf("any") -> AnyOf(parts("any"))
                setOf("not") -> Not(parse(node["not"], depth + 1))
                setOf("field", "op", "value") -> leaf(node)
                else -> throw IllegalArgumentException("A condition is either all, any, not, or field with op and value; this one has: ${keys.joinToString().ifEmpty { "nothing" }}")
            }
        }

        private fun leaf(node: JsonNode): Leaf {
            val field = node["field"].asText()
            val op = node["op"].asText()
            require(FIELD.matches(field)) { "'$field' is not a valid field name" }
            require(op in OPS) { "'$op' is not an operator; use one of ${OPS.joinToString()}" }
            val raw = node["value"].let { if (it.isArray) it.toList() else listOf(it) }
            require(raw.size in 1..MAX_PARTS && raw.all { it.isValueNode && !it.isNull && it.asText().isNotBlank() && it.asText().length <= MAX_TEXT }) { "'$field' needs a value" }
            require(raw.size == 1 || op == "in" || op == "contains") { "'$op' takes one value; use 'in' for several" }
            val values = raw.map { v -> IndexValue.of(field, if (v.isNumber) v.decimalValue().toPlainString() else v.asText())!! }
            require(op !in setOf("gte", "lte") || values.single().num != null) { "'$op' needs a number" }
            // "-" would normalise to nothing, and nothing is part of every text.
            require(op != "contains" || values.all { phrase(it.txt).isNotEmpty() }) { "'$field' needs a word to look for" }
            return Leaf(field, op, values)
        }
    }
}

/** A rule's conditions: on the line ([whenLine]) and on the product, and the part number of what it adds. */
data class RulePredicate(val whenLine: Condition?, val product: Condition?, val accessoryMpn: String?) {
    companion object {
        private val mapper = ObjectMapper()

        fun parse(json: String, type: String, scope: String): RulePredicate {
            val node = runCatching { mapper.readTree(json) }.getOrNull()
            require(node != null && node.isObject) { "The conditions are not valid JSON" }
            val unknown = node.fieldNames().asSequence().toSet() - setOf("when", "product", "accessory")
            require(unknown.isEmpty()) { "Unknown part of a rule: ${unknown.joinToString()}" }
            val accessory = node["accessory"]?.let { a ->
                require(a.isObject && a.size() == 1 && a["mpn"]?.isTextual == true && a["mpn"].asText().isNotBlank()) { "An accessory is given by its part number: {\"mpn\": \"...\"}" }
                a["mpn"].asText().trim()
            }
            val parsed = RulePredicate(node["when"]?.let { Condition.parse(it) }, node["product"]?.let { Condition.parse(it) }, accessory)
            require((type == "accessory_bundle") == (accessory != null)) { if (accessory == null) "This rule needs the accessory it adds" else "Only an accessory rule adds one" }
            when (type) {
                // Without this, one careless rule would remove or demand everything.
                "exclude", "prefer" -> require(parsed.product != null || scope == "principal") { "Say which products this rule is about" }
                "require" -> require(parsed.product != null) { "Say what a product must be" }
                "equal_allowed", "equal_forbidden" -> require(parsed.product == null) { "This rule is about the line, not about products" }
            }
            return parsed
        }
    }
}
