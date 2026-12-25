package com.rfp.service.documents

import com.rfp.domain.Document
import com.rfp.domain.ProductDatasheet
import com.rfp.domain.Tender
import com.rfp.repository.ProductDatasheetRepository
import com.rfp.service.AuditLog
import com.rfp.service.catalog.DocumentStore
import org.apache.pdfbox.Loader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class UploadedSheet(val name: String, val bytes: ByteArray)

/** [attached]: product name by file; [problems]: why a file was not used. */
data class SheetReport(val attached: Map<String, String>, val problems: Map<String, String>)

/** Attaches data sheets to the products a tender offers (§7: cut sheets). */
@Service
open class DatasheetService(private val repo: ProductDatasheetRepository, private val store: DocumentStore, private val audit: AuditLog) {

    /** [pages] such as `3` or `3-5`; the whole file when blank. [shared]: for every tender, which only an admin may say. */
    @Transactional
    open fun attach(tender: Tender, product: DossierProduct, file: UploadedSheet, pages: String?, shared: Boolean, userId: Long, admin: Boolean): ProductDatasheet {
        require(!shared || admin) { "Only an administrator can attach a data sheet for every tender" }
        val total = pageCount(file)
        val range = range(pages, total)
        val document = store.register(file.bytes, file.name, Document.Kind.DATASHEET, contentType = "application/pdf", pages = total).first
        val scope = if (shared) null else tender.id
        val before = repo.findFor(listOf(product.id), tender.id).firstOrNull { it.tenderId == scope }
        val saved = repo.save(ProductDatasheet(before?.id ?: 0, productId = product.id, tenderId = scope, documentId = document.id, pageFrom = range.first, pageTo = range.last, createdBy = userId))
        audit.record(userId, "datasheet_attached", "product", product.id, mapOf("tender" to scope, "document" to document.id, "pages" to "${range.first}-${range.last}"))
        return saved
    }

    /** Several files at once, each given to the product whose part number is its name. Anything unclear is reported and left. */
    @Transactional
    open fun attachByName(tender: Tender, offered: List<DossierProduct>, files: List<UploadedSheet>, userId: Long): SheetReport {
        require(files.size <= MAX_FILES) { "Upload at most $MAX_FILES files at once" }
        val products = offered.distinctBy { it.id }.filter { key(it.mpn).length >= MIN_KEY }
        val attached = linkedMapOf<String, String>()
        val problems = linkedMapOf<String, String>()
        files.forEach { file ->
            val name = key(file.name.substringBeforeLast('.'))
            // The longest number wins: NSX100F.pdf is not for the NSX100.
            val fits = products.filter { key(it.mpn) in name }.let { all -> all.filter { p -> key(p.mpn).length == all.maxOf { key(it.mpn).length } } }
            when (fits.size) {
                0 -> problems[file.name] = "No offered product has a part number like this file's name"
                1 -> try {
                    attach(tender, fits.single(), file, null, shared = false, userId, admin = false)
                    attached[file.name] = fits.single().name
                } catch (e: IllegalArgumentException) { problems[file.name] = e.message.orEmpty() }
                else -> problems[file.name] = "More than one offered product has this part number"
            }
        }
        return SheetReport(attached, problems)
    }

    /** Takes this tender's own sheet away. The file stays: a revision made with it can still be made again. */
    @Transactional
    open fun detach(tender: Tender, productId: Long, userId: Long) {
        val own = repo.findFor(listOf(productId), tender.id).firstOrNull { it.tenderId == tender.id } ?: throw NoSuchElementException("This tender has no data sheet of its own for the product")
        repo.delete(own)
        audit.record(userId, "datasheet_removed", "product", productId, mapOf("tender" to tender.id))
    }

    private fun pageCount(file: UploadedSheet): Int {
        require(file.bytes.size in 1..MAX_BYTES) { "A data sheet is a PDF of at most ${MAX_BYTES / 1_000_000} MB" }
        return try { Loader.loadPDF(file.bytes).use { it.numberOfPages } } catch (e: java.io.IOException) { throw IllegalArgumentException("${file.name} is not a PDF that can be opened without a password") }
            .also { require(it > 0) { "${file.name} has no pages" } }
    }

    private fun range(pages: String?, total: Int): IntRange {
        val text = pages?.trim().orEmpty()
        val range = if (text.isEmpty()) 1..total else {
            val m = requireNotNull(PAGES.matchEntire(text)) { "Write the pages as 3 or 3-5" }
            val from = m.groupValues[1].toInt()
            from..(m.groupValues[2].toIntOrNull() ?: from)
        }
        require(range.first >= 1 && range.last <= total && !range.isEmpty()) { "The file has pages 1 to $total" }
        require(range.count() <= MAX_PAGES) { "Choose at most $MAX_PAGES pages; this would add ${range.count()}" }
        return range
    }

    private fun key(s: String?) = s.orEmpty().uppercase().filter(Char::isLetterOrDigit)

    private companion object {
        const val MAX_PAGES = 20
        const val MAX_FILES = 200
        const val MAX_BYTES = 50_000_000
        /** A shorter number turns up in file names by chance. */
        const val MIN_KEY = 4
        val PAGES = Regex("""(\d{1,5})(?:\s*[-–]\s*(\d{1,5}))?""")
    }
}
