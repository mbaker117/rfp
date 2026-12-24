package com.rfp.service

import com.rfp.domain.*
import com.rfp.dto.*
import com.rfp.repository.*
import io.mockk.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class TenderExtractionServiceTest {

    private val tenderRepo = mockk<TenderRepository>()
    private val tenderLineRepo = mockk<TenderLineRepository>()
    private val tenderSupplierRepo = mockk<TenderSupplierRepository>()
    private val supplierRepo = mockk<SupplierRepository>()
    private val productClassRepo = mockk<ProductClassRepository>()
    private val attrDefRepo = mockk<AttributeDefRepository>()
    private val llmService = mockk<LlmService>()
    private val unitService = mockk<UnitNormalizationService>()
    private val docParser = mockk<DocumentParsingService>()
    private val matchingService = mockk<MatchingEngineService>(relaxed = true)

    @Test
    fun `extract saves tender lines with class and attributes`() {
        val tender = Tender(id = 1L, userId = 1L, filename = "rfp.pdf", fileType = "pdf")
        val productClass = ProductClass(id = 10L, name = "Multimeter")

        every { tenderRepo.findById(1L) } returns java.util.Optional.of(tender)
        every { tenderRepo.save(any()) } answers { firstArg() }
        every { docParser.extractText(any(), "pdf") } returns "RFP content"
        every { productClassRepo.findAll() } returns listOf(productClass)
        every { attrDefRepo.findByProductClassId(10L) } returns listOf(
            AttributeDef(id = 1L, productClass = productClass, name = "max_voltage",
                label = "Max Voltage", datatype = "numeric", matchOp = "gte", canonicalUnit = "V")
        )
        every { llmService.parseTenderLines(any(), any()) } returns listOf(
            ParsedTenderLine("Multimeter", "True RMS multimeter", BigDecimal("5"), "pcs",
                mapOf("max_voltage" to 1000.0, "max_voltage_unit" to "V"))
        )
        every { productClassRepo.findByNameIgnoreCase("Multimeter") } returns productClass
        every { unitService.normalizeAttributes(any(), any()) } answers { firstArg() }
        every { tenderLineRepo.save(any()) } answers { firstArg<TenderLine>().copy(id = 1L) }

        val service = TenderExtractionService(
            tenderRepo, tenderLineRepo, tenderSupplierRepo,
            supplierRepo, productClassRepo, attrDefRepo, llmService, unitService, docParser,
            matchingService
        )
        service.runExtraction(tender, "RFP content")

        verify { tenderLineRepo.save(match {
            it.description == "True RMS multimeter" && it.productClass?.id == 10L
        }) }
    }

    @Test
    fun `a long tender is read window by window, not cut off`() {
        val tender = Tender(id = 2L, userId = 1L, filename = "boq.pdf", fileType = "pdf")
        // Three pages, each fitting a window but not two together, so the document needs three calls.
        val document = (1..3).joinToString("\u000C") { page -> "PAGE $page " + "line item text ".repeat(60) }
        val saved = mutableListOf<TenderLine>()

        every { productClassRepo.findAll() } returns emptyList()
        every { productClassRepo.findByNameIgnoreCase(any()) } returns null
        every { unitService.normalizeAttributes(any(), any()) } answers { firstArg() }
        every { tenderLineRepo.save(any()) } answers { firstArg<TenderLine>().also { saved += it } }
        // One line per window, named after the page it came from, so the order and count are visible.
        every { llmService.parseTenderLines(any(), any()) } answers {
            val window = firstArg<String>()
            val page = Regex("PAGE (\\d+)").find(window)!!.groupValues[1]
            listOf(ParsedTenderLine("Motor", "line from page $page", BigDecimal.ONE, "pcs", emptyMap()))
        }

        val service = TenderExtractionService(
            tenderRepo, tenderLineRepo, tenderSupplierRepo,
            supplierRepo, productClassRepo, attrDefRepo, llmService, unitService, docParser,
            matchingService, null, chunkChars = 1200
        )
        service.runExtraction(tender, document)

        verify(exactly = 3) { llmService.parseTenderLines(any(), any()) }
        assertEquals(listOf("line from page 1", "line from page 2", "line from page 3"), saved.map { it.description })
        assertEquals(listOf("1", "2", "3"), saved.map { it.lineNo })   // numbering continues across windows
    }

    @Test
    fun `the whole document reaches the model, including text far past the old 12k cut-off`() {
        val tender = Tender(id = 3L, userId = 1L, filename = "boq.pdf", fileType = "pdf")
        val filler = "filler line ".repeat(1500)          // ~18k characters before the last item
        val document = "$filler\u000CFINAL ITEM: transformer 1000 kVA"
        val windows = mutableListOf<String>()

        every { productClassRepo.findAll() } returns emptyList()
        every { productClassRepo.findByNameIgnoreCase(any()) } returns null
        every { unitService.normalizeAttributes(any(), any()) } answers { firstArg() }
        every { tenderLineRepo.save(any()) } answers { firstArg() }
        every { llmService.parseTenderLines(any(), any()) } answers {
            windows += firstArg<String>()
            emptyList()
        }

        val service = TenderExtractionService(
            tenderRepo, tenderLineRepo, tenderSupplierRepo,
            supplierRepo, productClassRepo, attrDefRepo, llmService, unitService, docParser,
            matchingService
        )
        service.runExtraction(tender, document)

        assertTrue(windows.any { it.contains("FINAL ITEM: transformer 1000 kVA") },
            "the last line of the document never reached the model")
    }
}
