package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.*
import com.rfp.domain.CatalogDiff.Change
import com.rfp.domain.CatalogDiff.Resolution
import com.rfp.repository.*
import com.rfp.service.AttributeSchemaService
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

/** One product of a new edition, read and normalised. [existing] is the live product it is an edition of. */
data class EditionProduct(
    val existing: Product?, val productClass: ProductClass, val classConfidence: Float?, val name: String, val mpn: String?,
    val attributes: Map<String, Any>, val price: BigDecimal?, val currency: String, val pages: IntRange?,
) {
    internal val stated: Stated get() = Stated(attributes["item_no"]?.toString(), mpn, name, attributes, price, currency)
}

/**
 * A new edition of a catalog the system already has (§4.3): it is compared with the live one and every difference
 * waits for a person. Until then nothing about a product changes, so a bad file or a bad reading costs a review and
 * not a catalog.
 *
 * A decision about one difference is a person's statement about the value and is stored as such. Accepting a whole
 * group says only that the new edition is right, so those values stay the machine's reading, and nothing a person or a
 * better source stated is touched that way.
 */
@Service
open class CatalogRefreshService(
    private val suppliers: SupplierRepository,
    private val ingests: CatalogIngestRepository,
    private val products: ProductRepository,
    private val classes: ProductClassRepository,
    private val defs: AttributeDefRepository,
    private val attributes: ProductAttributeRepository,
    private val prices: ProductPriceRepository,
    private val history: ProductPriceHistoryRepository,
    private val stagedRepo: StagedProductRepository,
    private val diffs: CatalogDiffRepository,
    private val schema: AttributeSchemaService? = null,
    private val anchors: CatalogAnchorService? = null,
    private val store: DocumentStore? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }
    private val finder = ProductFinder(products) { id -> prices.findById(id).orElse(null)?.let { p -> p.price?.let { it to p.currency } } }

    enum class Group { ALL, NEW, PRICES, MISSING }

    /** [known]: differences a person has already turned down for the same value. [current]: nothing is left to decide.
     * [unsourced]: products this edition confirms as they are, whose values nobody could trace so far. */
    data class Staged(val counts: Map<Change, Int>, val known: Int, val current: Boolean, val unsourced: Set<Long> = emptySet())

    /** [left]: differences of the group that only a decision about each one can settle. [toAnchor]: products whose values need a source. */
    data class Bulk(val applied: Int, val left: Int, val toAnchor: Set<Long>)

    /** The first import fills the catalog; from then on an upload is a new edition. */
    open fun stages(supplier: Supplier): Boolean = supplier.catalogAsOf != null && products.existsBySupplierId(supplier.id)

    // ---- comparing ----

    /** @param complete the whole document was read; only then can a product that is not in it be called missing */
    @Transactional
    open fun stage(ingest: CatalogIngest, edition: List<EditionProduct>, complete: Boolean): Staged {
        val supplierId = ingest.supplier.id
        suppliers.lock(supplierId)
        // A catalog may list a product twice; the later entry stands, as it does in a first import. Another rating of the same type is another product.
        val live = linkedMapOf<Long, EditionProduct>()
        val fresh = mutableListOf<EditionProduct>()
        edition.forEach { e -> if (e.existing != null) live[e.existing.id] = e else e.stated.let { s -> fresh.indexOfFirst { it.stated.key == s.key && !s.differsFrom(it.stated) } }.let { if (it < 0) fresh += e else fresh[it] = e } }
        supersede(supplierId, live.keys, fresh.map { it.stated.key }.toSet(), complete)

        val refused = diffs.findStaged(supplierId, Resolution.REJECTED)
        val refusedValues = refused.filter { it.field != null }.map { Triple(it.productId, it.field, it.newValue) }.toSet()
        val refusedNew = stagedRepo.findAllById(refused.filter { it.change == Change.NEW }.mapNotNull { it.stagedId }).map(::statedBy).groupBy { it.key }

        var known = 0
        val unsourced = mutableSetOf<Long>()
        val found = mutableListOf<CatalogDiff>()
        live.entries.chunked(BATCH).forEach { batch ->
            val ids = batch.map { it.key }
            val current = products.findAllById(ids).associateBy { it.id }
            val rows = attributes.findByProductIdIn(ids).groupBy { it.productId }
            val names = defs.findAllById(rows.values.flatten().map { it.attrDefId }.distinct()).associate { it.id to it.name }
            val price = prices.findAllById(ids).associateBy { it.productId }
            batch.forEach { (id, e) ->
                val product = current[id] ?: return@forEach
                val (old, new) = differences(product, e, rows[id].orEmpty().mapNotNull { r -> names[r.attrDefId]?.let { it to r } }.toMap(), price[id])
                    .partition { Triple(id, it.field, it.newValue) in refusedValues }
                known += old.size
                // The file states the same values, so it is a source for them.
                if (old.isEmpty() && new.isEmpty() && rows[id].orEmpty().let { r -> r.isEmpty() || r.any { !it.anchored } }) unsourced += id
                if (new.isNotEmpty()) { val row = save(ingest, e); found += new.map { it.copy(ingestId = ingest.id, stagedId = row.id) } }
            }
        }
        fresh.forEach { e ->
            // Turned down once is turned down, whatever it costs by now.
            if (refusedNew[e.stated.key].orEmpty().any { !e.stated.copy(price = null).differsFrom(it) }) known++
            else found += CatalogDiff(ingestId = ingest.id, change = Change.NEW, newValue = e.name, newProvenance = READ, staged = true, stagedId = save(ingest, e).id)
        }
        if (complete && edition.isNotEmpty()) {
            // A product the crawler found was never in this document, so its absence says nothing.
            found += products.findBySupplierId(supplierId).filter { it.id !in live && !it.isStale && it.lifecycle == ACTIVE && it.canonicalSourceUrl == null }
                .map { CatalogDiff(ingestId = ingest.id, productId = it.id, change = Change.DISAPPEARED, oldValue = ACTIVE, newValue = OBSOLETE, staged = true) }
        }
        diffs.saveAll(found)
        diffs.flush()
        return Staged(found.groupingBy { it.change }.eachCount(), known, current = complete && diffs.findStaged(supplierId, Resolution.PENDING).isEmpty(), unsourced)
    }

    /** What an older edition still asks is asked again by this one, for every product this one covers. */
    private fun supersede(supplierId: Long, live: Set<Long>, fresh: Set<String>, complete: Boolean) {
        val waiting = diffs.findStaged(supplierId, Resolution.PENDING)
        val keys = stagedRepo.findAllById(waiting.filter { it.productId == null }.mapNotNull { it.stagedId }).associate { it.id to statedBy(it).key }
        diffs.deleteAllInBatch(waiting.filter { complete || it.productId in live || keys[it.stagedId] in fresh })
    }

    private fun differences(product: Product, e: EditionProduct, rows: Map<String, ProductAttribute>, price: ProductPrice?): List<CatalogDiff> {
        val source = if (product.source == "scrape") Provenance.SCRAPE.name else READ
        fun diff(field: String, old: String?, new: String?, from: String? = source, change: Change = Change.FIELD_CHANGED) =
            CatalogDiff(productId = product.id, change = change, field = field, oldValue = old, newValue = new, oldProvenance = from.takeIf { old != null }, newProvenance = READ, staged = true)

        val own = read(product.attributes)
        val units = defs.findByProductClassId(e.productClass.id).associate { it.name to it.canonicalUnit }
        val specs = (own.keys + e.attributes.keys).mapNotNull { name ->
            val row = rows[name]
            val old = row?.let(AttributeValues::of) ?: own[name]
            val new = e.attributes[name]
            when {
                AttributeValues.same(old, new) -> null
                // A document that is silent does not contradict anybody who spoke.
                new == null && row != null && row.provenance.outranks(Provenance.LLM_PARSE) -> null
                else -> diff(name, old?.let { AttributeValues.print(it, units[name]) }, new?.let { AttributeValues.print(it, units[name]) }, row?.provenance?.name ?: source,
                    if (row?.provenance == Provenance.HUMAN) Change.CONFLICT_WITH_VERIFIED else Change.FIELD_CHANGED)
            }
        }
        val newPrice = e.price?.let(::money)
        return listOfNotNull(
            diff(LISTED, "no longer listed", "listed").takeIf { product.isStale || product.lifecycle == OBSOLETE },
            diff(CLASS, product.productClass?.let { classes.findById(it.id).orElse(null)?.name }, e.productClass.name).takeIf { product.productClass?.id != e.productClass.id },
            diff(NAME, product.name, e.name).takeIf { squeeze(product.name) != squeeze(e.name) },
            e.mpn?.takeIf { it.isNotBlank() && !it.trim().equals(product.mpn?.trim(), ignoreCase = true) }?.let { diff(MPN, product.mpn, it) },
            newPrice?.takeIf { price?.price == null || price.price.compareTo(it) != 0 || price.currency != e.currency }
                ?.let { diff(PRICE, price?.price?.let { p -> "${plain(p)} ${price.currency}" }, "${plain(it)} ${e.currency}") },
        ) + specs
    }

    private fun save(ingest: CatalogIngest, e: EditionProduct) = stagedRepo.save(StagedProduct(
        ingestId = ingest.id, productId = e.existing?.id, classId = e.productClass.id, classConfidence = e.classConfidence, name = e.name, mpn = e.mpn,
        attributes = mapper.writeValueAsString(e.attributes), price = e.price?.let(::money), currency = e.currency, pageFrom = e.pages?.first, pageTo = e.pages?.last,
    ))

    // ---- deciding ----

    @Transactional
    open fun accept(diffId: Long, reviewer: UUID): CatalogDiff = decide(diffId) { diff, ingest -> resolved(diff, Resolution.ACCEPTED, reviewer, apply(diff, ingest, reviewer)) }

    /** Keeps what the catalog says, as a person's statement: otherwise the same question returns with every edition. */
    @Transactional
    open fun reject(diffId: Long, reviewer: UUID): CatalogDiff = decide(diffId) { diff, _ ->
        if (diff.productId != null && isSpec(diff.field)) keep(diff.productId, diff.field!!, reviewer)
        resolved(diff, Resolution.REJECTED, reviewer)
    }

    @Transactional
    open fun fix(diffId: Long, text: String, reviewer: UUID): CatalogDiff = decide(diffId) { diff, ingest ->
        require(diff.productId != null && diff.field != null && diff.field != CLASS && diff.field != LISTED) { "There is no value to type for this difference; accept it or keep what the catalog says" }
        resolved(diff.copy(newValue = text, newProvenance = Provenance.HUMAN.name), Resolution.ACCEPTED, reviewer, apply(diff, ingest, reviewer, text.trim()))
    }

    /** Accepts a whole [group] of an edition. Conflicts with a person or a better source are left for one-by-one decisions. */
    @Transactional
    open fun acceptAll(ingestId: Long, group: Group, reviewer: UUID): Bulk {
        val ingest = locked(ingestId)
        val chosen = pending(ingestId).filter {
            when (group) { Group.ALL -> true; Group.NEW -> it.change == Change.NEW; Group.PRICES -> it.field == PRICE; Group.MISSING -> it.change == Change.DISAPPEARED }
        }.sortedBy { it.field != CLASS }    // the class decides which definitions the other values fall under
        var left = 0
        val toAnchor = mutableSetOf<Long>()
        chosen.forEach { diff ->
            if (diff.change == Change.CONFLICT_WITH_VERIFIED || protectedNow(diff)) { left++; return@forEach }
            val productId = apply(diff, ingest, null)
            resolved(diff, Resolution.ACCEPTED, reviewer, productId)
            if (diff.change == Change.NEW || isSpec(diff.field)) toAnchor += productId
        }
        settle(ingest.supplier.id)
        log.info("Edition {}: {} difference(s) accepted together by {}, {} left", ingestId, chosen.size - left, reviewer, left)
        return Bulk(chosen.size - left, left, toAnchor)
    }

    /** The products are still sold although this document does not list them. */
    @Transactional
    open fun keepMissing(ingestId: Long, reviewer: UUID): Bulk {
        val ingest = locked(ingestId)
        val missing = pending(ingestId).filter { it.change == Change.DISAPPEARED }
        missing.forEach { resolved(it, Resolution.REJECTED, reviewer) }
        settle(ingest.supplier.id)
        return Bulk(missing.size, 0, emptySet())
    }

    /** The file was the wrong one. What was already accepted stays; nothing is recorded as confirmed. */
    @Transactional
    open fun discard(ingestId: Long): Int {
        val ingest = locked(ingestId)
        val waiting = pending(ingestId)
        diffs.deleteAllInBatch(waiting)
        ingests.save(ingest.copy(complete = false, stepLog = "${ingest.stepLog.orEmpty().trimEnd()}\nDiscarded by an administrator: ${waiting.size} difference(s) were not applied"))
        return waiting.size
    }

    /** Somebody checked with the supplier and there is no newer edition. */
    @Transactional
    open fun stillCurrent(supplierId: Long): Supplier {
        val supplier = suppliers.lock(supplierId) ?: throw IllegalArgumentException("No supplier $supplierId")
        check(diffs.findStaged(supplierId, Resolution.PENDING).isEmpty()) { "Differences from a newer edition are waiting; decide those first" }
        return suppliers.save(supplier.copy(catalogAsOf = Instant.now()))
    }

    @Transactional
    open fun refreshEvery(supplierId: Long, days: Int): Supplier {
        require(days in 1..3650) { "Choose between 1 and 3650 days" }
        val supplier = suppliers.lock(supplierId) ?: throw IllegalArgumentException("No supplier $supplierId")
        return suppliers.save(supplier.copy(refreshDays = days))
    }

    private fun decide(diffId: Long, action: (CatalogDiff, CatalogIngest) -> CatalogDiff): CatalogDiff {
        val diff = diffs.findById(diffId).orElseThrow { IllegalArgumentException("No diff $diffId") }
        val ingest = locked(diff.ingestId!!)
        // Asked of the database: a colleague may have decided it while this waited for the lock.
        require(diffs.existsByIdAndResolution(diffId, Resolution.PENDING)) { "Diff $diffId is already resolved; resolving it twice would hide who decided what" }
        return action(diff, ingest).also { settle(ingest.supplier.id) }
    }

    /** One decision at a time per supplier, so that two people cannot both add the same new product. */
    private fun locked(ingestId: Long): CatalogIngest {
        val ingest = ingests.findById(ingestId).orElseThrow { IllegalArgumentException("No import $ingestId") }
        suppliers.lock(ingest.supplier.id)
        return ingest
    }

    private fun pending(ingestId: Long) = diffs.findByIngestIdAndStagedTrueAndResolution(ingestId, Resolution.PENDING)

    private fun resolved(diff: CatalogDiff, resolution: Resolution, reviewer: UUID, productId: Long? = diff.productId) =
        diffs.save(diff.copy(resolution = resolution, resolvedBy = reviewer, resolvedAt = Instant.now(), productId = productId))

    /** With nothing left to decide, the live catalog is what the newest whole edition says. */
    private fun settle(supplierId: Long) {
        diffs.flush()
        if (diffs.findStaged(supplierId, Resolution.PENDING).isNotEmpty()) return
        val asOf = ingests.findBySupplierId(supplierId).filter { it.staged && it.complete && it.status == "DONE" }.mapNotNull { it.startedAt }.maxOrNull() ?: return
        val supplier = suppliers.findById(supplierId).orElseThrow()
        if (supplier.catalogAsOf == null || supplier.catalogAsOf < asOf) suppliers.save(supplier.copy(catalogAsOf = asOf))
    }

    // ---- applying ----

    /** Writes one difference to the live catalog and returns its product. [reviewer] is null when a group was accepted. */
    private fun apply(diff: CatalogDiff, ingest: CatalogIngest, reviewer: UUID?, typed: String? = null): Long {
        val edition = diff.stagedId?.let { stagedRepo.findById(it).orElseThrow() }
        if (diff.change == Change.NEW) return create(ingest, edition!!)
        val product = products.findById(diff.productId!!).orElseThrow { IllegalStateException("The product no longer exists") }
        fun save(p: Product) = products.save(p.copy(updatedAt = Instant.now()))
        when {
            diff.change == Change.DISAPPEARED -> save(product.copy(lifecycle = OBSOLETE))
            diff.field == LISTED -> save(product.copy(isStale = false, lifecycle = if (product.lifecycle == OBSOLETE) ACTIVE else product.lifecycle))
            diff.field == CLASS -> save(product.copy(productClass = classes.findById(edition!!.classId ?: throw IllegalStateException("The class no longer exists")).orElseThrow(), classConfidence = if (reviewer != null) 1f else edition.classConfidence))
            diff.field == NAME -> save(product.copy(name = typed ?: edition!!.name))
            diff.field == MPN -> save(product.copy(mpn = typed ?: edition!!.mpn))
            diff.field == PRICE -> {
                val number = if (typed == null) edition!!.price!! else money(requireNotNull(AttributeValues.typed(typed.removeSuffix(edition!!.currency.orEmpty()), null, false) as? BigDecimal) { "'$typed' is not a price" })
                price(product, number, edition.currency ?: "JOD")
            }
            else -> spec(product, diff.field!!, edition!!, ingest, reviewer, typed)
        }
        return product.id
    }

    private fun create(ingest: CatalogIngest, e: StagedProduct): Long {
        // Somebody may have added it meanwhile; a second one would split its offers.
        finder.find(ingest.supplier.id, statedBy(e), changed = false)?.let { return it.id }
        val product = products.save(Product(supplier = ingest.supplier, productClass = e.classId?.let { classes.findById(it).orElse(null) }, name = e.name, mpn = e.mpn,
            attributes = e.attributes, classConfidence = e.classConfidence, source = "upload"))
        e.price?.let { price(product, it, e.currency ?: "JOD") }
        return product.id
    }

    private fun price(product: Product, price: BigDecimal, currency: String) {
        val old = prices.findById(product.id).orElse(null)
        if (old?.price != null) history.save(ProductPriceHistory(product = product, price = old.price, currency = old.currency))
        prices.save(ProductPrice(productId = product.id, price = price, currency = currency))
    }

    private fun spec(product: Product, name: String, edition: StagedProduct, ingest: CatalogIngest, reviewer: UUID?, typed: String?) {
        val row = rowOf(product.id, name)
        val def = row?.second ?: product.productClass?.let { c -> defs.findByProductClassId(c.id).firstOrNull { it.name == name } }
        val value = if (typed != null) AttributeValues.typed(typed, def?.canonicalUnit, def?.datatype == "bool" || row?.first?.valueBool != null) else read(edition.attributes)[name]
        val own = read(product.attributes).toMutableMap()
        if (value == null) own.remove(name) else own[name] = value
        products.save(product.copy(attributes = mapper.writeValueAsString(own), updatedAt = Instant.now()))
        if (value == null) { row?.let { attributes.delete(it.first) }; return }
        // Without a definition the value has no row yet; the next schema sync may add one.
        val new = def?.let { AttributeValues.row(product.id, it, value, if (reviewer != null) Provenance.HUMAN else Provenance.LLM_PARSE, if (reviewer != null) 1f else ON_PAGE) } ?: return
        val page = edition.pageFrom?.takeIf { it == edition.pageTo }
        attributes.save(new.copy(
            id = row?.first?.id ?: 0, createdAt = row?.first?.createdAt ?: Instant.now(), verifiedBy = reviewer, verifiedAt = reviewer?.let { Instant.now() },
            // The old anchor shows the old value. A person who typed something else is the only source of it.
            sourceDocumentId = ingest.documentId.takeIf { typed == null }, sourceAnchor = page?.takeIf { typed == null }?.let { """{"page":$it}""" },
        ))
    }

    private fun keep(productId: Long, name: String, reviewer: UUID) {
        val product = products.findById(productId).orElse(null) ?: return
        val row = rowOf(productId, name)?.first
            ?: read(product.attributes)[name]?.let { v -> product.productClass?.let { c -> defs.findByProductClassId(c.id).firstOrNull { it.name == name } }?.let { AttributeValues.row(productId, it, v, Provenance.LLM_PARSE, 1f) } }
            ?: return
        attributes.save(row.copy(provenance = Provenance.HUMAN, confidence = 1f, verifiedBy = reviewer, verifiedAt = Instant.now(), updatedAt = Instant.now()))
    }

    /** Asked again when a group is accepted: somebody may have checked the value since the edition was compared. */
    private fun protectedNow(diff: CatalogDiff): Boolean =
        diff.productId != null && isSpec(diff.field) && rowOf(diff.productId, diff.field!!)?.first?.provenance?.outranks(Provenance.LLM_PARSE) == true

    private fun rowOf(productId: Long, name: String): Pair<ProductAttribute, AttributeDef>? {
        val rows = attributes.findByProductId(productId)
        val named = defs.findAllById(rows.map { it.attrDefId }).filter { it.name == name }.associateBy { it.id }
        return rows.filter { it.attrDefId in named }.maxByOrNull { it.updatedAt }?.let { it to named.getValue(it.attrDefId) }
    }

    /**
     * What an import does after saving products: definitions for new specs, and the place in the file each value was
     * read from. It can take minutes, so nobody waits for it. No review items come of it; the values were just accepted.
     */
    @Async("taskExecutor")
    open fun anchor(ingestId: Long, productIds: Set<Long>) {
        if (productIds.isEmpty()) return
        try {
            schema?.syncClasses(products.findAllById(productIds).mapNotNull { it.productClass?.id }.distinct(), imported = productIds)
            val documentId = ingests.findById(ingestId).orElse(null)?.documentId ?: return
            val bytes = store?.bytesOf(documentId) ?: return
            val source = CatalogAnchorService.Source(bytes, documentId, ingestId)
            val pages = stagedPages(ingestId, productIds)
            if (pages.isNotEmpty()) anchors?.publish(source, pages, quiet = true)
            else if (!bytes.isPdf()) anchors?.publishSheet(source, productIds, quiet = true)
        } catch (e: Exception) {
            log.warn("Source anchors for edition {} were not written: {}", ingestId, e.message)
        }
    }

    private fun stagedPages(ingestId: Long, productIds: Set<Long>): Map<Long, IntRange> {
        val rows = stagedRepo.findByIngestId(ingestId).associateBy { it.id }
        return diffs.findByIngestId(ingestId).filter { it.productId in productIds }
            .mapNotNull { d -> rows[d.stagedId]?.let { r -> if (r.pageFrom != null && r.pageTo != null) d.productId!! to r.pageFrom..r.pageTo else null } }.toMap()
    }

    private fun ByteArray.isPdf() = size > 4 && String(this, 0, 4, Charsets.ISO_8859_1) == "%PDF"

    private fun statedBy(s: StagedProduct) = read(s.attributes).let { Stated(it["item_no"]?.toString(), s.mpn, s.name, it, s.price, s.currency) }
    private fun read(json: String): Map<String, Any> = mapper.readValue<Map<String, Any?>>(json).mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
    private fun squeeze(s: String) = s.trim().replace(Regex("\\s+"), " ")
    private fun plain(n: BigDecimal) = n.stripTrailingZeros().toPlainString()
    /** As the price table stores it; more digits would differ from it for ever. */
    private fun money(n: BigDecimal) = n.setScale(3, RoundingMode.HALF_UP)

    companion object {
        /** Differences that are about the product and not one of its specs. No spec name has a dot. */
        const val NAME = "product.name"
        const val MPN = "product.mpn"
        const val CLASS = "product.class"
        const val PRICE = "product.price"
        const val LISTED = "product.listed"
        fun isSpec(field: String?) = field != null && !field.startsWith("product.")

        private const val ACTIVE = "active"
        private const val OBSOLETE = "obsolete"
        private const val ON_PAGE = 0.6f
        private const val BATCH = 500
        private val READ = Provenance.LLM_PARSE.name
    }
}
