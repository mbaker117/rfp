package com.rfp.controller

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.ProductClassRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderLineRepository
import com.rfp.repository.TenderRepository
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.catalog.SourceCropRenderer
import com.rfp.service.tender.*
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.math.BigDecimal

data class ReviewLineDto(
    val id: Long,
    val lineNo: String?,
    val description: String?,
    /** The row as printed. For a file with no page to show, this is the evidence. */
    val rawText: String,
    val qty: BigDecimal?,
    val qtyUnit: String?,
    val className: String?,
    val needsReview: Boolean,
    val reviewed: Boolean,
    val reasons: List<String>,
    val attributes: List<ReviewAttributeDto>,
    val brands: List<String>,
    val equalAllowed: Boolean?,
    val parts: List<ReviewPartDto>,
    val source: JsonNode?,
    val hasCrop: Boolean,
)

data class ReviewAttributeDto(val name: String, val value: String, val unit: String?, val confidence: Double, val human: Boolean)
data class ReviewPartDto(val description: String, val qty: BigDecimal?)

data class TenderReviewDto(
    val tenderId: Long,
    val filename: String,
    val status: String,
    val lines: List<ReviewLineDto>,
    /** `tender.extraction_report`: unread pages, numbering gaps, skipped rows, cost. */
    val extraction: JsonNode?,
    val classes: List<String>,
    /** Proposals made before a correction do not contain it. */
    val hasProposals: Boolean,
)

data class AcceptRequest(val lineIds: List<Long> = emptyList())

/** The E6 review queue of one tender (§5.1). Open to the tender's owner, like everything else about it. */
@RestController
@RequestMapping("/rfp/{id}/review")
class TenderReviewController(
    private val tenderRepo: TenderRepository,
    private val lineRepo: TenderLineRepository,
    private val classRepo: ProductClassRepository,
    private val proposalRepo: ProposalRepository,
    private val reviewService: TenderReviewService,
    private val documentStore: DocumentStore,
    private val cropRenderer: SourceCropRenderer,
) {
    private val mapper = ObjectMapper()

    @GetMapping
    fun queue(@PathVariable id: Long, auth: Authentication): TenderReviewDto {
        val tender = owned(id, auth)
        return TenderReviewDto(
            tenderId = id, filename = tender.filename, status = tender.status,
            lines = lineRepo.findByTenderId(id).map { dto(it, tender) },
            extraction = ExtractionReportView.of(tender.extractionReport),
            classes = classRepo.findAll().map { it.name }.sorted(),
            hasProposals = proposalRepo.findByTenderId(id).isNotEmpty(),
        )
    }

    @PostMapping("/accept")
    fun accept(@PathVariable id: Long, @RequestBody request: AcceptRequest, auth: Authentication): Map<String, Int> =
        mapOf("accepted" to reviewService.accept(owned(id, auth), request.lineIds.toSet(), userId(auth)))

    @PatchMapping("/{lineId}")
    fun edit(@PathVariable id: Long, @PathVariable lineId: Long, @RequestBody edit: LineEdit, auth: Authentication): ReviewLineDto =
        owned(id, auth).let { dto(reviewService.edit(it, lineId, edit, userId(auth)), it) }

    @PostMapping("/{lineId}/split")
    fun split(@PathVariable id: Long, @PathVariable lineId: Long, auth: Authentication): Map<String, Int> =
        mapOf("added" to reviewService.split(owned(id, auth), lineId, userId(auth)).size)

    @DeleteMapping("/{lineId}")
    fun dismiss(@PathVariable id: Long, @PathVariable lineId: Long, auth: Authentication): ResponseEntity<Void> {
        reviewService.dismiss(owned(id, auth), lineId)
        return ResponseEntity.noContent().build()
    }

    /** 404 rather than a blank picture when there is nothing to show; see CatalogReviewController.crop. */
    @GetMapping("/{lineId}/crop", produces = [MediaType.IMAGE_PNG_VALUE])
    fun crop(@PathVariable id: Long, @PathVariable lineId: Long, auth: Authentication): ResponseEntity<ByteArray> {
        val tender = owned(id, auth)
        val line = lineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == id }
        val png = line?.takeIf { hasPage(it) }?.let { tender.documentId }?.let(documentStore::bytesOf)?.let { cropRenderer.crop(it, withSurroundings(line.sourceAnchor)) }
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(png)
    }

    @ExceptionHandler(ReviewConflictException::class)
    fun conflict(e: ReviewConflictException): ResponseEntity<Map<String, String?>> = ResponseEntity.status(409).body(mapOf("error" to e.message))

    private fun userId(auth: Authentication): Long = auth.name.toLongOrNull() ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

    private fun owned(id: Long, auth: Authentication): Tender {
        val user = userId(auth)
        val tender = tenderRepo.findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
        if (tender.userId != user) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        return tender
    }

    private fun hasPage(line: TenderLine) = line.sourceAnchor?.let(mapper::readTree)?.has("page") == true

    /**
     * The row at the full width of the page with its neighbours. What a reviewer looks for is often what the row's own
     * box leaves out: the quantity at the far right, or the rest of a description on the next line.
     */
    private fun withSurroundings(anchor: String?): String? {
        val source = anchor?.let(mapper::readTree) as? com.fasterxml.jackson.databind.node.ObjectNode ?: return anchor
        val box = source["bbox"]?.takeIf { it.size() == 4 } ?: return anchor
        source.putArray("bbox").add(0.0).add(maxOf(0.0, box[1].asDouble() - ROOM)).add(PAGE_WIDTH).add(box[3].asDouble() + ROOM)
        return source.toString()
    }

    private companion object {
        /** About three printed rows, in PDF points. */
        const val ROOM = 42.0
        /** Wider than any page; the renderer stops at the edge. */
        const val PAGE_WIDTH = 20_000.0
    }

    private fun dto(line: TenderLine, tender: Tender): ReviewLineDto {
        val contract = line.extracted?.let(mapper::readTree) ?: LineContractReader.legacy(line, mapper)
        val brands = LineContractReader.brands(contract)
        return ReviewLineDto(
            id = line.id, lineNo = line.lineNo, description = line.description, rawText = line.rawText, qty = line.qty, qtyUnit = line.qtyUnit,
            className = contract["class_guess"]?.get("code")?.asText() ?: line.productClass?.name,
            needsReview = line.needsReview, reviewed = line.reviewedAt != null, reasons = line.reviewReasons.toList(),
            attributes = LineContractReader.attributes(contract).map { a ->
                ReviewAttributeDto(a.name, listOfNotNull(a.value, a.valueHi).joinToString("-") { if (it is BigDecimal) it.toPlainString() else it.toString() }, a.unit, a.confidence, a.human)
            },
            brands = brands.map { listOfNotNull(it.brand, it.series).joinToString(" ") },
            equalAllowed = brands.firstOrNull()?.equalAllowed,
            parts = LineContractReader.parts(contract).map { ReviewPartDto(it.description, it.qty) },
            source = line.sourceAnchor?.let(mapper::readTree),
            hasCrop = tender.documentId != null && hasPage(line),
        )
    }
}
