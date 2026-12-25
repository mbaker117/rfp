package com.rfp.controller

import com.rfp.domain.MatchAlias
import com.rfp.repository.ProductClassRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.TenderLineRepository
import com.rfp.repository.TenderRepository
import com.rfp.service.matching.CorrectionService
import com.rfp.service.matching.DecisionRequest
import com.rfp.service.matching.DecisionResult
import com.rfp.service.matching.MatchAliasService
import com.rfp.service.matching.ProductFinder
import com.rfp.service.matching.SearchResultDto
import com.rfp.service.tender.ReviewConflictException
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import java.time.Instant

fun Authentication.isAdmin(): Boolean = authorities.any { it.authority == "ROLE_ADMIN" }

/** What the tender's owner decides about a line's product. */
@RestController
@RequestMapping("/rfp/{id}")
class MatchDecisionController(
    private val tenderRepo: TenderRepository,
    private val lineRepo: TenderLineRepository,
    private val corrections: CorrectionService,
    private val finder: ProductFinder,
) {

    @PutMapping("/lines/{lineId}/decision")
    fun decide(@PathVariable id: Long, @PathVariable lineId: Long, @RequestBody request: DecisionRequest, auth: Authentication): DecisionResult =
        corrections.decide(tenderRepo.ownedBy(id, auth), lineId, request, auth.userId(), auth.isAdmin())

    @DeleteMapping("/lines/{lineId}/decision")
    fun undo(@PathVariable id: Long, @PathVariable lineId: Long, auth: Authentication): ResponseEntity<Void> {
        corrections.undo(tenderRepo.ownedBy(id, auth), lineId, auth.userId())
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/lines/{lineId}/search")
    fun search(@PathVariable id: Long, @PathVariable lineId: Long, @RequestParam q: String, auth: Authentication): List<SearchResultDto> {
        tenderRepo.ownedBy(id, auth)
        val line = lineRepo.findById(lineId).orElse(null)?.takeIf { it.tender.id == id } ?: throw NoSuchElementException("Line $lineId not found")
        return finder.search(line, q)
    }

    @PostMapping("/decisions/accept")
    fun acceptSuggested(@PathVariable id: Long, @RequestBody request: AcceptRequest, auth: Authentication): Map<String, Int> =
        mapOf("accepted" to corrections.acceptSuggested(tenderRepo.ownedBy(id, auth), request.lineIds.toSet(), auth.userId()))

    @ExceptionHandler(ReviewConflictException::class)
    fun conflict(e: ReviewConflictException): ResponseEntity<Map<String, String?>> = ResponseEntity.status(409).body(mapOf("error" to e.message))
}

data class AliasDto(val id: Long, val alias: String, val status: String, val source: String, val version: Int, val productId: Long?, val productName: String?, val mpn: String?,
    val classId: Long?, val className: String?, val requestedBy: Long?, val updatedAt: Instant)
data class StatusBody(val status: String)

/** Synonyms the matcher knows, with those waiting for a decision first. */
@RestController
@RequestMapping("/admin/match-aliases")
class MatchAliasController(private val aliases: MatchAliasService, private val productRepo: ProductRepository, private val classRepo: ProductClassRepository) {

    @GetMapping
    fun list(): List<AliasDto> = dtos(aliases.list())

    @PatchMapping("/{id}")
    fun setStatus(@PathVariable id: Long, @RequestBody body: StatusBody, auth: Authentication): AliasDto = dtos(listOf(aliases.setStatus(id, body.status, auth.userId()))).single()

    private fun dtos(list: List<MatchAlias>): List<AliasDto> {
        val products = productRepo.findAllById(list.mapNotNull { it.productId }).associateBy { it.id }
        val classes = classRepo.findAllById(list.mapNotNull { it.classId }).associateBy { it.id }
        return list.map { a -> AliasDto(a.id, a.alias, a.status, a.source, a.version, a.productId, products[a.productId]?.name, products[a.productId]?.mpn, a.classId, classes[a.classId]?.name, a.requestedBy, a.updatedAt) }
    }
}
