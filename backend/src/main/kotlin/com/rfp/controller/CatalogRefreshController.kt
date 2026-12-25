package com.rfp.controller

import com.rfp.domain.CatalogDiff
import com.rfp.domain.CatalogIngest
import com.rfp.repository.CatalogDiffRepository
import com.rfp.repository.CatalogIngestRepository
import com.rfp.repository.SupplierRepository
import com.rfp.repository.ProductRepository
import com.rfp.service.catalog.CatalogAge
import com.rfp.service.catalog.CatalogRefreshService
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.time.Instant

/** A new edition whose differences wait. The counts leave prices out of [changed]. */
data class EditionDto(
    val id: Long, val supplier: String, val file: String?, val uploadedAt: Instant?, val complete: Boolean,
    val new: Long, val changed: Long, val prices: Long, val missing: Long, val conflicts: Long,
)
/** [checkedAt]: null when nobody ever confirmed that the catalog is complete and current. */
data class CatalogAgeDto(val supplierId: Long, val supplier: String, val checkedAt: Instant?, val refreshDays: Int, val due: Boolean, val old: Boolean)
data class RefreshOverview(val editions: List<EditionDto>, val suppliers: List<CatalogAgeDto>)
data class RefreshDays(val days: Int)

/** New editions of catalogs and how old the live ones are (§4.3). Admins only: accepting one changes what everybody is offered. */
@RestController
@RequestMapping("/admin/catalog-refresh")
@PreAuthorize("hasRole('ADMIN')")
class CatalogRefreshController(
    private val refresh: CatalogRefreshService,
    private val diffs: CatalogDiffRepository,
    private val ingests: CatalogIngestRepository,
    private val suppliers: SupplierRepository,
    private val products: ProductRepository,
    private val age: CatalogAge,
) {
    @GetMapping
    fun overview(): RefreshOverview {
        val counts = diffs.countStaged(CatalogDiff.Resolution.PENDING).groupBy { it[0] as Long }
        val all = suppliers.findAll().associateBy { it.id }
        val editions = ingests.findAllById(counts.keys).sortedBy { it.startedAt }.map { edition(it, all[it.supplier.id]?.name.orEmpty(), counts.getValue(it.id)) }
        val withCatalog = products.supplierIds().toSet()
        return RefreshOverview(editions, all.values.filter { it.id in withCatalog }.map {
            CatalogAgeDto(it.id, it.name, it.catalogAsOf, it.refreshDays, age.due(it), age.oldSince(it.catalogAsOf) != null)
        }.sortedWith(compareBy({ !it.due }, { it.checkedAt ?: Instant.EPOCH }, { it.supplier })))
    }

    private fun edition(ingest: CatalogIngest, supplier: String, rows: List<Array<Any>>): EditionDto {
        fun count(change: CatalogDiff.Change, price: Boolean? = null) = rows.filter { it[1] == change && (price == null || it[2] == price) }.sumOf { it[3] as Long }
        return EditionDto(ingest.id, supplier, ingest.filename, ingest.startedAt, ingest.complete,
            count(CatalogDiff.Change.NEW), count(CatalogDiff.Change.FIELD_CHANGED, false), count(CatalogDiff.Change.FIELD_CHANGED, true),
            count(CatalogDiff.Change.DISAPPEARED), count(CatalogDiff.Change.CONFLICT_WITH_VERIFIED))
    }

    @PostMapping("/{id}/accept")
    fun accept(@PathVariable id: Long, @RequestParam group: String, auth: Authentication): ResponseEntity<Any> {
        val chosen = CatalogRefreshService.Group.entries.firstOrNull { it.name.equals(group, ignoreCase = true) } ?: return ResponseEntity.badRequest().body(mapOf("error" to "Unknown group '$group'"))
        return act { refresh.acceptAll(id, chosen, reviewerOf(auth)).also { refresh.anchor(id, it.toAnchor) }.let { mapOf("applied" to it.applied, "left" to it.left) } }
    }

    @PostMapping("/{id}/keep-missing")
    fun keepMissing(@PathVariable id: Long, auth: Authentication): ResponseEntity<Any> = act { mapOf("applied" to refresh.keepMissing(id, reviewerOf(auth)).applied, "left" to 0) }

    @PostMapping("/{id}/discard")
    fun discard(@PathVariable id: Long): ResponseEntity<Any> = act { mapOf("applied" to 0, "left" to 0, "discarded" to refresh.discard(id)) }

    @PostMapping("/suppliers/{id}/current")
    fun current(@PathVariable id: Long): ResponseEntity<Any> = act { refresh.stillCurrent(id); mapOf("status" to "ok") }

    @PutMapping("/suppliers/{id}/every")
    fun every(@PathVariable id: Long, @RequestBody body: RefreshDays): ResponseEntity<Any> = act { refresh.refreshEvery(id, body.days); mapOf("status" to "ok") }

    private fun act(body: () -> Any): ResponseEntity<Any> = try {
        ResponseEntity.ok(body())
    } catch (e: IllegalArgumentException) {
        ResponseEntity.badRequest().body(mapOf("error" to e.message))
    } catch (e: IllegalStateException) {
        ResponseEntity.status(409).body(mapOf("error" to e.message))
    }
}
