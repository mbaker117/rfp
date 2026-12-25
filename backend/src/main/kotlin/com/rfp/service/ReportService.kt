package com.rfp.service

import com.rfp.domain.Product
import com.rfp.repository.MatchDecisionRepository
import com.rfp.repository.MatchResultRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.ProposalLineRepository
import com.rfp.repository.ProposalRepository
import com.rfp.service.documents.DocumentService
import com.rfp.repository.TenderRepository
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.springframework.stereotype.Service
import java.io.ByteArrayOutputStream

@Service
class ReportService(
    private val tenderRepo: TenderRepository,
    private val matchResultRepo: MatchResultRepository,
    private val proposalRepo: ProposalRepository,
    private val proposalLineRepo: ProposalLineRepository,
    private val decisionRepo: MatchDecisionRepository,
    private val productRepo: ProductRepository,
    private val documents: DocumentService,
) {
    /** The quote workbook, for what people decided or for one proposal variant. */
    fun exportXlsx(tenderId: Long, proposalId: Long? = null): ByteArray {
        val tender = tenderRepo.findById(tenderId).orElseThrow { NoSuchElementException("Tender $tenderId not found") }
        return documents.quote(tender, proposalId?.let { id ->
            val proposal = proposalRepo.findById(id).orElse(null)?.takeIf { it.tender.id == tenderId } ?: throw NoSuchElementException("Proposal $id not found")
            proposalLineRepo.findByProposalId(proposal.id).associate { it.line.id to it.selectedProduct?.id }
        })
    }

    /** What people chose, by line; null for a line they left without a product. */
    private fun decisions(tenderId: Long): Map<Long, Product?> {
        val all = decisionRepo.findByTenderId(tenderId)
        val products = productRepo.findAllById(all.mapNotNull { it.productId }).associateBy { it.id }
        return all.associate { it.lineId to it.productId?.let(products::get) }
    }

    fun exportPdf(tenderId: Long, proposalId: Long? = null): ByteArray {
        tenderRepo.findById(tenderId).orElseThrow { NoSuchElementException("Tender $tenderId not found") }
        val proposalProductMap: Map<Long, Product?> = if (proposalId != null) {
            proposalLineRepo.findByProposalId(proposalId)
                .associate { it.line.id to it.selectedProduct }
        } else emptyMap()
        val results = matchResultRepo.findByLineTenderId(tenderId)
        val decided = decisions(tenderId)
        val doc = PDDocument()
        try {
            val arabicFont = try {
                val stream = javaClass.getResourceAsStream("/fonts/NotoSansArabic-Regular.ttf")
                if (stream != null) PDType0Font.load(doc, stream)
                else PDType1Font(Standard14Fonts.FontName.HELVETICA)
            } catch (e: Exception) { PDType1Font(Standard14Fonts.FontName.HELVETICA) }
            val bold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)

            var page = PDPage(); doc.addPage(page)
            var stream = PDPageContentStream(doc, page)
            var y = 750f

            stream.beginText(); stream.setFont(bold, 14f)
            stream.newLineAtOffset(50f, y)
            stream.showText("RFP Matching Report #$tenderId"); stream.endText(); y -= 30f

            results.forEach { r ->
                if (y < 60f) {
                    stream.close(); page = PDPage(); doc.addPage(page)
                    stream = PDPageContentStream(doc, page); y = 750f
                }
                val product = if (proposalId != null) proposalProductMap[r.line.id] else if (r.line.id in decided) decided[r.line.id] else r.product
                stream.beginText(); stream.setFont(arabicFont, 9f)
                stream.newLineAtOffset(50f, y)
                val desc = (r.line.description ?: r.line.rawText).take(40).padEnd(40)
                val matched = (product?.name ?: "NOT FOUND").take(30).padEnd(30)
                stream.showText("$desc | $matched | ${r.score}/100 | ${if (proposalId == null && r.line.id in decided) "decided" else r.status}")
                stream.endText(); y -= 18f
            }
            stream.close()
            val out = ByteArrayOutputStream(); doc.save(out); return out.toByteArray()
        } finally { doc.close() }
    }
}
