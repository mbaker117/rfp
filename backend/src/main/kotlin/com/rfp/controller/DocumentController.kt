package com.rfp.controller

import com.rfp.repository.TenderRepository
import com.rfp.service.documents.DatasheetService
import com.rfp.service.documents.DocumentKind
import com.rfp.service.documents.DocumentService
import com.rfp.service.documents.DocumentsDto
import com.rfp.service.documents.LetterBody
import com.rfp.service.documents.MissingSourceException
import com.rfp.service.documents.RevisionDto
import com.rfp.service.documents.SetupBody
import com.rfp.service.documents.SheetReport
import com.rfp.service.documents.UploadedSheet
import com.rfp.service.tender.ReviewConflictException
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile

/** The documents of a tender, for its owner (§7). */
@RestController
@RequestMapping("/rfp/{id}/documents")
class DocumentController(private val tenderRepo: TenderRepository, private val documents: DocumentService, private val datasheets: DatasheetService) {

    @GetMapping
    fun overview(@PathVariable id: Long, auth: Authentication): DocumentsDto = documents.overview(tenderRepo.ownedBy(id, auth))

    @PutMapping("/setup")
    fun saveSetup(@PathVariable id: Long, @RequestBody body: SetupBody, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        documents.saveSetup(tender, body)
        return documents.overview(tender)
    }

    @PostMapping("/letter/draft")
    fun draftLetter(@PathVariable id: Long, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        documents.draftLetter(tender, auth.userId())
        return documents.overview(tender)
    }

    @PutMapping("/letter")
    fun saveLetter(@PathVariable id: Long, @RequestBody body: LetterBody, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        documents.saveLetter(tender, body, auth.userId())
        return documents.overview(tender)
    }

    @PostMapping("/revisions")
    fun prepare(@PathVariable id: Long, auth: Authentication): RevisionDto = documents.prepare(tenderRepo.ownedBy(id, auth), auth.userId())

    @GetMapping("/revisions/{revision}/{kind}")
    fun file(@PathVariable id: Long, @PathVariable revision: Int, @PathVariable kind: String, auth: Authentication): ResponseEntity<ByteArray> {
        val file = documents.file(tenderRepo.ownedBy(id, auth), revision, DocumentKind.of(kind))
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=${file.name}").header("Content-Type", file.contentType).body(file.bytes)
    }

    /** Files are given to products by their names. */
    @PostMapping("/datasheets", consumes = ["multipart/form-data"])
    fun attachByName(@PathVariable id: Long, @RequestParam("files") files: List<MultipartFile>, auth: Authentication): SheetReport {
        val tender = tenderRepo.ownedBy(id, auth)
        return datasheets.attachByName(tender, documents.offered(tender), files.map(::sheet), auth.userId())
    }

    @PostMapping("/datasheets/{productId}", consumes = ["multipart/form-data"])
    fun attach(@PathVariable id: Long, @PathVariable productId: Long, @RequestParam("file") file: MultipartFile, @RequestParam(required = false) pages: String?,
        @RequestParam(defaultValue = "false") shared: Boolean, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        val product = documents.offered(tender).firstOrNull { it.id == productId } ?: throw NoSuchElementException("This tender does not offer product $productId")
        datasheets.attach(tender, product, sheet(file), pages, shared, auth.userId(), auth.isAdmin())
        return documents.overview(tender)
    }

    @DeleteMapping("/datasheets/{productId}")
    fun detach(@PathVariable id: Long, @PathVariable productId: Long, auth: Authentication): DocumentsDto {
        val tender = tenderRepo.ownedBy(id, auth)
        datasheets.detach(tender, productId, auth.userId())
        return documents.overview(tender)
    }

    /** The name is shown and stored, so only its last part is taken, without control characters. */
    private fun sheet(file: MultipartFile) = UploadedSheet(file.originalFilename.orEmpty().substringAfterLast('/').substringAfterLast('\\').filterNot(Char::isISOControl).takeLast(200).ifEmpty { "datasheet.pdf" }, file.bytes)

    @ExceptionHandler(ReviewConflictException::class, MissingSourceException::class)
    fun conflict(e: RuntimeException): ResponseEntity<Map<String, String?>> = ResponseEntity.status(409).body(mapOf("error" to e.message))
}
