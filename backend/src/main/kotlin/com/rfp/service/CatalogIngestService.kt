// backend/src/main/kotlin/com/rfp/service/CatalogIngestService.kt
package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.*
import com.rfp.dto.*
import com.rfp.repository.*
import com.rfp.service.catalog.CatalogAnchorService
import com.rfp.service.catalog.CatalogRefreshService
import com.rfp.service.catalog.ClassMatcher
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.catalog.EditionProduct
import com.rfp.service.catalog.ProductFinder
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

@Service
open class CatalogIngestService(
    private val supplierRepo: SupplierRepository,
    private val productClassRepo: ProductClassRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val productRepo: ProductRepository,
    private val productPriceRepo: ProductPriceRepository,
    private val priceHistoryRepo: ProductPriceHistoryRepository,
    private val ingestRepo: CatalogIngestRepository,
    private val llmService: LlmService,
    private val unitService: UnitNormalizationService,
    private val docParser: DocumentParsingService,
    @Value("\${rfp.catalog.chunk-chars:12000}") private val chunkChars: Int = 12_000,
    @Value("\${rfp.catalog.max-chunks:150}") private val maxChunks: Int = 150,
    @Value("\${rfp.catalog.parallelism:4}") private val parallelism: Int = 4,
    private val chunkCacheRepo: CatalogChunkCacheRepository? = null,
    private val schemaService: AttributeSchemaService? = null,
    @Value("\${rfp.llm.model:}") private val model: String = "",
    private val documentStore: DocumentStore? = null,
    private val anchorService: CatalogAnchorService? = null,
    private val classMatcher: ClassMatcher? = null,
    private val refresh: CatalogRefreshService? = null,
) {
    private val finder = ProductFinder(productRepo)
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    @Async("taskExecutor")
    open fun ingestFile(supplierId: Long, bytes: ByteArray, fileType: String, kind: String, filename: String? = null) {
        val supplier = supplierRepo.findById(supplierId).orElseThrow()
        val ingest = ingestRepo.save(CatalogIngest(supplier = supplier, kind = kind, filename = filename ?: fileType, status = "RUNNING", startedAt = Instant.now()))
        try {
            // A1 before anything is read: an anchor is only worth writing if the bytes it points into are kept.
            val document = documentStore?.register(bytes, filename ?: "catalog.$fileType", Document.Kind.CATALOG, supplierId)?.first
            val registered = if (document == null) ingest else ingestRepo.save(ingest.copy(documentId = document.id))
            val rawText = docParser.extractText(bytes, fileType)
            // A value is anchored to a page of a PDF or to a row of a spreadsheet. A Word catalog has neither.
            runIngest(registered, rawText, "upload", pdf = bytes.takeIf { fileType.equals("pdf", ignoreCase = true) }, sheet = bytes.takeIf { fileType.lowercase() in setOf("xlsx", "xls") })
        } catch (e: Exception) {
            // Reload so the step log and product count written during the run are kept.
            val latest = ingestRepo.findById(ingest.id).orElse(ingest)
            ingestRepo.save(latest.copy(status = "FAILED", errorMsg = e.message, finishedAt = Instant.now()))
            supplierRepo.save(supplierRepo.findById(supplierId).orElse(supplier).copy(scrapeStatus = "FAILED"))
        }
    }

    /**
     * Sends the document to the LLM chunk by chunk (up to [parallelism] calls at a time) and saves
     * products in document order. Unseen products are marked stale only when every chunk of the
     * whole document was processed, so a capped or partially failed run never stales products it
     * simply did not read.
     */
    /**
     * Tags this import's LLM calls so spend rolls up per import (§8.2, cost per catalog SKU) and the import
     * budget applies. The chunk workers run on their own threads, so each one is tagged again inside its task.
     */
    // Internal — package-private for tests
    fun runIngest(ingest: CatalogIngest, rawText: String, source: String, pdf: ByteArray? = null, sheet: ByteArray? = null) =
        llmService.withIngest(ingest.id) { doIngest(ingest, rawText, source, pdf, sheet) }

    private fun doIngest(ingest: CatalogIngest, rawText: String, source: String, pdf: ByteArray?, sheet: ByteArray?) {
        val supplier = ingest.supplier
        val chunks = CatalogChunker.chunkWithPages(rawText, chunkChars)
        if (chunks.isEmpty()) throw IllegalStateException("No text could be extracted from the document (is it a scanned PDF?)")
        val toProcess = chunks.take(maxChunks)
        val capped = chunks.size > toProcess.size

        var current = ingest
        fun log(line: String, itemsFound: Int? = current.itemsFound) {
            current = ingestRepo.save(current.copy(
                stepLog = current.stepLog?.trimEnd()?.let { "$it\n$line" } ?: line,
                itemsFound = itemsFound
            ))
        }

        log("Document: ${rawText.length} chars in ${chunks.size} chunk(s)" +
            if (capped) "; processing the first ${toProcess.size} only (capped by rfp.catalog.max-chunks, the rest of the document is skipped)" else "")

        // Later editions change nothing by themselves: they are compared, and a person decides (§4.3).
        val edition = mutableListOf<EditionProduct>().takeIf { refresh?.stages(supplier) == true }

        val seenIds = mutableSetOf<Long>()
        val touchedClassIds = mutableSetOf<Long>()
        val createdIds = mutableSetOf<Long>()
        val pagesByProduct = linkedMapOf<Long, IntRange>()
        var failedChunks = 0
        var incompleteChunks = 0
        var consecutiveFailures = 0
        val workers = parallelism.coerceAtLeast(1)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            toProcess.withIndex().chunked(workers).forEach { wave ->
                val knownClasses = knownClassSchemas()
                val futures = wave.map { (i, chunk) ->
                    // withIngest again: the run tag is thread-local and these calls are made on pool threads.
                    i to pool.submit(Callable { llmService.withIngest(ingest.id) { extractCached(chunk.text, knownClasses) } })
                }
                for ((i, future) in futures) {
                    val label = "Chunk ${i + 1}/${toProcess.size}"
                    val outcome = try {
                        future.get()
                    } catch (e: ExecutionException) {
                        val cause = e.cause ?: e
                        failedChunks++
                        consecutiveFailures++
                        log("$label failed: ${cause.message}")
                        if (isFatal(cause)) {
                            futures.forEach { it.second.cancel(true) }
                            throw cause
                        }
                        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                            futures.forEach { it.second.cancel(true) }
                            throw LlmException("Stopped after $MAX_CONSECUTIVE_FAILURES consecutive chunks failed. Last error: ${cause.message}")
                        }
                        continue
                    }
                    consecutiveFailures = 0
                    if (outcome.stillTruncated) incompleteChunks++
                    if (edition != null) {
                        outcome.products.forEach { p ->
                            val (productClass, confidence, specs) = understand(p, outcome.products, supplier.id)
                            edition += EditionProduct(findExisting(p, supplier.id), productClass, confidence, p.name, p.mpn, specs, p.price, p.currency, toProcess[i].pages.takeIf { pdf != null })
                        }
                    } else saveProducts(outcome.products, supplier, source, seenIds, touchedClassIds, createdIds).forEach { pagesByProduct.putIfAbsent(it, toProcess[i].pages) }
                    log("$label: ${outcome.products.size} product(s)" + when {
                        outcome.fromCache -> " (from cache)"
                        outcome.stillTruncated -> " (WARNING: some rows may be missing, the answer was still cut off after ${outcome.calls} calls)"
                        outcome.calls > 1 -> " (answer hit the output limit; continued in ${outcome.calls} calls)"
                        else -> ""
                    }, edition?.size ?: seenIds.size)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        if (failedChunks == toProcess.size) throw LlmException("All ${toProcess.size} chunk(s) failed")

        val complete = !capped && failedChunks == 0 && incompleteChunks == 0
        if (edition != null) {
            current = ingestRepo.save(current.copy(staged = true, complete = complete, itemsFound = edition.size))
            val staged = refresh!!.stage(current, edition, complete)
            if (!complete) log("The document was only partially read, so products missing from it are not reported")
            log(if (staged.counts.isEmpty()) "Compared with the current catalog: nothing changed" else "Compared with the current catalog: " +
                CatalogDiff.Change.entries.mapNotNull { c -> staged.counts[c]?.let { "$it ${WORDS.getValue(c)}" } }.joinToString(", ") +
                ". An administrator has to confirm these; nothing has changed yet")
            if (staged.known > 0) log("${staged.known} difference(s) were turned down before and are not asked again")
            finish(current, edition.size, complete && staged.current)
            return
        }

        if (complete) {
            // Mark ingest-sourced products not seen in this run as stale.
            // Exclude crawler-discovered products (canonicalSourceUrl != null) to prevent
            // a PDF upload from staling products that were found by the adaptive crawler.
            productRepo.findBySupplierId(supplier.id)
                .filter { it.id !in seenIds && !it.isStale && it.canonicalSourceUrl == null }
                .forEach { productRepo.save(it.copy(isStale = true)) }
        } else {
            log("Existing products were not marked stale because the document was only partially processed")
        }

        schemaService?.let { schema ->
            // Never fail an import over its class schemas; the admin endpoint can re-run the sync.
            try {
                val r = schema.syncClasses(touchedClassIds)
                if (r.added + r.fixed + r.removed + r.merged + r.values > 0)
                    log("Attribute definitions: ${r.added} added, ${r.fixed} corrected, ${r.removed} identifier(s) removed" +
                        (if (r.merged > 0) ", ${r.merged} duplicate spec name(s) merged" else "") +
                        (if (r.values > 0) ", ${r.values} value spelling(s) merged" else ""))
            } catch (e: Exception) {
                log("Attribute definitions were not updated: ${e.message}")
            }
        }

        log("Finished: ${seenIds.size} product(s) from ${toProcess.size - failedChunks}/${toProcess.size} chunk(s)", seenIds.size)
        current = finish(current.copy(complete = complete), seenIds.size, complete)

        // Last, with the run already DONE: reading table cells takes minutes per dozen pages, and the catalog is
        // usable without it. A failure here costs evidence, not products, so it never fails the import.
        if ((pdf != null || sheet != null) && anchorService != null) {
            try {
                if (pdf != null) anchorService.publish(CatalogAnchorService.Source(pdf, ingest.documentId, ingest.id), pagesByProduct, createdIds) { log(it) }
                else anchorService.publishSheet(CatalogAnchorService.Source(sheet!!, ingest.documentId, ingest.id), pagesByProduct.keys, createdIds) { log(it) }
            } catch (e: Exception) {
                log("Source anchors were not written: ${e.message}")
            }
        }
    }

    /** [upToDate]: the live catalog now is what this document says. */
    private fun finish(ingest: CatalogIngest, items: Int, upToDate: Boolean): CatalogIngest {
        val done = ingestRepo.save(ingest.copy(status = "DONE", itemsFound = items, finishedAt = Instant.now()))
        // Read again when somebody may have changed it during the minutes this took.
        val supplier = if (refresh == null) ingest.supplier else supplierRepo.findById(ingest.supplier.id).orElse(ingest.supplier)
        // lastScrapedAt is what CatalogRefreshJob takes its cutoff from.
        supplierRepo.save(supplier.copy(scrapeStatus = "DONE", lastScrapedAt = Instant.now(), catalogAsOf = if (upToDate) ingest.startedAt ?: Instant.now() else supplier.catalogAsOf))
        return done
    }

    private data class ChunkOutcome(
        val products: List<ParsedProduct>,
        val calls: Int,
        val stillTruncated: Boolean,
        val fromCache: Boolean = false
    )

    /** Serves the chunk from [chunkCacheRepo] when the same text was already extracted with this prompt and model. */
    private fun extractCached(text: String, knownClasses: List<ClassSchema>): ChunkOutcome {
        val repo = chunkCacheRepo ?: return extractCompletely(text, knownClasses)
        val key = sha256("$CATALOG_PROMPT_VERSION|$model|$text")
        repo.findByCacheKey(key)?.let { cached ->
            return ChunkOutcome(mapper.readValue(cached.products), calls = 0, stillTruncated = false, fromCache = true)
        }
        val outcome = extractCompletely(text, knownClasses)
        if (!outcome.stillTruncated) {
            try {
                repo.save(CatalogChunkCache(cacheKey = key, products = mapper.writeValueAsString(outcome.products),
                    productCount = outcome.products.size))
            } catch (_: DataIntegrityViolationException) { /* same chunk cached concurrently */ }
        }
        return outcome
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /**
     * Extracts [text]. While the answer is cut off at the output token limit, asks again for the same whole
     * text (so every table heading stays in view) listing what was already extracted, up to
     * [MAX_CALLS_PER_CHUNK] calls. Stops early if a call adds nothing new.
     */
    private fun extractCompletely(text: String, knownClasses: List<ClassSchema>): ChunkOutcome {
        val products = mutableListOf<ParsedProduct>()
        val seen = linkedSetOf<String>()
        var calls = 0
        var truncated: Boolean
        do {
            val result = try {
                llmService.parseCatalogChunk(text, knownClasses, seen.toList())
            } catch (e: LlmException) {
                // A failed continuation must not throw away what the earlier calls extracted:
                // keep it and flag the chunk as incomplete. The first call, and fatal errors, still fail the chunk.
                if (calls == 0 || isFatal(e)) throw e
                return ChunkOutcome(products, calls + 1, stillTruncated = true)
            }
            calls++
            val fresh = result.products.filter { seen.add(identity(it)) }
            products += fresh
            truncated = result.truncated
        } while (truncated && fresh.isNotEmpty() && calls < MAX_CALLS_PER_CHUNK)
        return ChunkOutcome(products, calls, stillTruncated = truncated)
    }

    /** The supplier's item number is the most specific identifier in a catalog, then the part number. */
    private fun identity(p: ParsedProduct): String =
        (p.attributes["item_no"]?.toString()?.takeIf { it.isNotBlank() } ?: p.mpn?.takeIf { it.isNotBlank() } ?: p.name).trim()

    private fun knownClassSchemas(): List<ClassSchema> =
        productClassRepo.findAll().map { pc ->
            ClassSchema(pc.name, attrDefRepo.findByProductClassId(pc.id).map {
                AttrSchema(it.name, it.datatype, it.canonicalUnit)
            })
        }

    /** Credit, auth and permission errors fail every chunk the same way, so stop at the first one. */
    private fun isFatal(e: Throwable): Boolean =
        e is LlmException && e.message?.let { FATAL_LLM_ERROR.containsMatchIn(it) } == true

    private fun findExisting(p: ParsedProduct, supplierId: Long): Product? = finder.find(supplierId, p.attributes["item_no"]?.toString(), p.mpn, p.name)

    /** The class and the specs of an extracted product, in the catalog's own names and units. */
    private fun understand(p: ParsedProduct, all: List<ParsedProduct>, supplierId: Long): Triple<ProductClass, Float?, Map<String, Any>> {
        val (productClass, confidence) = resolveOrCreateClass(supplierId, p.className, all.filter { it.className == p.className })
        val specs = schemaService?.canonicalize(productClass.id, p.attributes) ?: p.attributes
        return Triple(productClass, confidence, unitService.normalizeAttributes(specs, attrDefRepo.findByProductClassId(productClass.id)))
    }

    private fun saveProducts(
        parsed: List<ParsedProduct>, supplier: Supplier, source: String,
        seenIds: MutableSet<Long>, touchedClassIds: MutableSet<Long> = mutableSetOf(),
        createdIds: MutableSet<Long> = mutableSetOf()
    ): List<Long> =
        parsed.map { p ->
            val (productClass, classConfidence, normalizedAttrs) = understand(p, parsed, supplier.id)
            touchedClassIds += productClass.id
            val attrsJson = mapper.writeValueAsString(normalizedAttrs)

            val existing = findExisting(p, supplier.id)

            val product = if (existing != null) {
                seenIds.add(existing.id)
                // Identifiers and name are refreshed too, which also repairs rows an older name-based match merged.
                productRepo.save(existing.copy(
                    name = p.name,
                    mpn = p.mpn?.takeIf { it.isNotBlank() } ?: existing.mpn,
                    productClass = productClass,
                    attributes = attrsJson,
                    isStale = false,
                    classConfidence = classConfidence,
                    updatedAt = Instant.now()
                ))
            } else {
                val saved = productRepo.save(Product(
                    supplier = supplier,
                    productClass = productClass,
                    name = p.name,
                    mpn = p.mpn,
                    attributes = attrsJson,
                    classConfidence = classConfidence,
                    source = source
                ))
                seenIds.add(saved.id)
                createdIds.add(saved.id)
                saved
            }

            // Handle price separately — never in LLM context; isolated try so one bad price
            // doesn't abort the whole ingest
            if (p.price != null) {
                try {
                    val existingPrice = productPriceRepo.findById(product.id).orElse(null)
                    if (existingPrice != null && existingPrice.price != null &&
                        existingPrice.price.compareTo(p.price) != 0) {
                        priceHistoryRepo.save(ProductPriceHistory(product = product,
                            price = existingPrice.price, currency = existingPrice.currency))
                    }
                    productPriceRepo.save(ProductPrice(productId = product.id,
                        price = p.price, currency = p.currency))
                } catch (_: Exception) { /* price save failed; product already saved, continue */ }
            }
            product.id
        }

    /**
     * The class of that name, else the class it is another name for (§4.2 A5), else a new one. The confidence is null
     * for a new class: nothing has judged yet whether the catalog needed it.
     */
    private fun resolveOrCreateClass(supplierId: Long, className: String, products: List<ParsedProduct>): Pair<ProductClass, Float?> {
        productClassRepo.findByNameIgnoreCase(className)?.let { return it to 1.0f }
        classMatcher?.match(supplierId, className, products.map { it.name }.distinct(), products.flatMap { it.attributes.keys }.distinct())
            ?.let { return it.productClass to it.confidence }
        val definition = llmService.defineClass(className, products.take(5).map { it.name + " " + it.attributes.toString() })
        val productClass = productClassRepo.save(ProductClass(name = definition.className, autoCreated = true))
        definition.attributeDefs.forEach { d ->
            attrDefRepo.save(AttributeDef(
                productClass = productClass,
                name = d.name, label = d.label,
                datatype = d.datatype, matchOp = d.matchOp,
                canonicalUnit = d.canonicalUnit,
                allowedValues = d.allowedValues.toTypedArray()
            ))
        }
        return productClass to null
    }

    private companion object {
        const val MAX_CONSECUTIVE_FAILURES = 3
        const val MAX_CALLS_PER_CHUNK = 8
        val WORDS = mapOf(CatalogDiff.Change.NEW to "new product(s)", CatalogDiff.Change.FIELD_CHANGED to "changed value(s)",
            CatalogDiff.Change.DISAPPEARED to "product(s) no longer listed", CatalogDiff.Change.CONFLICT_WITH_VERIFIED to "conflict(s) with checked values")
        val FATAL_LLM_ERROR = Regex("""LLM API error (400|401|403)\b""")
    }
}
