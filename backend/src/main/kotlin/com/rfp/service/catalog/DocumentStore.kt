package com.rfp.service.catalog

import com.rfp.domain.Document
import com.rfp.repository.DocumentRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Stage A1 of §4.2: *"Acquire & register. Hash file → dedupe → `document` row with kind/edition/lang. Same hash
 * = no-op (idempotency)."*
 *
 * Content-addressed on disk: the bytes live at `<dir>/<ab>/<hash>`, so the same file stored twice occupies one
 * copy and the path is derivable from the row. Two-level fanout because a flat directory with 50,000 catalog
 * files in it is slow to list on every filesystem that matters.
 *
 * The bytes are kept rather than parsed and discarded, which is what the previous behaviour amounted to. §4.2 A7
 * has the reviewer looking at a *"rendered source crop (from anchor)"*, and an anchor into a file nobody kept
 * points at nothing — which made rule 4's traceability a promise the system could not honour.
 */
@Service
open class DocumentStore(
    private val documentRepo: DocumentRepository,
    @Value("\${rfp.documents.dir:./documents}") private val dir: String = "./documents",
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Registers [bytes], returning the existing row when this tenant has seen them before.
     *
     * [existing] is true on the returned pair when nothing was written — the caller can then skip the parse
     * entirely, which is the point of hashing before doing anything else.
     */
    @Suppress("LongParameterList")
    open fun register(
        bytes: ByteArray,
        filename: String,
        kind: Document.Kind,
        supplierId: Long? = null,
        contentType: String? = null,
        pages: Int? = null,
        edition: String? = null,
        lang: String? = null,
    ): Pair<Document, Boolean> {
        require(bytes.isNotEmpty()) { "Refusing to register an empty file as a document" }
        val hash = sha256(bytes)

        documentRepo.findByFileHash(hash)?.let { found ->
            log.info("Document {} already registered as id {}; skipping storage", filename, found.id)
            return found to true
        }

        val path = write(hash, bytes)
        val saved = documentRepo.save(
            Document(
                supplierId = supplierId,
                fileHash = hash,
                filename = filename,
                contentType = contentType,
                byteSize = bytes.size.toLong(),
                pages = pages,
                kind = kind,
                edition = edition,
                lang = lang,
                storageUri = path.toUri().toString(),
            )
        )
        return saved to false
    }

    /** The stored bytes, or null when the row exists but the file does not — which is worth knowing, loudly. */
    open fun bytesOf(document: Document): ByteArray? {
        val path = pathFor(document.fileHash)
        if (!Files.exists(path)) {
            // A missing file behind a present row means the storage directory moved or was cleaned. Silence here
            // would surface later as a blank source crop that a reviewer would read as "no evidence".
            log.error(
                "Document {} ({}) is registered but its bytes are missing at {}",
                document.id, document.filename, path,
            )
            return null
        }
        return Files.readAllBytes(path)
    }

    open fun bytesOf(documentId: Long): ByteArray? =
        documentRepo.findById(documentId).orElse(null)?.let { bytesOf(it) }

    /**
     * Deletes a tender's file, or one made from it, once nothing refers to it. Registration is by content, so the same file may serve
     * another tender or a catalog; those keep it.
     */
    open fun removeIfUnused(documentId: Long) {
        val document = documentRepo.findById(documentId).orElse(null) ?: return
        if (document.kind !in setOf(Document.Kind.TENDER, Document.Kind.OUTPUT, Document.Kind.DATASHEET) || documentRepo.countReferences(documentId) > 0) return
        documentRepo.delete(document)
        Files.deleteIfExists(pathFor(document.fileHash))
    }

    private fun write(hash: String, bytes: ByteArray): Path {
        val path = pathFor(hash)
        Files.createDirectories(path.parent)
        // Written to a temporary name and moved, so a crash mid-write cannot leave a truncated file at a path
        // whose name promises a particular hash.
        val temp = Files.createTempFile(path.parent, "incoming-", ".part")
        Files.write(temp, bytes)
        Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
        return path
    }

    private fun pathFor(hash: String): Path = Path.of(dir, hash.take(2), hash)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
