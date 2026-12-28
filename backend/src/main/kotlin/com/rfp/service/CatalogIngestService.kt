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
import com.rfp.service.catalog.DecimalComma
import com.rfp.service.catalog.Make
import com.rfp.service.catalog.ProductFinder
import com.rfp.service.catalog.Stated
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Duration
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
    /** Ask for a large catalog in one batch: half the price, and the import takes up to a day. */
    @Value("\${rfp.catalog.batch:false}") private val batch: Boolean = false,
    @Value("\${rfp.llm.catalog-budget-usd:0}") private val budgetUsd: BigDecimal = BigDecimal.ZERO,
) {
    private val logger = org.slf4j.LoggerFactory.getLogger(javaClass)
    private val finder = ProductFinder(productRepo) { id -> productPriceRepo.findById(id).orElse(null)?.let { p -> p.price?.let { it to p.currency } } }
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    @Async("taskExecutor")
    open fun ingestFile(supplierId: Long, bytes: ByteArray, fileType: String, kind: String, filename: String? = null) {
        val supplier = supplierRepo.findById(supplierId).orElseThrow()
        val ingest = ingestRepo.save(CatalogIngest(supplier = supplier, kind = kind, filename = filename ?: fileType, status = "RUNNING", startedAt = Instant.now()))
        try {
            // A1 before anything is read: an anchor is only worth writing if the bytes it points into are kept.
            val document = documentStore?.register(bytes, filename ?: "catalog.$fileType", Document.Kind.CATALOG, supplierId)?.first
            val registered = if (document == null) ingest else ingestRepo.save(ingest.copy(documentId = document.id))
            // A second batch for the same pages would be paid for twice.
            if (batch && document != null) check(!ingestRepo.existsByDocumentIdAndStatus(document.id, WAITING)) { "This file is already being read; the import before this one waits for the answers" }
            read(registered, bytes, fileType)
        } catch (e: Exception) {
            fail(ingest, e)
        }
    }

    private fun read(ingest: CatalogIngest, bytes: ByteArray, fileType: String) =
        // A value is anchored to a page of a PDF or to a row of a spreadsheet. A Word catalog has neither.
        runIngest(ingest, docParser.extractText(bytes, fileType), "upload", pdf = bytes.takeIf { fileType.equals("pdf", ignoreCase = true) }, sheet = bytes.takeIf { fileType.lowercase() in setOf("xlsx", "xls") })

    private fun fail(ingest: CatalogIngest, e: Exception) {
        // Reload so the step log and product count written during the run are kept.
        val latest = ingestRepo.findById(ingest.id).orElse(ingest)
        ingestRepo.save(latest.copy(status = "FAILED", errorMsg = e.message, finishedAt = Instant.now()))
        supplierRepo.findById(ingest.supplier.id).ifPresent { supplierRepo.save(it.copy(scrapeStatus = "FAILED")) }
    }

    /** A batch is answered within 24 hours or not at all; this is a little later. */
    open fun overdue(ingest: CatalogIngest): Boolean = ingest.startedAt?.isBefore(Instant.now().minus(Duration.ofHours(26))) ?: true

    /**
     * Goes on with an import whose batch is answered; the caller has claimed it. The answers become cached chunks and
     * the import runs again from the start, so whatever the batch did not answer is simply asked directly.
     */
    @Async("taskExecutor")
    open fun resume(ingestId: Long) {
        val ingest = ingestRepo.findById(ingestId).orElseThrow()
        try {
            val answers = try {
                llmService.withIngest(ingest.id) { llmService.catalogBatchAnswers(ingest.batchId!!) }
            } catch (e: Exception) {
                if (!overdue(ingest)) { ingestRepo.save(ingest.copy(status = WAITING)); return }      // asked again in a minute
                emptyMap()
            }
            answers.filterValues { !it.truncated }.forEach { (key, result) -> remember(key, result.products) }
            val line = "The batch is answered: ${answers.size} chunk(s) can be used"
            val current = ingestRepo.save(ingest.copy(stepLog = "${ingest.stepLog.orEmpty().trimEnd()}\n$line"))
            val bytes = documentStore!!.bytesOf(ingest.documentId!!) ?: throw IllegalStateException("The catalog file is missing from the document store")
            read(current, bytes, ingest.filename!!.substringAfterLast('.'))
        } catch (e: Exception) {
            fail(ingest, e)
        }
    }

    /**
     * Sends what no earlier import has read to the provider as one batch and leaves the import waiting. The first
     * chunks are read directly: their kinds of product go into the batch's instructions, so that a hundred answers
     * written side by side do not each invent their own names, and a wrong key or model shows at once.
     */
    private fun batched(ingest: CatalogIngest, chunks: List<String>, log: (String) -> Unit): String? {
        val cache = chunkCacheRepo ?: return null
        if (!batch || ingest.batchId != null || ingest.documentId == null || documentStore == null || !llmService.canBatchCatalogs()) return null
        val unread = chunks.distinct().filter { cache.findByCacheKey(chunkKey(it)) == null }
        val workers = parallelism.coerceAtLeast(1)
        if (unread.size < workers + MIN_BATCH) return null
        if (budgetUsd.signum() > 0) { log("Not asked as a batch: a batch cannot be stopped at the import's budget"); return null }
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val known = knownClassSchemas()
            pool.invokeAll(unread.take(workers).map { text -> Callable { llmService.withIngest(ingest.id) { extractCached(text, known) } } }).forEach { future ->
                val products = try { future.get().products } catch (e: ExecutionException) { if (isFatal(e.cause ?: e)) throw e.cause ?: e else return@forEach }
                products.map { it.className }.distinct().forEach { name -> resolveOrCreateClass(ingest.supplier.id, name, products.filter { it.className == name }) }
            }
        } finally {
            pool.shutdownNow()
        }
        val rest = unread.drop(workers)
        return try {
            llmService.submitCatalogBatch(rest.associateBy(::chunkKey), knownClassSchemas()).also { log("${rest.size} chunk(s) were sent as one batch at half the price. The answers usually come within an hour, at most within a day") }
        } catch (e: Exception) {
            log("The batch was not accepted, so the chunks are read one by one: ${e.message}")
            null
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

        val commas = DecimalComma.usedIn(rawText)
        if (commas) log("Numbers are printed with a decimal comma and stored with a point")

        batched(current, toProcess.map { it.text }) { log(it) }?.let { id ->
            ingestRepo.save(current.copy(status = WAITING, batchId = id))
            return
        }

        // Later editions change nothing by themselves: they are compared, and a person decides (§4.3).
        val edition = mutableListOf<EditionProduct>().takeIf { refresh?.stages(supplier) == true }

        val seenIds = mutableSetOf<Long>()
        val touchedClassIds = mutableSetOf<Long>()
        val createdIds = mutableSetOf<Long>()
        val said = mutableMapOf<Long, Stated>()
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
                        future.get().let { o -> o.copy(products = o.products.map { p ->
                            p.copy(attributes = Make.corrected(if (commas) DecimalComma.plain(p.attributes) else p.attributes, p.mpn, p.name))
                        }) }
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
                            edition += EditionProduct(findExisting(p, specs, supplier.id, said), productClass, confidence, p.name, p.mpn, specs, p.price, p.currency, toProcess[i].pages.takeIf { pdf != null })
                        }
                    } else saveProducts(outcome.products, supplier, source, seenIds, said, touchedClassIds, createdIds).forEach { pagesByProduct.putIfAbsent(it, toProcess[i].pages) }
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
            current = finish(current, edition.size, complete && staged.current)
            val places = edition.filter { it.existing?.id in staged.unsourced }.associate { it.existing!!.id to it.pages }
            if (places.isNotEmpty()) anchor(current, pdf, sheet, places.mapNotNull { (id, pages) -> pages?.let { id to it } }.toMap(), places.keys, emptySet(), quiet = true) { log(it) }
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
                val r = schema.syncClasses(touchedClassIds, imported = seenIds.toSet())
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

        anchor(current, pdf, sheet, pagesByProduct, pagesByProduct.keys, createdIds, quiet = false) { log(it) }
    }

    /**
     * Last, with the run already DONE: reading table cells takes minutes per dozen pages, and the catalog is usable
     * without it. A failure here costs evidence, not products, so it never fails the import.
     */
    private fun anchor(ingest: CatalogIngest, pdf: ByteArray?, sheet: ByteArray?, pages: Map<Long, IntRange>, products: Set<Long>, created: Set<Long>, quiet: Boolean, log: (String) -> Unit) {
        if (anchorService == null) return
        try {
            if (pdf != null) anchorService.publish(CatalogAnchorService.Source(pdf, ingest.documentId, ingest.id), pages, created, quiet, log)
            else if (sheet != null) anchorService.publishSheet(CatalogAnchorService.Source(sheet, ingest.documentId, ingest.id), products, created, quiet, log)
        } catch (e: Exception) {
            log("Source anchors were not written: ${e.message}")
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
        val key = chunkKey(text)
        repo.findByCacheKey(key)?.let { cached ->
            return ChunkOutcome(mapper.readValue(cached.products), calls = 0, stillTruncated = false, fromCache = true)
        }
        val outcome = extractCompletely(text, knownClasses)
        if (!outcome.stillTruncated) remember(key, outcome.products)
        return outcome
    }

    private fun chunkKey(text: String) = sha256("$CATALOG_PROMPT_VERSION|$model|$text")

    private fun remember(key: String, products: List<ParsedProduct>) {
        try {
            chunkCacheRepo?.save(CatalogChunkCache(cacheKey = key, products = mapper.writeValueAsString(products), productCount = products.size))
        } catch (_: DataIntegrityViolationException) { /* same chunk cached concurrently */ }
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
        val seen = linkedMapOf<String, MutableList<Stated>>()
        var calls = 0
        var truncated: Boolean
        do {
            val result = try {
                llmService.parseCatalogChunk(text, knownClasses, seen.keys.toList())
            } catch (e: LlmException) {
                // A failed continuation must not throw away what the earlier calls extracted:
                // keep it and flag the chunk as incomplete. The first call, and fatal errors, still fail the chunk.
                if (calls == 0 || isFatal(e)) throw e
                return ChunkOutcome(products, calls + 1, stillTruncated = true)
            }
            calls++
            // A maker prints one type designation beside several ratings, and each of them is a product.
            val fresh = result.products.filter { p ->
                val entry = stated(p, p.attributes)
                val same = seen.getOrPut(identity(p)) { mutableListOf() }
                same.all(entry::differsFrom).also { if (it) same += entry }
            }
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

    private fun stated(p: ParsedProduct, specs: Map<String, Any>) = Stated(p.attributes["item_no"]?.toString(), p.mpn, p.name, specs, p.price, p.currency)

    /** The stored product [p] is an entry of. [said]: what this document has said about stored products so far. */
    private fun findExisting(p: ParsedProduct, specs: Map<String, Any>, supplierId: Long, said: MutableMap<Long, Stated>): Product? {
        val entry = stated(p, specs)
        return finder.find(supplierId, entry, said)?.also { said[it.id] = entry }
    }

    /** The class and the specs of an extracted product, in the catalog's own names and units. */
    private fun understand(p: ParsedProduct, all: List<ParsedProduct>, supplierId: Long): Triple<ProductClass, Float?, Map<String, Any>> {
        val (productClass, confidence) = resolveOrCreateClass(supplierId, p.className, all.filter { it.className == p.className })
        val specs = schemaService?.canonicalize(productClass.id, p.attributes) ?: p.attributes
        return Triple(productClass, confidence, unitService.normalizeAttributes(specs, attrDefRepo.findByProductClassId(productClass.id)))
    }

    private fun saveProducts(
        parsed: List<ParsedProduct>, supplier: Supplier, source: String,
        seenIds: MutableSet<Long>, said: MutableMap<Long, Stated>, touchedClassIds: MutableSet<Long> = mutableSetOf(),
        createdIds: MutableSet<Long> = mutableSetOf()
    ): List<Long> =
        parsed.map { p ->
            val (productClass, classConfidence, normalizedAttrs) = understand(p, parsed, supplier.id)
            touchedClassIds += productClass.id
            val attrsJson = mapper.writeValueAsString(normalizedAttrs)

            val existing = findExisting(p, normalizedAttrs, supplier.id, said)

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
                said[saved.id] = stated(p, normalizedAttrs)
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
        val definition = try {
            llmService.defineClass(className, products.take(5).map { it.name + " " + it.attributes.toString() })
        } catch (e: Exception) {
            // The products are read and paid for. The sync after the import defines a class from what they state.
            if (isFatal(e)) throw e
            logger.warn("The class '{}' is created without definitions: {}", className, e.message)
            ClassDefinition(className, emptyList())
        }
        // The model may answer with the name of a class there is, which is not what it was asked about.
        val name = definition.className.takeIf { productClassRepo.findByNameIgnoreCase(it) == null } ?: className
        val productClass = productClassRepo.save(ProductClass(name = name, autoCreated = true))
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

    companion object {
        const val WAITING = "WAITING"
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val MAX_CALLS_PER_CHUNK = 8
        /** Fewer chunks than this are not worth the wait. */
        private const val MIN_BATCH = 4
        private val WORDS = mapOf(CatalogDiff.Change.NEW to "new product(s)", CatalogDiff.Change.FIELD_CHANGED to "changed value(s)",
            CatalogDiff.Change.DISAPPEARED to "product(s) no longer listed", CatalogDiff.Change.CONFLICT_WITH_VERIFIED to "conflict(s) with checked values")
        private val FATAL_LLM_ERROR = Regex("""LLM API error (400|401|403)\b""")
    }
}
