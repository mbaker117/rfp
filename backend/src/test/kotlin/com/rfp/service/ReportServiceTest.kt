package com.rfp.service

import com.rfp.domain.*
import com.rfp.repository.MatchResultRepository
import com.rfp.repository.ProposalLineRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderRepository
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.Loader
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Optional

class ReportServiceTest {

    private val tenderRepo = mockk<TenderRepository>()
    private val documents = mockk<com.rfp.service.documents.DocumentService>()
    private val matchResultRepo = mockk<MatchResultRepository>()
    private val proposalRepo = mockk<ProposalRepository>()
    private val proposalLineRepo = mockk<ProposalLineRepository>()
    private val decisionRepo = mockk<com.rfp.repository.MatchDecisionRepository> { every { findByTenderId(any()) } returns emptyList() }
    private val productRepo = mockk<com.rfp.repository.ProductRepository> { every { findAllById(any()) } returns emptyList() }
    private val service = ReportService(tenderRepo, matchResultRepo, proposalRepo, proposalLineRepo, decisionRepo, productRepo, documents)

    private val supplier = Supplier(id = 1, name = "Acme Corp", country = "Jordan")
    private val tender = Tender(id = 1L, userId = 1L, filename = "test.pdf", fileType = "pdf", status = "done")

    private fun makeLine(id: Long, desc: String) =
        TenderLine(id = id, tender = tender, rawText = desc, description = desc)

    private fun makeResult(line: TenderLine, productName: String? = null, score: Int = 90): MatchResult {
        val product = productName?.let { Product(id = 1L, supplier = supplier, name = it, source = "scrape") }
        return MatchResult(
            id = line.id,
            line = line,
            product = product,
            matchType = if (product != null) "spec" else null,
            score = score,
            status = if (score >= 80) "matched" else if (score >= 40) "partial" else "not_found"
        )
    }

    @Test
    fun `exportPdf returns valid PDF with at least one page`() {
        val line = makeLine(1L, "Test Instrument")
        val result = makeResult(line, "Matched Instrument", 90)
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { matchResultRepo.findByLineTenderId(1L) } returns listOf(result)

        val bytes = service.exportPdf(1L)
        assertNotNull(bytes)
        assertTrue(bytes.isNotEmpty())
        val doc = Loader.loadPDF(bytes)
        assertTrue(doc.numberOfPages >= 1)
        doc.close()
    }

    @Test
    fun `exportPdf with empty results returns single-page PDF`() {
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { matchResultRepo.findByLineTenderId(1L) } returns emptyList()

        val bytes = service.exportPdf(1L)
        val doc = Loader.loadPDF(bytes)
        assertEquals(1, doc.numberOfPages)
        doc.close()
    }

    @Test
    fun `exportPdf with 50 items generates multiple pages`() {
        val results = (1..50).map { i ->
            makeResult(makeLine(i.toLong(), "Item $i"), "Product $i", 90)
        }
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { matchResultRepo.findByLineTenderId(1L) } returns results

        val bytes = service.exportPdf(1L)
        val doc = Loader.loadPDF(bytes)
        assertTrue(doc.numberOfPages >= 2, "50 items should span 2+ pages, got ${doc.numberOfPages}")
        doc.close()
    }

    @Test
    fun `exportPdf throws when tender not found`() {
        every { tenderRepo.findById(99L) } returns Optional.empty()
        val ex = assertThrows<NoSuchElementException> { service.exportPdf(99L) }
        assertTrue(ex.message?.contains("99") == true)
    }

    @Test
    fun `the workbook of a proposal takes its products, and only of a proposal of this tender`() {
        val proposal = Proposal(id = 10L, tender = tender, variant = "A")
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { proposalRepo.findById(10L) } returns Optional.of(proposal)
        every { proposalRepo.findById(11L) } returns Optional.of(proposal.copy(id = 11L, tender = tender.copy(id = 2L)))
        every { proposalLineRepo.findByProposalId(10L) } returns listOf(
            ProposalLine(id = 1L, proposal = proposal, line = makeLine(5L, "a"), selectedProduct = Product(id = 2L, supplier = supplier, name = "P", source = "upload")),
            ProposalLine(id = 2L, proposal = proposal, line = makeLine(6L, "b"), selectedProduct = null))
        every { documents.quote(tender, mapOf(5L to 2L, 6L to null)) } returns byteArrayOf(1)
        assertArrayEquals(byteArrayOf(1), service.exportXlsx(1L, 10L))
        assertThrows<NoSuchElementException> { service.exportXlsx(1L, 11L) }
    }
}
