package com.rfp.service.tender

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.math.BigDecimal

/** What the model said about a line, before any of it is believed. */
data class AnswerLine(
    val rows: List<Int>,
    val lineNo: String?,
    val className: String?,
    val classConfidence: Double?,
    val description: String?,
    val qty: LineQty?,
    val brands: List<LineBrand>,
    val equalAllowed: Boolean?,
    val equalSpan: String?,
    val standards: List<String>,
    val attributes: List<LineAttribute>,
    val inheritFrom: String?,
    val composite: Boolean,
    val parts: List<LinePart>,
)

data class AnswerSkip(val rows: List<Int>, val reason: SkipReason)

data class WindowAnswer(val lines: List<AnswerLine>, val skips: List<AnswerSkip>)

/**
 * Reads a window's answer entry by entry. An entry that does not fit the contract is dropped rather than patched:
 * its rows are then unaccounted for, which is what asks for them again. The same goes for an answer cut off half
 * way, whose complete entries are kept.
 */
object WindowAnswerParser {
    private val mapper = JsonMapper.builder().findAndAddModules()
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()

    fun parse(text: String): WindowAnswer {
        val lines = mutableListOf<AnswerLine>()
        val skips = mutableListOf<AnswerSkip>()
        val start = text.indexOf('{')
        if (start < 0) return WindowAnswer(lines, skips)
        try {
            mapper.factory.createParser(text.substring(start)).use { parser ->
                parser.nextToken()
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    val field = parser.currentName()
                    if (parser.nextToken() != JsonToken.START_ARRAY) { parser.skipChildren(); continue }
                    entries(parser) { node ->
                        when (field) {
                            "lines" -> line(node)?.let { lines += it }
                            "skips" -> skip(node)?.let { skips += it }
                        }
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Cut off or malformed from here on; what came before stands.
        }
        return WindowAnswer(lines, skips)
    }

    private fun entries(parser: JsonParser, each: (JsonNode) -> Unit) {
        while (parser.nextToken().let { it != JsonToken.END_ARRAY && it != null }) each(mapper.readTree(parser))
    }

    private fun skip(node: JsonNode): AnswerSkip? {
        val rows = rows(node) ?: return null
        return AnswerSkip(rows, SkipReason.of(node.text("reason")))
    }

    private fun line(node: JsonNode): AnswerLine? {
        val rows = rows(node) ?: return null
        val qty = node["qty"]?.takeIf { it.isObject }
        return AnswerLine(
            rows = rows,
            lineNo = node.text("line_no"),
            className = node.text("class"),
            classConfidence = node["class_confidence"]?.takeIf { it.isNumber }?.asDouble()?.coerceIn(0.0, 1.0),
            description = node.text("description"),
            qty = qty?.let {
                LineQty(it.number("value") ?: return@let null, it.text("unit"), it.confidence(), it.text("source_span") ?: return@let null)
            },
            brands = node.list("brands") { b -> b.text("brand")?.let { LineBrand(it, b.text("series"), null, b.text("source_span")) } },
            equalAllowed = node["equal_allowed"]?.takeIf { it.isBoolean }?.asBoolean(),
            equalSpan = node.text("equal_span"),
            standards = node.list("standards") { s -> s.takeIf { it.isTextual }?.asText()?.trim()?.ifEmpty { null } },
            attributes = node.list("attributes", ::attribute),
            inheritFrom = node.text("inherit_from"),
            composite = node["composite"]?.asBoolean(false) ?: false,
            parts = node.list("parts") { p ->
                LinePart(p.text("description") ?: return@list null, p.number("qty")?.takeIf { it.signum() > 0 }, p.text("source_span") ?: return@list null)
            },
        )
    }

    private fun attribute(node: JsonNode): LineAttribute? {
        val value: Any = node["value"]?.let {
            when {
                it.isNumber -> Quantities.of(it)
                it.isBoolean -> it.asBoolean()
                it.isTextual && it.asText().isNotBlank() -> it.asText().trim()
                else -> null
            }
        } ?: return null
        return LineAttribute(
            name = node.text("name")?.lowercase()?.replace(Regex("[^a-z0-9]+"), "_")?.trim('_')?.takeIf { NAME.matches(it) } ?: return null,
            value = value,
            valueHi = node.number("value_hi"),
            unit = node.text("unit"),
            comparator = node.text("comparator")?.takeIf { it in COMPARATORS } ?: "eq",
            confidence = node.confidence(),
            span = node.text("source_span") ?: return null,
        )
    }

    private fun rows(node: JsonNode): List<Int>? = node["rows"]?.takeIf { it.isArray }
        ?.map { it.takeIf { n -> n.isInt }?.asInt() ?: return null }?.distinct()?.takeIf { it.isNotEmpty() }

    private fun JsonNode.text(field: String): String? = this[field]?.takeIf { it.isTextual || it.isNumber }?.asText()?.trim()?.ifEmpty { null }
    private fun JsonNode.number(field: String): BigDecimal? = Quantities.sane(this[field]?.let { n ->
        if (n.isNumber) Quantities.of(n) else n.takeIf { it.isTextual }?.asText()?.replace(",", "")?.trim()?.toBigDecimalOrNull()
    })
    /** An answer that states no confidence has claimed none, so it does not count as certain. */
    private fun JsonNode.confidence(): Double = this["confidence"]?.takeIf { it.isNumber }?.asDouble()?.coerceIn(0.0, 1.0) ?: 0.0
    private fun <T : Any> JsonNode.list(field: String, each: (JsonNode) -> T?): List<T> =
        this[field]?.takeIf { it.isArray }?.mapNotNull { n -> each(n) }.orEmpty()

    private val NAME = Regex("[a-z][a-z0-9_]*")
    private val COMPARATORS = setOf("eq", "gte", "lte", "gt", "lt", "range", "approx")
}
