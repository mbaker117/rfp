package com.rfp.service.tender

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.rfp.domain.ProductClass
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.*
import com.rfp.service.AttributeSchemaService
import com.rfp.service.MatchingEngineService
import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.ValueNormalizer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant

/** What a reviewer changed on a line. A null field was not touched. */
data class LineEdit(
    val description: String? = null,
    val qty: String? = null,
    val qtyUnit: String? = null,
    /** Blank clears the class. */
    val className: String? = null,
    val equalAllowed: Boolean? = null,
    /** Attribute name to its new value; a blank value removes the attribute. */
    val attributes: Map<String, AttributeEdit> = emptyMap(),
)

data class AttributeEdit(val value: String, val unit: String? = null)

/** The tender is still being processed, or a colleague got there first. */
class ReviewConflictException(message: String) : RuntimeException(message)

/**
 * Stage E6 of §5.1: a person settles flagged lines. Whatever they enter is stored with `provenance = human` in the
 * Line Contract, and the line is matched again at once, because the point of correcting a requirement is to find the
 * right product for it.
 */
@Service
open class TenderReviewService(
    private val lineRepo: TenderLineRepository,
    private val tenderRepo: TenderRepository,
    private val classRepo: ProductClassRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val matchResultRepo: MatchResultRepository,
    private val proposalLineRepo: ProposalLineRepository,
    private val matching: MatchingEngineService,
    private val schemaService: AttributeSchemaService? = null,
    private val decisionRepo: MatchDecisionRepository? = null,
) {
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    /** Settles lines as they are. Nothing about them changes, so nothing is matched again. */
    @Transactional
    open fun accept(tender: Tender, lineIds: Collection<Long>, userId: Long): Int {
        requireSettled(tender)
        val lines = lineRepo.findByTenderId(tender.id).filter { it.id in lineIds && it.needsReview }
        lines.forEach { lineRepo.save(settled(it, userId)) }
        return lines.size
    }

    @Transactional
    open fun edit(tender: Tender, lineId: Long, edit: LineEdit, userId: Long): TenderLine {
        requireSettled(tender)
        requireSize(edit)
        val line = lineOf(tender, lineId)
        val contract = contractOf(line)

        edit.description?.let { require(it.isNotBlank()) { "A description cannot be empty" } }
        val productClass = when {
            edit.className == null -> line.productClass
            edit.className.isBlank() -> null
            else -> classRepo.findByNameIgnoreCase(edit.className.trim()) ?: throw IllegalArgumentException("There is no product class named '${edit.className}'")
        }
        val known = productClass?.let { pc -> KnownClass(pc.name, attrDefRepo.findByProductClassId(pc.id).map(KnownAttribute::of)) }

        val qty = if (edit.qty == null && edit.qtyUnit == null) LineContractReader.qty(contract) else quantity(line, edit)
        val attributes = edited(LineContractReader.attributes(contract), edit.attributes, known)
        val brands = LineContractReader.brands(contract).map { if (edit.equalAllowed == null) it else it.copy(equalAllowed = edit.equalAllowed) }
        val (canonical, _) = LineValidator(listOfNotNull(known)).canonical(attributes, known?.name)

        val shell = TenderLineDraft(lineNo = line.lineNo.orEmpty(), rows = emptyList(), description = edit.description?.trim() ?: line.description.orEmpty(),
            qty = qty, brands = brands, attributes = attributes, className = known?.name, classConfidence = if (known == null) null else 1.0)
        // Only what a reviewer can change is rewritten; the anchor, the printed text and the reasons stay as they were.
        shell.editableFields().forEach { (field, value) -> contract.set<JsonNode>(field, mapper.valueToTree(value)) }

        val saved = lineRepo.save(settled(line, userId, contract).copy(
            description = shell.description, qty = qty?.value, qtyUnit = qty?.unit, productClass = productClass,
            attributes = mapper.writeValueAsString(MatcherView.of(canonical, brands, productClass, schemaService)),
            status = if (productClass == null) "unclassified" else "extracted",
        ))
        // A product chosen for the old requirement says nothing about the new one, so somebody has to choose again.
        decisionRepo?.deleteByLineId(lineId)
        matching.rematch(tender.id, listOf(saved))
        return saved
    }

    /**
     * V6's manual half: one line per product inside a composite. The line itself stays, for the panel around the
     * breakers, and each part asks for its count times the line's quantity. The parts still need a class, so they
     * wait for the reviewer.
     */
    @Transactional
    open fun split(tender: Tender, lineId: Long, userId: Long): List<TenderLine> {
        requireSettled(tender)
        val line = lineOf(tender, lineId)
        val contract = contractOf(line)
        val parts = LineContractReader.parts(contract)
        require(parts.isNotEmpty()) { "This line lists no separate products to split into" }

        contract.put("composite", false)
        contract.set<JsonNode>("parts", mapper.createArrayNode())
        lineRepo.save(settled(line, userId, contract))
        val added = parts.mapIndexed { i, part ->
            val qty = part.qty?.let { each -> line.qty?.multiply(each) }
            val own = contract.deepCopy()
            own.put("line_no", "${line.lineNo} (${i + 1})").put("description", part.description).put("requires_human_review", true)
            own.set<JsonNode>("qty", mapper.valueToTree(qty?.let { mapOf("value" to it, "unit" to null, "confidence" to 1.0, "provenance" to "human") }))
            listOf("attributes", "brand_mentions", "standards").forEach { own.set<JsonNode>(it, mapper.createArrayNode()) }
            own.putNull("class_guess")
            lineRepo.save(TenderLine(
                tender = tender, lineNo = "${line.lineNo} (${i + 1})", rawText = part.span, description = part.description, qty = qty,
                status = "unclassified", position = line.position, sourceAnchor = line.sourceAnchor, extracted = mapper.writeValueAsString(own),
                needsReview = true, reviewReasons = arrayOf(ReviewReason.COMPOSITE_UNSPLIT.code),
            ))
        }
        matching.rematch(tender.id, added)
        return added
    }

    /** Removes a line that asks for nothing, and records it among the skipped rows so that it is still accounted for. */
    @Transactional
    open fun dismiss(tender: Tender, lineId: Long) {
        requireSettled(tender)
        val line = lineOf(tender, lineId)
        val report = (tender.extractionReport?.let(mapper::readTree) as? ObjectNode) ?: mapper.createObjectNode()
        report.withArray("skipped").addObject()
            .put("text", line.rawText.take(300)).put("reason", "dismissed_by_reviewer").set<JsonNode>("source", line.sourceAnchor?.let(mapper::readTree))
        tenderRepo.save(tender.copy(extractionReport = mapper.writeValueAsString(report)))
        proposalLineRepo.deleteByLineId(lineId)
        matchResultRepo.deleteByLineId(lineId)
        lineRepo.delete(line)
    }

    // ----------------------------------------------------------------- helpers

    private fun requireSettled(tender: Tender) {
        // Matching rewrites every result, so an edit made while it runs could be overwritten by the old value's match.
        if (tender.status != "done") throw ReviewConflictException("This tender is still being processed")
    }

    private fun lineOf(tender: Tender, lineId: Long): TenderLine =
        lineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == tender.id } ?: throw NoSuchElementException("Line $lineId not found")

    /** Lines from before V22 have no contract; one is built from what they do have. */
    private fun contractOf(line: TenderLine): ObjectNode = (line.extracted?.let(mapper::readTree) as? ObjectNode) ?: LineContractReader.legacy(line, mapper)

    private fun settled(line: TenderLine, userId: Long, contract: ObjectNode = contractOf(line)): TenderLine {
        contract.put("requires_human_review", false)
        return line.copy(needsReview = false, reviewedAt = Instant.now(), reviewedBy = userId, extracted = mapper.writeValueAsString(contract))
    }

    private fun quantity(line: TenderLine, edit: LineEdit): LineQty? {
        if (edit.qty != null && edit.qty.isBlank()) return null
        val value = if (edit.qty == null) line.qty else {
            val typed = Quantities.parse(edit.qty)?.takeIf { it.unit == null }?.value
            requireNotNull(typed) { "'${edit.qty}' is not a quantity" }
        }
        requireNotNull(value) { "Enter a quantity as well as a unit" }
        require(value.signum() > 0) { "A quantity must be more than zero" }
        return LineQty(value, (edit.qtyUnit ?: line.qtyUnit)?.trim()?.ifEmpty { null }, 1.0, null, human = true)
    }

    private fun requireSize(edit: LineEdit) {
        require(edit.attributes.size <= MAX_ATTRIBUTES) { "Too many properties in one change" }
        val texts = listOfNotNull(edit.qty, edit.qtyUnit, edit.className) + edit.attributes.flatMap { (name, a) -> listOfNotNull(name, a.value, a.unit) }
        require(texts.all { it.length <= MAX_TEXT } && (edit.description?.length ?: 0) <= MAX_DESCRIPTION) { "A value is too long" }
    }

    private fun edited(current: List<LineAttribute>, edits: Map<String, AttributeEdit>, known: KnownClass?): List<LineAttribute> {
        val changed = edits.mapNotNull { (name, edit) ->
            require(NAME.matches(name)) { "'$name' is not a valid attribute name" }
            if (edit.value.isBlank()) return@mapNotNull null
            val def = known?.attributes?.firstOrNull { it.name == name }
            val unit = edit.unit?.trim()?.ifEmpty { null } ?: def?.unit
            LineAttribute(name, typed(name, edit.value.trim(), unit, def), unit = unit, confidence = 1.0, span = null, human = true)
        }
        return current.filter { it.name !in edits } + changed
    }

    /** Strict, like a quantity: "IP54" typed into a numeric field is a mistake to report, not the number 54. */
    private fun typed(name: String, text: String, unit: String?, def: KnownAttribute?): Any {
        if (def?.datatype == "bool") {
            return requireNotNull(text.lowercase().toBooleanStrictOrNull()) { "$name is true or false" }
        }
        val number = SpecNumbers.parse(ValueNormalizer.latinDigits(text))
        // As typed: through a double, 150 would come back as 150.0.
        val exact = number?.let {
            requireNotNull(Quantities.sane(ValueNormalizer.latinDigits(text).toBigDecimalOrNull() ?: it.takeIf(Double::isFinite)?.let(BigDecimal::valueOf))) { "$name is not a usable number" }
        }
        if (def?.datatype != "numeric") return if (def == null && exact != null) exact else text
        requireNotNull(number) { "$name is a number; '$text' is not" }
        require(def.unit == null || unit == null || Units.convert(number, unit, def.unit) != null) { "$name is measured in ${def.unit}; '$unit' cannot be converted to it" }
        return exact!!
    }

    private companion object {
        val NAME = Regex("[a-z][a-z0-9_]*")
        const val MAX_ATTRIBUTES = 100
        const val MAX_TEXT = 500
        const val MAX_DESCRIPTION = 10_000
    }
}

private fun TenderLineDraft.editableFields(): Map<String, Any?> = mapOf(
    "description" to description, "qty" to qtyJson(), "brand_mentions" to brandJson(), "attributes" to attributeJson(), "class_guess" to classJson(),
)

/** Reads back the parts of a stored Line Contract a reviewer can change. */
object LineContractReader {

    fun qty(contract: JsonNode): LineQty? = contract["qty"]?.takeIf { it.isObject }?.let {
        LineQty(it["value"].decimalValue(), it.text("unit"), it["confidence"].asDouble(), it.text("source_span"), it.text("provenance") == "human")
    }

    fun attributes(contract: JsonNode): List<LineAttribute> = contract["attributes"]?.map { a ->
        val value = a["value"]
        LineAttribute(
            name = a["name"].asText(),
            value = when { value.isNumber -> value.decimalValue(); value.isBoolean -> value.asBoolean(); else -> value.asText() },
            valueHi = a["value_hi"]?.takeIf { it.isNumber }?.decimalValue(), unit = a.text("unit"), comparator = a.text("comparator") ?: "eq",
            confidence = a["confidence"].asDouble(), span = a.text("source_span"), human = a.text("provenance") == "human", inheritedFrom = a.text("inherited_from"),
        )
    }.orEmpty()

    fun brands(contract: JsonNode): List<LineBrand> = contract["brand_mentions"]?.map { b ->
        LineBrand(b["brand"].asText(), b.text("series"), b["equal_allowed"]?.takeIf { it.isBoolean }?.asBoolean(), b.text("source_span"))
    }.orEmpty()

    fun parts(contract: JsonNode): List<LinePart> = contract["parts"]?.map { p ->
        LinePart(p["description"].asText(), p["qty"]?.takeIf { it.isNumber }?.decimalValue(), p.text("source_span").orEmpty())
    }.orEmpty()

    fun legacy(line: TenderLine, mapper: ObjectMapper): ObjectNode {
        val attributes = mapper.readTree(line.attributes).properties().map { (name, value) ->
            mapOf("name" to name, "value" to if (value.isValueNode) value else value.toString(), "confidence" to 0.0, "source_span" to line.rawText)
        }
        return mapper.valueToTree(mapOf(
            "line_no" to line.lineNo, "raw_text" to line.rawText, "description" to line.description, "attributes" to attributes,
            "qty" to line.qty?.let { mapOf("value" to it, "unit" to line.qtyUnit, "confidence" to 0.0, "source_span" to line.rawText) },
        ))
    }

    private fun JsonNode.text(field: String): String? = this[field]?.takeIf { it.isTextual }?.asText()
}
