package com.rfp.service

import com.rfp.domain.Tender
import com.rfp.repository.ProposalLineRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderRepository
import com.rfp.service.documents.DocumentService
import org.springframework.stereotype.Service

/** The quick exports: what people decided so far, or one proposal variant. The documents for a client are DocumentService's. */
@Service
class ReportService(
    private val tenderRepo: TenderRepository,
    private val proposalRepo: ProposalRepository,
    private val proposalLineRepo: ProposalLineRepository,
    private val documents: DocumentService,
) {
    fun exportXlsx(tenderId: Long, proposalId: Long? = null): ByteArray = documents.quote(tender(tenderId), products(tenderId, proposalId))

    fun exportPdf(tenderId: Long, proposalId: Long? = null): ByteArray = documents.report(tender(tenderId), products(tenderId, proposalId))

    private fun tender(id: Long): Tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }

    private fun products(tenderId: Long, proposalId: Long?): Map<Long, Long?>? = proposalId?.let { id ->
        proposalRepo.findById(id).orElse(null)?.takeIf { it.tender.id == tenderId } ?: throw NoSuchElementException("Proposal $id not found")
        proposalLineRepo.findByProposalId(id).associate { it.line.id to it.selectedProduct?.id }
    }
}
