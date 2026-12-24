package com.rfp.service.tender

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.rfp.domain.AttributeDef
import com.rfp.domain.ProductClass
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.*
import com.rfp.service.MatchingEngineService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.nio.file.Path
import java.util.Optional

class TenderReviewServiceTest {

    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val tender = Tender(id = 1L, userId = 5L, filename = "boq.pdf", fileType = "pdf", status = "done", extractionReport = """{"skipped":[{"text":"SECTION 1"}]}""")
    private val mccb = ProductClass(id = 10L, name = "MCCB")

    /** The board of the composites fixture, as extraction stores it. */
    private val draft = TenderLineDraft(
        lineNo = "6.1", description = "Distribution board",
        rows = listOf(SourceRow(1, listOf("6.1", "Board 250 A with 11 no. 63 A MCCBs, Schneider", "2", "Set"), anchor = RowAnchor(page = 3, bbox = listOf(1.0, 2.0, 3.0, 4.0)))),
        qty = LineQty(BigDecimal(2), "Set", 1.0, "2"), brands = listOf(LineBrand("Schneider", null, null, "Schneider")),
        attributes = listOf(LineAttribute("rated_current_a", BigDecimal(250), unit = "A", confidence = 0.9, span = "250 A")),
        composite = true, parts = listOf(LinePart("MCCB 63 A", BigDecimal(11), "11 no. 63 A MCCBs"), LinePart("Busbar", null, "busbar")),
        reasons = setOf(ReviewReason.COMPOSITE_UNSPLIT, ReviewReason.EQUAL_ALLOWED_AMBIGUOUS),
    )
    private val line = TenderLine(id = 7L, tender = tender, lineNo = "6.1", rawText = draft.rawText, description = "Distribution board", qty = BigDecimal(2), qtyUnit = "Set",
        position = 4, sourceAnchor = mapper.writeValueAsString(draft.anchor.toMap()), extracted = mapper.writeValueAsString(draft.toContract()), needsReview = true,
        reviewReasons = arrayOf("composite_unsplit"))

    private val saved = mutableListOf<TenderLine>()
    private val lineRepo = mockk<TenderLineRepository>(relaxed = true) {
        every { findById(7L) } returns Optional.of(line)
        every { findByTenderId(1L) } returns listOf(line, line.copy(id = 8L, needsReview = false))
        every { save(any()) } answers { firstArg<TenderLine>().also { saved += it } }
    }
    private val tenderRepo = mockk<TenderRepository> { every { save(any()) } answers { firstArg() } }
    private val classRepo = mockk<ProductClassRepository> {
        every { findByNameIgnoreCase(any()) } returns null
        every { findByNameIgnoreCase("MCCB") } returns mccb
    }
    private val defs = mockk<AttributeDefRepository> {
        every { findByProductClassId(10L) } returns listOf(
            AttributeDef(productClass = mccb, name = "rated_current_a", label = "In", datatype = "numeric", matchOp = "gte", canonicalUnit = "A"),
            AttributeDef(productClass = mccb, name = "adjustable", label = "Adj", datatype = "bool", matchOp = "eq"),
        )
    }
    private val matches = mockk<MatchResultRepository>(relaxed = true)
    private val proposals = mockk<ProposalLineRepository>(relaxed = true)
    private val matching = mockk<MatchingEngineService>(relaxed = true)
    private val service = TenderReviewService(lineRepo, tenderRepo, classRepo, defs, matches, proposals, matching)

    private fun contract(line: TenderLine): JsonNode = mapper.readTree(line.extracted)

    private fun assertValid(line: TenderLine) {
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(Path.of("../contracts/tender-line.schema.json").toUri())
        assertThat(schema.validate(contract(line))).describedAs(line.extracted).isEmpty()
    }

    @Test
    fun `a correction is stored as the reviewer's own, in the matcher's units, and matched again`() {
        service.edit(tender, 7L, LineEdit(description = "Main board", qty = "3", className = "MCCB", equalAllowed = false,
            attributes = mapOf("rated_current_a" to AttributeEdit("0.4", "kA"), "adjustable" to AttributeEdit("true"))), userId = 5L)

        val after = saved.single()
        assertThat(after.qty).isEqualByComparingTo("3")
        assertThat(after.qtyUnit).isEqualTo("Set")
        assertThat(after.needsReview).isFalse()
        assertThat(after.reviewedBy).isEqualTo(5L)
        assertThat(after.reviewReasons).describedAs("kept, to measure how much needed a person").isNotEmpty()
        assertThat(mapper.readTree(after.attributes)).isEqualTo(mapper.readTree("""{"rated_current_a":400,"adjustable":true,"brand":"Schneider"}"""))
        assertThat(contract(after)["attributes"].map { it["provenance"]?.asText() }).containsOnly("human")
        assertThat(contract(after)["qty"]["provenance"].asText()).isEqualTo("human")
        // What the document says is evidence and does not change with the reading of it.
        assertThat(contract(after)["raw_text"].asText()).isEqualTo(draft.rawText)
        assertThat(contract(after)["source"]["page"].asInt()).isEqualTo(3)
        assertValid(after)
        verify { matching.rematch(1L, listOf(after)) }
    }

    @Test
    fun `what the reviewer did not touch keeps its own source`() {
        service.edit(tender, 7L, LineEdit(description = "Main board"), 5L)
        val after = contract(saved.single())
        assertThat(after["qty"]["source_span"].asText()).isEqualTo("2")
        assertThat(after["attributes"][0]["provenance"]).isNull()
        assertValid(saved.single())
    }

    @Test
    fun `a number is kept as it was typed`() {
        service.edit(tender, 7L, LineEdit(attributes = mapOf("bore" to AttributeEdit("150", "mm"))), 5L)
        assertThat(mapper.readTree(saved.single().attributes)["bore"].asText()).isEqualTo("150 mm")
    }

    @Test
    fun `an emptied attribute is removed`() {
        service.edit(tender, 7L, LineEdit(attributes = mapOf("rated_current_a" to AttributeEdit(""))), 5L)
        assertThat(saved.single().attributes).isEqualTo("{}")
    }

    @Test
    fun `a typing mistake is refused, not guessed at`() {
        fun refuse(edit: LineEdit, message: String) = assertThatThrownBy { service.edit(tender, 7L, edit, 5L) }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(message)

        refuse(LineEdit(qty = "about 3"), "not a quantity")
        refuse(LineEdit(qty = "0"), "more than zero")
        refuse(LineEdit(description = " "), "cannot be empty")
        refuse(LineEdit(className = "Breakers"), "no product class")
        refuse(LineEdit(className = "MCCB", attributes = mapOf("rated_current_a" to AttributeEdit("IP54"))), "is a number")
        refuse(LineEdit(className = "MCCB", attributes = mapOf("rated_current_a" to AttributeEdit("5", "bar"))), "cannot be converted")
        refuse(LineEdit(attributes = mapOf("bore" to AttributeEdit("1E999999999"))), "not a usable number")
        refuse(LineEdit(attributes = mapOf("bore" to AttributeEdit("1E-999999999"))), "not a usable number")
        refuse(LineEdit(attributes = mapOf("bore" to AttributeEdit("9".repeat(600)))), "too long")
        refuse(LineEdit(attributes = (1..101).associate { "a$it" to AttributeEdit("1") }), "Too many")
        assertThat(saved).isEmpty()
    }

    @Test
    fun `accepting settles only flagged lines of this tender and matches nothing again`() {
        assertThat(service.accept(tender, listOf(7L, 8L, 99L), 5L)).isEqualTo(1)
        assertThat(saved.single().let { it.id to it.needsReview }).isEqualTo(7L to false)
        assertThat(contract(saved.single())["requires_human_review"].asBoolean()).isFalse()
        verify(exactly = 0) { matching.rematch(any(), any()) }
    }

    @Test
    fun `splitting multiplies each part by the line's quantity and leaves the line itself`() {
        service.split(tender, 7L, 5L)

        assertThat(saved.map { it.lineNo }).containsExactly("6.1", "6.1 (1)", "6.1 (2)")
        assertThat(saved[0].qty).isEqualByComparingTo("2")
        assertThat(saved[0].needsReview).isFalse()
        assertThat(saved[1].qty).describedAs("2 boards of 11 breakers").isEqualByComparingTo("22")
        assertThat(saved[2].qty).describedAs("not stated, so not invented").isNull()
        assertThat(saved.drop(1)).allSatisfy { assertThat(it.needsReview).isTrue(); assertThat(it.position).isEqualTo(4) }
        saved.forEach(::assertValid)
        assertThat(LineContractReader.parts(contract(saved[0]))).describedAs("cannot be split twice").isEmpty()
    }

    @Test
    fun `a dismissed line is still accounted for`() {
        service.dismiss(tender, 7L)
        verify { lineRepo.delete(line); matches.deleteByLineId(7L); proposals.deleteByLineId(7L) }
        verify { tenderRepo.save(match { t -> mapper.readTree(t.extractionReport)["skipped"].let { it.size() == 2 && it[1]["reason"].asText() == "dismissed_by_reviewer" } }) }
    }

    @Test
    fun `nothing is changed while the tender is processed, nor on another tender's line`() {
        assertThatThrownBy { service.edit(tender.copy(status = "matching"), 7L, LineEdit(qty = "3"), 5L) }.isInstanceOf(ReviewConflictException::class.java)
        assertThatThrownBy { service.edit(tender.copy(id = 2L), 7L, LineEdit(qty = "3"), 5L) }.isInstanceOf(NoSuchElementException::class.java)
        assertThatThrownBy { service.dismiss(tender.copy(id = 2L), 7L) }.isInstanceOf(NoSuchElementException::class.java)
    }

    @Test
    fun `a line from before the contract can still be corrected`() {
        every { lineRepo.findById(7L) } returns Optional.of(line.copy(extracted = null, sourceAnchor = null, attributes = """{"rated_current_a":100}"""))
        service.edit(tender, 7L, LineEdit(qty = "9", className = "MCCB"), 5L)
        assertThat(saved.single().qty).isEqualByComparingTo("9")
        assertThat(mapper.readTree(saved.single().attributes)["rated_current_a"].asInt()).isEqualTo(100)
    }
}
