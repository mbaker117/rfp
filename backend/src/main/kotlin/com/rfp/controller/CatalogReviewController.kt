package com.rfp.controller

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.CatalogDiff
import com.rfp.domain.StagedProduct
import com.rfp.repository.CatalogIngestRepository
import com.rfp.repository.StagedProductRepository
import com.rfp.service.catalog.CatalogAnchorService
import com.rfp.service.catalog.CatalogRefreshService
import com.rfp.repository.ProductAttributeRepository
import com.rfp.repository.ProductRepository
import com.rfp.service.catalog.CatalogReviewService
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.catalog.SourceCropRenderer
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.util.UUID

/** One row of the review queue, as the reviewer's table shows it. */
data class ReviewItemDto(
    val id: Long,
    val change: String,
    val productId: Long?,
    val productName: String?,
    val mpn: String?,
    val field: String?,
    val oldValue: String?,
    val newValue: String?,
    val oldProvenance: String?,
    val newProvenance: String?,
    /** True when a source crop can be rendered for this item; the UI hides the panel when it cannot. */
    val hasCrop: Boolean,
    val createdAt: String,
    /** True when nothing has been written yet and the decision is what applies it. */
    val staged: Boolean = false,
    /** What the new edition says about a product the catalog does not have. */
    val specs: Map<String, Any>? = null,
)

data class ReviewQueueDto(
    val items: List<ReviewItemDto>,
    val page: Int,
    val totalPages: Int,
    val totalPending: Long,
    /** Pending counts per kind — the queue's own health check (§4.2 A7 measures review rate). */
    val byKind: Map<String, Long>,
)

data class FixRequest(val value: String)

/**
 * The A7 review queue's API (spec §4.2).
 *
 * Admin-only, like every other admin path: a review action writes at `provenance = human`, which outranks
 * every machine source, so it is the most consequential write in the system.
 */
@RestController
@RequestMapping("/admin/catalog-review")
@PreAuthorize("hasRole('ADMIN')")
class CatalogReviewController(
    private val reviewService: CatalogReviewService,
    private val productRepo: ProductRepository,
    private val attributeRepo: ProductAttributeRepository,
    private val documentStore: DocumentStore,
    private val cropRenderer: SourceCropRenderer,
    private val stagedRepo: StagedProductRepository,
    private val ingestRepo: CatalogIngestRepository,
    private val anchors: CatalogAnchorService,
    private val refresh: CatalogRefreshService,
) {
    private val mapper = ObjectMapper()


    @GetMapping
    fun queue(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "50") size: Int,
        @RequestParam(required = false) change: String?,
    ): ResponseEntity<ReviewQueueDto> {
        val kind = change?.let { runCatching { CatalogDiff.Change.valueOf(it.uppercase()) }.getOrNull() }
        val pending = reviewService.pending(page, size, kind)

        val products = productRepo.findAllById(pending.content.mapNotNull { it.productId }).associateBy { it.id }

        val editions = stagedRepo.findAllById(pending.content.mapNotNull { it.stagedId }).associateBy { it.id }

        return ResponseEntity.ok(
            ReviewQueueDto(
                items = pending.content.map { diff ->
                    val product = diff.productId?.let { products[it] }
                    val edition = diff.stagedId?.let { editions[it] }
                    ReviewItemDto(
                        id = diff.id,
                        change = diff.change.name,
                        productId = diff.productId,
                        productName = product?.name ?: edition?.name,
                        mpn = product?.mpn ?: edition?.mpn,
                        field = diff.field,
                        oldValue = diff.oldValue,
                        newValue = diff.newValue,
                        oldProvenance = diff.oldProvenance,
                        newProvenance = diff.newProvenance,
                        hasCrop = if (edition != null) edition.pageFrom != null else diff.productId?.let { cropAvailable(it, diff.field) } ?: false,
                        createdAt = diff.createdAt.toString(),
                        staged = diff.staged,
                        specs = edition?.takeIf { diff.change == CatalogDiff.Change.NEW }?.let(::specsOf),
                    )
                },
                page = pending.number,
                totalPages = pending.totalPages,
                totalPending = pending.totalElements,
                byKind = reviewService.summary().mapKeys { it.key.name },
            )
        )
    }

    @PostMapping("/{diffId}/accept")
    fun accept(@PathVariable diffId: Long, @RequestHeader("Authorization") auth: String): ResponseEntity<Any> =
        act {
            reviewService.accept(diffId, reviewerId()).also { d ->
                if (d.staged && d.change == CatalogDiff.Change.NEW) refresh.anchor(d.ingestId!!, setOf(d.productId!!))
            }
        }

    @PostMapping("/{diffId}/reject")
    fun reject(@PathVariable diffId: Long, @RequestHeader("Authorization") auth: String): ResponseEntity<Any> =
        act { reviewService.reject(diffId, reviewerId()) }

    @PostMapping("/{diffId}/fix")
    fun fix(@PathVariable diffId: Long, @RequestBody request: FixRequest): ResponseEntity<Any> {
        if (request.value.isBlank()) {
            return ResponseEntity.badRequest().body(mapOf("error" to "A correction cannot be blank"))
        }
        return act { reviewService.fix(diffId, request.value.trim(), reviewerId()) }
    }

    /**
     * The crop the reviewer looks at. Returns 404 rather than a blank image when there is none: a blank crop
     * reads as "the page is empty there", which is a claim about the document rather than about us.
     */
    @GetMapping("/{diffId}/crop", produces = [MediaType.IMAGE_PNG_VALUE])
    fun crop(@PathVariable diffId: Long): ResponseEntity<ByteArray> {
        val item = reviewService.pending(0, 1).content.firstOrNull { it.id == diffId }
            ?: reviewService.find(diffId)
            ?: return ResponseEntity.notFound().build()
        item.stagedId?.let { return editionPage(item.ingestId, it) }
        val productId = item.productId ?: return ResponseEntity.notFound().build()

        val attribute = attributeOf(productId, item.field) ?: return ResponseEntity.notFound().build()
        val documentId = attribute.sourceDocumentId ?: return ResponseEntity.notFound().build()
        val bytes = documentStore.bytesOf(documentId) ?: return ResponseEntity.notFound().build()

        val png = cropRenderer.crop(bytes, attribute.sourceAnchor) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(png)
    }

    /** The page of the new edition that lists the product. Its cells are located only once the values are accepted. */
    private fun editionPage(ingestId: Long?, stagedId: Long): ResponseEntity<ByteArray> {
        val edition = stagedRepo.findById(stagedId).orElse(null)
        val bytes = ingestId?.let { ingestRepo.findById(it).orElse(null) }?.documentId?.let { documentStore.bytesOf(it) }
        if (edition?.pageFrom == null || edition.pageTo == null || bytes == null) return ResponseEntity.notFound().build()
        val page = anchors.pageOf(bytes, listOfNotNull(specsOf(edition)["item_no"]?.toString(), edition.mpn), edition.pageFrom..edition.pageTo)
        val png = cropRenderer.crop(bytes, """{"page":$page}""") ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(png)
    }

    private fun specsOf(edition: StagedProduct): Map<String, Any> = mapper.readValue(edition.attributes, object : TypeReference<Map<String, Any>>() {})

    private fun cropAvailable(productId: Long, field: String?): Boolean {
        val attribute = attributeOf(productId, field) ?: return false
        return attribute.sourceAnchor != null && attribute.sourceDocumentId != null
    }

    /**
     * The attribute whose evidence to show. An item about a whole product has no field, so any cell of the product's
     * row will do; an item about a field whose row is missing shows nothing, never another field's cell.
     */
    private fun attributeOf(productId: Long, field: String?) =
        if (field != null) reviewService.attributeFor(productId, field)
        else attributeRepo.findByProductId(productId).let { rows ->
            rows.firstOrNull { it.sourceAnchor?.contains("bbox") == true } ?: rows.firstOrNull { it.sourceAnchor != null }
        }

    private fun act(body: () -> Any): ResponseEntity<Any> = try {
        ResponseEntity.ok(mapOf("status" to "ok", "result" to body().toString()))
    } catch (e: IllegalArgumentException) {
        // An unknown diff and an already-resolved one are both the caller's mistake, not a server fault, and the
        // message says which — a reviewer racing a colleague needs to know they lost rather than that it broke.
        ResponseEntity.status(409).body(mapOf("error" to (e.message ?: "Cannot resolve this item")))
    } catch (e: IllegalStateException) {
        ResponseEntity.status(409).body(mapOf("error" to (e.message ?: "Cannot resolve this item")))
    }

    /** The reviewer's id, which `JwtFilter` put in the security context as the user id. */
    private fun reviewerId(): UUID = reviewerOf(org.springframework.security.core.context.SecurityContextHolder.getContext().authentication)
}

/**
 * app_user ids are numeric while provenance records a UUID, so the user id is widened deterministically. Not random:
 * the same reviewer must be the same uuid on every row they verify.
 */
internal fun reviewerOf(auth: Authentication?): UUID = UUID.nameUUIDFromBytes("app_user:${auth?.name ?: "unknown"}".toByteArray())
