package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import com.rfp.domain.*
import com.rfp.repository.*
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.tender.*
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.Optional

class TenderExtractionServiceTest {

    private val tenderRepo = mockk<TenderRepository>()
    private val tenderLineRepo = mockk<TenderLineRepository>()
    private val productClassRepo = mockk<ProductClassRepository>()
    private val attrDefRepo = mockk<AttributeDefRepository>()
    private val llmService = mockk<LlmService>()
    private val structureParser = mockk<TenderStructureParser>()
    private val matchingService = mockk<MatchingEngineService>(relaxed = true)
    private val documentStore = mockk<DocumentStore>()
    private val llmCallRepo = mockk<LlmCallRepository> {
        every { totalCostForTender(any()) } returns java.math.BigDecimal("0.0412")
        every { countUnpricedForTender(any()) } returns 0
    }

    private val service = TenderExtractionService(
        tenderRepo, tenderLineRepo, mockk(), mockk(), productClassRepo, attrDefRepo, llmService, structureParser, matchingService, documentStore,
        windowReader = { system, user -> llmService.readTenderWindow(system, user) }, llmCallRepo = llmCallRepo,
        scanReader = { _, _ -> PageScan.Failed("no vision") },
    )

    private val tender = Tender(id = 1L, userId = 1L, filename = "boq.xlsx", fileType = "xlsx")
    private var inUse = listOf<String>()
    private val savedLines = mutableListOf<TenderLine>()
    private val savedTenders = mutableListOf<Tender>()
    private val roles = listOf(ColumnRole.ITEM, ColumnRole.DESCRIPTION, ColumnRole.QTY, ColumnRole.UNIT)

    init {
        val mccb = ProductClass(id = 10L, name = "MCCB")
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { tenderRepo.save(capture(savedTenders)) } answers { firstArg() }
        every { tenderLineRepo.save(capture(savedLines)) } answers { firstArg() }
        every { productClassRepo.findAll() } returns listOf(mccb)
        every { productClassRepo.propertiesInUse(listOf(10L)) } answers { inUse.map { arrayOf<Any>(10L, it) } }
        every { attrDefRepo.findByProductClassId(10L) } returns
            listOf(AttributeDef(id = 1L, productClass = mccb, name = "rated_current_a", label = "In", datatype = "numeric", matchOp = "gte", canonicalUnit = "A"))
        every { documentStore.register(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            (Document(id = 77L, fileHash = "h", filename = "boq.xlsx", byteSize = 1, kind = Document.Kind.TENDER, storageUri = "file:x") to false)
        every { llmService.withTender(any(), any(), any<() -> TenderExtraction>()) } answers { thirdArg<() -> TenderExtraction>()() }
        every { structureParser.parse(any(), any(), any()) } returns TenderStructure("xlsx", listOf(
            row(1, "1.1", "MCCB 0.1 kA, Bender RCMA470, no substitution", "4", "No."), row(2, "1.2", "Unknown thing", "2", "No.")))
    }

    private fun row(id: Int, vararg cells: String) =
        SourceRow(id, cells.toList(), roles = roles, headers = listOf("Item", "Description", "Qty", "Unit"), anchor = RowAnchor(sheet = "S", cell = "A$id"))

    private val answer = """{"lines":[
        {"rows":[1],"line_no":"1.1","class":"MCCB","class_confidence":0.9,"description":"MCCB 0.1 kA","qty":{"value":4,"unit":"No.","confidence":1,"source_span":"4"},
         "attributes":[{"name":"rated_current_a","value":0.1,"unit":"kA","confidence":0.9,"source_span":"0.1 kA"}],"brands":[{"brand":"Bender","series":"RCMA470"}]},
        {"rows":[2],"line_no":"1.2","class":null,"description":"Unknown thing","qty":{"value":2,"unit":"No.","confidence":1,"source_span":"2"}}]}"""

    @Test
    fun `a tender is kept, extracted, saved in order and matched`() {
        every { llmService.readTenderWindow(any(), any()) } returns LlmResponse(answer, truncated = false)

        service.extract(1L, byteArrayOf(1), "xlsx", emptyList())

        assertThat(savedLines.map { it.lineNo }).containsExactly("1.1", "1.2")
        assertThat(savedLines.map { it.position }).containsExactly(1, 2)
        assertThat(savedLines.map { it.status }).containsExactly("extracted", "unclassified")
        // Canonical units, and the make the tender insists on is a requirement for the matcher.
        assertThat(ObjectMapper().readTree(savedLines[0].attributes)).isEqualTo(ObjectMapper().readTree("""{"rated_current_a":100,"brand":"Bender"}"""))
        assertThat(savedLines[0].sourceAnchor).isEqualTo("""{"sheet":"S","cell":"A1"}""")
        assertThat(savedLines[0].needsReview).isFalse()
        assertThat(savedTenders.last().documentId).isEqualTo(77L)
        assertThat(savedTenders.last().extractionReport).contains("\"issues\":[]", "\"cost_usd\":0.0412")
        verify { matchingService.matchAsync(1L) }
    }

    @Test
    fun `the model is offered only the properties the catalog's products state`() {
        val mccb = ProductClass(id = 10L, name = "MCCB")
        fun def(name: String, required: Boolean = false, safety: Boolean? = null) =
            AttributeDef(productClass = mccb, name = name, label = name, datatype = "text", matchOp = "eq", required = required, safetyCritical = safety)
        every { attrDefRepo.findByProductClassId(10L) } returns
            listOf(def("frame"), def("frame_designation"), def("depth_m"), def("standard_no", required = true), def("fire_class", safety = true),
                def("breaking_capacity_ka"), def("max_pressure_pa"), def("max_pressure_psi"))
        val prompts = mutableListOf<String>()
        every { llmService.readTenderWindow(capture(prompts), any()) } returns LlmResponse(answer, truncated = false)
        fun classLine(): String { service.extract(1L, byteArrayOf(1), "xlsx", emptyList()); return prompts.last().lines().single { it.startsWith("MCCB: ") } }

        assertThat(classLine()).describedAs("no products yet").isEqualTo("MCCB: frame, frame_designation, depth_m, standard_no, fire_class, breaking_capacity_ka, max_pressure_pa, max_pressure_psi")
        inUse = listOf("frame", "item_no", "max_pressure_psi")
        assertThat(classLine()).describedAs("a safety matter nobody states is still asked about by its own name").isEqualTo("MCCB: frame, standard_no, fire_class, breaking_capacity_ka, max_pressure_psi")
    }

    @Test
    fun `a name borrowed from another class is looked up in the products of the line's own`() {
        val other = ProductClass(id = 11L, name = "Plug-in Breaker"); val mccb = productClassRepo.findAll().single()
        every { productClassRepo.findAll() } returns listOf(mccb, other)
        every { productClassRepo.propertiesInUse(any()) } returns emptyList()
        every { attrDefRepo.findByProductClassId(10L) } returns listOf(AttributeDef(id = 1L, productClass = mccb, name = "mounting", label = "M", datatype = "text", matchOp = "eq"))
        every { attrDefRepo.findByProductClassId(11L) } returns listOf(AttributeDef(id = 2L, productClass = other, name = "no_substitution", label = "P", datatype = "bool", matchOp = "eq"))
        every { productClassRepo.propertiesStating(10L, "nosubstitution") } returns listOf(arrayOf("mounting", "No Substitution"))
        every { llmService.readTenderWindow(any(), any()) } returns LlmResponse(answer.replace(""""name":"rated_current_a","value":0.1,"unit":"kA","confidence":0.9,"source_span":"0.1 kA"""",
            """"name":"no_substitution","value":true,"confidence":0.9,"source_span":"no substitution""""), truncated = false)

        service.extract(1L, byteArrayOf(1), "xlsx", emptyList())

        assertThat(savedLines[0].attributes).contains(""""mounting":"No Substitution"""").doesNotContain("no_substitution")
    }

    @Test
    fun `what is stored satisfies the published contract`() {
        every { llmService.readTenderWindow(any(), any()) } returns LlmResponse(answer, truncated = false)
        service.extract(1L, byteArrayOf(1), "xlsx", emptyList())

        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(Path.of("../contracts/tender-line.schema.json").toUri())
        savedLines.forEach { assertThat(schema.validate(ObjectMapper().readTree(it.extracted))).describedAs(it.lineNo).isEmpty() }
    }

    @Test
    fun `a failed call fails the tender, telling the uploader without exposing the details`() {
        every { llmService.readTenderWindow(any(), any()) } throws LlmException("LLM API error 401: bad key")

        assertThatThrownBy { service.extract(1L, byteArrayOf(1), "xlsx", emptyList()) }.hasMessageContaining("bad key")

        assertThat(savedTenders.last().status).isEqualTo("failed")
        assertThat(savedTenders.last().extractionReport).contains("AI service").doesNotContain("bad key", "401")
        verify(exactly = 0) { matchingService.matchAsync(any()) }
    }
}
