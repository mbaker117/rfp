package com.rfp.controller

import com.rfp.service.documents.TemplateContract
import com.rfp.service.documents.TemplateException
import com.rfp.service.documents.TemplateService
import com.rfp.service.documents.Templates
import com.rfp.service.documents.UploadedSheet
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.time.Instant

data class TemplateDto(val id: Long, val kind: String, val language: String, val name: String, val createdAt: Instant)

/** [once] may stand anywhere, [perRow] in the one table row that is repeated. */
data class ContractDto(val kind: String, val format: String, val once: Set<String>, val perRow: Set<String>, val required: Set<String>)
data class TemplatesDto(val templates: List<TemplateDto>, val contracts: List<ContractDto>)

/** The company's own layouts for the documents (§7). Everybody's documents use them, so only an admin changes them. */
@RestController
@RequestMapping("/admin/document-templates")
class DocumentTemplateController(private val templates: TemplateService) {

    @GetMapping
    fun list(): TemplatesDto = TemplatesDto(
        templates.inUse().map { TemplateDto(it.id, it.kind, it.language, it.name, it.createdAt) },
        TemplateContract.entries.map { ContractDto(it.code, if (it.word) "docx" else "xlsx", it.once, it.perRow, it.required) },
    )

    @PostMapping("/{kind}/{language}", consumes = ["multipart/form-data"])
    fun upload(@PathVariable kind: String, @PathVariable language: String, @RequestParam("file") file: MultipartFile, auth: Authentication): TemplatesDto {
        templates.upload(TemplateContract.of(kind), language, UploadedSheet(uploadName(file, "template"), file.bytes), auth.userId())
        return list()
    }

    @DeleteMapping("/{id}")
    fun remove(@PathVariable id: Long, auth: Authentication): TemplatesDto {
        templates.remove(id, auth.userId())
        return list()
    }

    /** A plain template that keeps the contract, to start from. */
    @GetMapping("/sample/{kind}/{language}")
    fun sample(@PathVariable kind: String, @PathVariable language: String): ResponseEntity<ByteArray> {
        require(language in setOf("en", "ar")) { "A template is for 'en' or 'ar'" }
        val contract = TemplateContract.of(kind)
        return ResponseEntity.ok().header("Content-Disposition", "attachment; filename=template-$language-${contract.kind.file}").header("Content-Type", contract.kind.contentType).body(Templates.sample(contract, language))
    }

    @ExceptionHandler(TemplateException::class)
    fun refused(e: TemplateException): ResponseEntity<Map<String, Any?>> = ResponseEntity.badRequest().body(mapOf("error" to e.message, "problems" to e.problems))
}

/** The name is shown and stored, so only its last part is taken, without control characters. */
internal fun uploadName(file: MultipartFile, otherwise: String): String =
    file.originalFilename.orEmpty().substringAfterLast('/').substringAfterLast('\\').filterNot(Char::isISOControl).takeLast(200).ifEmpty { otherwise }
