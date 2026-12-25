package com.rfp.controller

import com.rfp.domain.TenderLine
import com.rfp.repository.ProductPriceRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.ProposalLineRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderLineRepository
import com.rfp.repository.TenderRepository
import com.rfp.repository.TenderSupplierRepository
import com.rfp.service.MatchingEngineService
import com.rfp.service.ProposalDto
import com.rfp.service.ProposalService
import com.rfp.service.matching.Answer
import com.rfp.service.matching.CorrectionService
import com.rfp.service.matching.DecisionRequest
import org.springframework.data.domain.PageRequest
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal

/** With a [reason] the change is kept as a correction, and remembered as far as [learnScope] says (§6.8). */
data class OverrideRequest(val productId: Long, val reason: String? = null, val learnScope: String = "none", val aliasText: String? = null, val note: String? = null)

data class SearchResultDto(
    val productId: Long,
    val name: String,
    val mpn: String?,
    val score: Int,
    val lineVerdict: Answer?,
    /** Requirements it fails or does not state. */
    val notConfirmed: List<String>,
    /** A rule says not to offer this product on this line. */
    val ruledOut: Boolean,
    val price: BigDecimal?,
    val currency: String,
    val supplierName: String
)

@RestController
@RequestMapping("/rfp/{rfpId}/proposals")
class ProposalController(
    private val proposalService: ProposalService,
    private val tenderLineRepo: TenderLineRepository,
    private val productRepo: ProductRepository,
    private val productPriceRepo: ProductPriceRepository,
    private val matching: MatchingEngineService,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val tenderRepo: TenderRepository,
    private val proposalRepo: ProposalRepository,
    private val proposalLineRepo: ProposalLineRepository,
    private val corrections: CorrectionService,
) {
    @PostMapping
    fun generate(@PathVariable rfpId: Long, auth: Authentication): ResponseEntity<Map<String, String>> {
        tenderRepo.ownedBy(rfpId, auth)
        proposalService.generateProposals(rfpId)
        return ResponseEntity.ok(mapOf("status" to "generating"))
    }

    @GetMapping
    fun list(@PathVariable rfpId: Long, auth: Authentication): ResponseEntity<List<ProposalDto>> {
        tenderRepo.ownedBy(rfpId, auth)
        return ResponseEntity.ok(proposalService.getProposals(rfpId))
    }

    @PatchMapping("/{proposalId}/lines/{lineId}")
    fun override(
        @PathVariable rfpId: Long,
        @PathVariable proposalId: Long,
        @PathVariable lineId: Long,
        @RequestBody req: OverrideRequest,
        auth: Authentication
    ): ResponseEntity<Map<String, Any?>> {
        val line = requireOwn(rfpId, proposalId, lineId, auth)
        // Only what the search could have shown: another supplier's product is not on offer for this tender.
        val product = productRepo.findById(req.productId).orElse(null)?.takeIf { it.offered && it.supplier.id in tenderSupplierRepo.findSupplierIdsByTenderId(rfpId) }
            ?: throw NoSuchElementException("Product ${req.productId} not found")
        val learned = req.reason?.let {
            corrections.record(line, proposalLineRepo.findByProposalIdAndLineId(proposalId, lineId)?.selectedProduct?.id, product,
                DecisionRequest(productId = req.productId, reason = it, learnScope = req.learnScope, aliasText = req.aliasText, note = req.note), auth.userId(), auth.isAdmin())
        }
        proposalService.overrideLine(proposalId, lineId, req.productId)
        return ResponseEntity.ok(mapOf("status" to "ok", "learned" to learned))
    }

    @GetMapping("/{proposalId}/lines/{lineId}/search")
    fun search(
        @PathVariable rfpId: Long,
        @PathVariable proposalId: Long,
        @PathVariable lineId: Long,
        @RequestParam q: String,
        auth: Authentication
    ): ResponseEntity<List<SearchResultDto>> {
        val line = requireOwn(rfpId, proposalId, lineId, auth)
        val supplierIds = tenderSupplierRepo.findSupplierIdsByTenderId(rfpId)
        val found = productRepo.searchByNameOrMpn(q, PageRequest.of(0, 50)).content.filter { it.supplier.id in supplierIds && it.offered }
        val verdicts = matching.check(line, found.map { it.id })
        val ruledOut = matching.ruledOut(line, found.map { it.id })
        val results = found.map { p ->
            val price = productPriceRepo.findById(p.id).orElse(null)
            val verdict = verdicts[p.id]
            SearchResultDto(
                productId = p.id,
                name = p.name,
                mpn = p.mpn,
                score = verdict?.score ?: 0,
                lineVerdict = verdict?.lineVerdict,
                notConfirmed = verdict?.results.orEmpty().filter { !it.informational && it.verdict != Answer.COMPLIANT }.map { it.attr },
                ruledOut = p.id in ruledOut,
                price = price?.price,
                currency = price?.currency ?: "JOD",
                supplierName = p.supplier.name
            )
        }.sortedWith(compareBy<SearchResultDto> { it.ruledOut }.thenByDescending { it.score }).take(10)

        return ResponseEntity.ok(results)
    }

    /**
     * The line, when the tender is the user's and both the proposal and the line are that tender's. Checking the
     * tender alone would let its owner reach anyone's proposal by putting their own tender's id in the address.
     */
    private fun requireOwn(rfpId: Long, proposalId: Long, lineId: Long, auth: Authentication): TenderLine {
        tenderRepo.ownedBy(rfpId, auth)
        proposalRepo.findById(proposalId).orElse(null)?.takeIf { it.tender.id == rfpId }
            ?: throw NoSuchElementException("Proposal $proposalId not found")
        return tenderLineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == rfpId }
            ?: throw NoSuchElementException("Line $lineId not found")
    }
}
