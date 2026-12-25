package com.rfp.controller

import com.rfp.repository.TenderRepository
import com.rfp.service.documents.DocumentKind
import com.rfp.service.documents.DocumentService
import com.rfp.service.documents.DocumentsDto
import com.rfp.service.documents.RevisionDto
import com.rfp.service.documents.SetupBody
import com.rfp.service.tender.ReviewConflictException
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*

/** The documents of a tender, for its owner (§7). */
@RestController
@RequestMapping("/rfp/{id}/documents")
class DocumentController(private val tenderRepo: TenderRepository, private val documents: DocumentService) {

    @GetMapping
    fun overview(@PathVariable id: Long, auth: Authentication): DocumentsDto = documents.overview(tenderRepo.ownedBy(id, auth))

    @PutMapping("/setup")
    fun saveSetup(@PathVariable id: Long, @RequestBody body: SetupBody, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        documents.saveSetup(tender, body)
        return documents.overview(tender)
    }

    @PostMapping("/revisions")
    fun prepare(@PathVariable id: Long, auth: Authentication): RevisionDto = documents.prepare(tenderRepo.ownedBy(id, auth), auth.userId())

    @GetMapping("/revisions/{revision}/{kind}")
    fun file(@PathVariable id: Long, @PathVariable revision: Int, @PathVariable kind: String, auth: Authentication): ResponseEntity<ByteArray> {
        val file = documents.file(tenderRepo.ownedBy(id, auth), revision, DocumentKind.of(kind))
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=${file.name}").header("Content-Type", file.contentType).body(file.bytes)
    }

    @ExceptionHandler(ReviewConflictException::class)
    fun conflict(e: ReviewConflictException): ResponseEntity<Map<String, String?>> = ResponseEntity.status(409).body(mapOf("error" to e.message))
}
