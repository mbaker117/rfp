package com.rfp.service

import com.rfp.domain.*
import com.rfp.repository.ProposalLineRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderRepository
import com.rfp.service.documents.DocumentService
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Optional

class ReportServiceTest {
    private val tenderRepo = mockk<TenderRepository>()
    private val proposalRepo = mockk<ProposalRepository>()
    private val proposalLineRepo = mockk<ProposalLineRepository>()
    private val documents = mockk<DocumentService>()
    private val service = ReportService(tenderRepo, proposalRepo, proposalLineRepo, documents)
    private val tender = Tender(id = 1L, userId = 1L, filename = "test.pdf", fileType = "pdf", status = "done")

    @BeforeEach
    fun setUp() {
        every { tenderRepo.findById(any()) } returns Optional.empty()
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
    }

    @Test
    fun `without a proposal the exports show what people decided`() {
        every { documents.quote(tender, null) } returns byteArrayOf(1)
        every { documents.report(tender, null) } returns byteArrayOf(2)
        assertThat(service.exportXlsx(1L)).containsExactly(1)
        assertThat(service.exportPdf(1L)).containsExactly(2)
        assertThatThrownBy { service.exportXlsx(99L) }.isInstanceOf(NoSuchElementException::class.java).hasMessageContaining("99")
        assertThatThrownBy { service.exportPdf(99L) }.isInstanceOf(NoSuchElementException::class.java)
    }

    @Test
    fun `an export of a proposal takes its products, and only of a proposal of this tender`() {
        val proposal = Proposal(id = 10L, tender = tender, variant = "A")
        fun line(id: Long, product: Product?) = ProposalLine(id = id, proposal = proposal, line = TenderLine(id = id, tender = tender, rawText = "x"), selectedProduct = product)
        every { proposalRepo.findById(10L) } returns Optional.of(proposal)
        every { proposalRepo.findById(11L) } returns Optional.of(proposal.copy(id = 11L, tender = tender.copy(id = 2L)))
        every { proposalLineRepo.findByProposalId(10L) } returns listOf(line(5, Product(id = 2L, supplier = Supplier(id = 1, name = "S"), name = "P", source = "upload")), line(6, null))
        every { documents.quote(tender, mapOf(5L to 2L, 6L to null)) } returns byteArrayOf(3)
        assertThat(service.exportXlsx(1L, 10L)).containsExactly(3)
        assertThatThrownBy { service.exportXlsx(1L, 11L) }.isInstanceOf(NoSuchElementException::class.java)
        assertThatThrownBy { service.exportPdf(1L, 11L) }.isInstanceOf(NoSuchElementException::class.java)
    }
}
