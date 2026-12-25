package com.rfp.controller

import com.rfp.domain.Tender
import com.rfp.domain.TenderSupplier
import com.rfp.domain.TenderSupplierId
import com.rfp.repository.*
import com.rfp.service.catalog.CatalogAge
import com.rfp.service.MatchingEngineService
import com.rfp.service.ReportService
import com.rfp.service.TenderExtractionService
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.documents.DocumentService
import com.rfp.service.matching.Route
import com.rfp.service.tender.ExtractionReportView
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.time.Instant

data class TenderSummaryDto(
    val id: Long,
    val filename: String,
    val status: String,
    val createdAt: Instant,
    val lineCount: Int,
    val proposalCount: Int,
    val supplierIds: List<Long>
)

data class MatchRequestBody(val supplierIds: List<Long>? = null)

/** Who the tender is for and whose consultant judges it; blank means nobody has said. */
data class PartiesBody(val clientRef: String? = null, val consultant: String? = null) {
    fun checked() = PartiesBody(clientRef?.trim()?.ifEmpty { null }, consultant?.trim()?.ifEmpty { null }).also {
        require(listOfNotNull(it.clientRef, it.consultant).all { name -> name.length <= 200 }) { "A client or consultant name is at most 200 characters" }
    }
}

@RestController
@RequestMapping("/rfp")
open class RfpController(
    private val tenderRepo: TenderRepository,
    private val tenderLineRepo: TenderLineRepository,
    private val matchResultRepo: MatchResultRepository,
    private val extractionService: TenderExtractionService,
    private val matchingService: MatchingEngineService,
    private val reportService: ReportService,
    private val proposalRepo: ProposalRepository,
    private val proposalLineRepo: ProposalLineRepository,
    private val tenderSupplierRepo: TenderSupplierRepository,
    private val supplierRepo: SupplierRepository,
    private val documentStore: DocumentStore,
    private val ruleRepo: MatchRuleRepository,
    private val decisionRepo: MatchDecisionRepository,
    private val productRepo: ProductRepository,
    private val documents: DocumentService,
    private val age: CatalogAge,
) {
    @PostMapping("/upload", consumes = ["multipart/form-data"])
    fun upload(
        @RequestParam("file") file: MultipartFile,
        @RequestParam("supplierIds", required = false, defaultValue = "") supplierIds: List<Long>,
        @RequestParam("clientRef", required = false) clientRef: String?,
        @RequestParam("consultant", required = false) consultant: String?,
        auth: Authentication
    ): ResponseEntity<Map<String, Any>> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val parties = PartiesBody(clientRef, consultant).checked()
        val ext = file.originalFilename?.substringAfterLast('.', "")?.lowercase() ?: ""
        if (ext !in setOf("pdf", "docx", "doc", "xlsx", "xls"))
            return ResponseEntity.badRequest().body(mapOf("error" to "Unsupported file type"))

        val tender = tenderRepo.save(Tender(userId = userId, filename = file.originalFilename ?: "upload", fileType = ext, clientRef = parties.clientRef, consultant = parties.consultant))
        extractionService.extract(tender.id, file.bytes, ext, supplierIds)
        return ResponseEntity.ok(mapOf("rfpId" to tender.id))
    }

    @GetMapping
    fun list(auth: Authentication): ResponseEntity<List<TenderSummaryDto>> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tenders = tenderRepo.findByUserIdOrderByCreatedAtDesc(userId)
        val summaries = tenders.map { t ->
            TenderSummaryDto(
                id = t.id,
                filename = t.filename,
                status = t.status,
                createdAt = t.createdAt,
                lineCount = tenderLineRepo.findByTenderId(t.id).size,
                proposalCount = proposalRepo.findByTenderId(t.id).size,
                supplierIds = tenderSupplierRepo.findSupplierIdsByTenderId(t.id)
            )
        }
        return ResponseEntity.ok(summaries)
    }

    @Transactional
    @DeleteMapping("/{id}")
    fun delete(@PathVariable id: Long, auth: Authentication): ResponseEntity<Void> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
        if (tender.userId != userId) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()

        val files = listOfNotNull(tender.documentId) + documents.fileIds(id)
        proposalRepo.findByTenderId(id).forEach { proposalLineRepo.deleteByProposalId(it.id) }
        proposalRepo.deleteByTenderId(id)
        matchResultRepo.deleteByLineTenderId(id)
        tenderSupplierRepo.deleteByTenderId(id)
        tenderLineRepo.deleteByTenderId(id)
        ruleRepo.deleteByScopeAndScopeRef("tender", id.toString())
        tenderRepo.deleteById(id)
        tenderRepo.flush()      // so that the deleted tender no longer counts as a user of its files
        files.forEach(documentStore::removeIfUnused)
        return ResponseEntity.noContent().build()
    }

    @Transactional
    @PostMapping("/{id}/match")
    fun match(
        @PathVariable id: Long,
        @RequestBody(required = false) body: MatchRequestBody?,
        auth: Authentication
    ): ResponseEntity<Map<String, Any>> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
        if (tender.userId != userId) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()

        val newSupplierIds = body?.supplierIds
        if (!newSupplierIds.isNullOrEmpty()) {
            tenderSupplierRepo.deleteByTenderId(id)
            newSupplierIds.forEach { sid ->
                tenderSupplierRepo.save(
                    TenderSupplier(
                        id = TenderSupplierId(id, sid),
                        tender = tender,
                        supplier = supplierRepo.getReferenceById(sid)
                    )
                )
            }
        }
        proposalRepo.findByTenderId(id).forEach { proposalLineRepo.deleteByProposalId(it.id) }
        proposalRepo.deleteByTenderId(id)
        matchResultRepo.deleteByLineTenderId(id)
        tenderRepo.save(tender.copy(status = "pending_match"))
        // matchAsync runs on another thread and returns at once for a tender that is already done, which is what it
        // would still read before this transaction commits.
        afterCommit { matchingService.matchAsync(id) }
        return ResponseEntity.ok(mapOf("jobId" to "rfp-$id-match"))
    }

    /** Takes effect the next time the tender is matched. */
    @PatchMapping("/{id}/parties")
    fun parties(@PathVariable id: Long, @RequestBody body: PartiesBody, auth: Authentication): PartiesBody {
        val tender = tenderRepo.ownedBy(id, auth)
        return body.checked().also { tenderRepo.save(tender.copy(clientRef = it.clientRef, consultant = it.consultant)) }
    }

    @GetMapping("/{id}/report")
    fun report(@PathVariable id: Long, auth: Authentication): ResponseEntity<Map<String, Any?>> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
        if (tender.userId != userId) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        val lines = tenderLineRepo.findByTenderId(id)
        val decisions = decisionRepo.findByTenderId(id).associateBy { it.lineId }
        val chosen = productRepo.findAllById(decisions.values.mapNotNull { it.productId }).associateBy { it.id }
        val results = matchResultRepo.findByLineTenderId(id).map { r ->
            mapOf(
                "lineId" to r.line.id,
                "lineNo" to r.line.lineNo,
                "needsReview" to r.line.needsReview,
                "description" to r.line.description,
                "qty" to r.line.qty,
                "matchType" to r.matchType,
                "score" to r.score,
                "status" to r.status,
                "matchedProduct" to r.product?.name,
                "mpn" to r.product?.mpn,
                "attributeVerdicts" to r.attributeVerdicts,
                "alternatives" to r.alternatives,
                "reason" to r.reason,
                "relaxations" to r.relaxations,
                "explanation" to r.explanation,
                "lineVerdict" to r.lineVerdict,
                "rulesApplied" to r.rulesApplied,
                "accessories" to r.accessories,
                "suggestedProductId" to r.product?.id,
                // How old our knowledge of the product is, when that is too long (§6.5).
                "stalenessNote" to age.note((decisions[r.line.id]?.let { chosen[it.productId] } ?: r.product)?.supplier?.catalogAsOf),
                "route" to Route.effective(r.route, r.line.needsReview),
                "confidence" to r.confidence,
                "confidenceSignals" to r.confidenceSignals,
                "decision" to decisions[r.line.id]?.let { d -> mapOf("outcome" to d.outcome, "productId" to d.productId, "name" to chosen[d.productId]?.name, "mpn" to chosen[d.productId]?.mpn, "decidedAt" to d.decidedAt) }
            )
        }
        return ResponseEntity.ok(mapOf("rfpId" to tender.id, "status" to tender.status, "lineCount" to lines.size, "items" to results,
            "clientRef" to tender.clientRef, "consultant" to tender.consultant,
            "reviewCount" to lines.count { it.needsReview }, "extraction" to ExtractionReportView.of(tender.extractionReport)))
    }

    @GetMapping("/{id}/report/export")
    fun export(
        @PathVariable id: Long,
        @RequestParam format: String,
        @RequestParam(required = false) proposalId: Long?,
        auth: Authentication
    ): ResponseEntity<ByteArray> {
        val userId = auth.name.toLongOrNull() ?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()
        val tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
        if (tender.userId != userId) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        return when (format.lowercase()) {
            "xlsx" -> ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=quote-$id.xlsx")
                .header("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                .body(reportService.exportXlsx(id, proposalId))
            "pdf" -> ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=report-$id.pdf")
                .header("Content-Type", "application/pdf")
                .body(reportService.exportPdf(id, proposalId))
            else -> ResponseEntity.badRequest().build()
        }
    }

    private fun afterCommit(action: () -> Unit) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return action()
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = action()
        })
    }
}
