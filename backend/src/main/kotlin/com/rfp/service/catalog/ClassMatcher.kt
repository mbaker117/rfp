package com.rfp.service.catalog

import com.rfp.domain.ClassAlias
import com.rfp.domain.ClassEmbedding
import com.rfp.domain.ProductClass
import com.rfp.repository.ClassAliasRepository
import com.rfp.repository.ClassEmbeddingRepository
import com.rfp.repository.ProductClassRepository
import com.rfp.repository.ProductRepository
import com.rfp.service.LlmService
import com.rfp.service.embedding.EmbeddingClient
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.Instant

/**
 * Runs [ClassResolver] against the stored classes when an import names a class the catalog does not have (§4.2 A5).
 *
 * Without it every new spelling becomes a class of its own, and products in "Motor, AC" are never compared with
 * those in "AC Motor". With it the name is first looked up among known aliases, then compared with the centroid of
 * each class, then put to a model as a choice from a list. When none of those is sure, the answer is null and the
 * import creates the class, as it always did.
 *
 * Only active when an embedding server is configured. The word-overlap ranking that otherwise stands in is not good
 * enough to act on by itself: "DC Motor" shares its only long word with "AC Motor".
 */
@Service
open class ClassMatcher(
    private val embeddings: EmbeddingClient,
    private val embeddingRepo: ClassEmbeddingRepository,
    private val aliasRepo: ClassAliasRepository,
    private val classRepo: ProductClassRepository,
    private val productRepo: ProductRepository,
    private val llmService: LlmService,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Match(val productClass: ProductClass, val confidence: Float, val method: ClassResolver.Method)

    /**
     * The aliases an import for [supplierId] may rely on: a person's, and those learned from this supplier's own
     * catalogs. A decision based on one supplier's file never speaks for another's, since the file is untrusted. A
     * person's alias comes last here so that it wins over a machine's for the same name.
     */
    private fun aliasesFor(supplierId: Long): Map<String, ClassAlias> = aliasRepo.findAll()
        .filter { it.source == ClassAlias.Source.HUMAN || it.supplierId == supplierId }
        .sortedBy { it.source == ClassAlias.Source.HUMAN }
        .associateBy { it.alias }

    /**
     * The existing class that [className] is another name for, or null when it is a class of its own.
     *
     * @param sampleProducts names of products filed under it, which say more about a class than its name does
     */
    open fun match(supplierId: Long, className: String, sampleProducts: List<String>, attributeNames: Collection<String> = emptyList()): Match? {
        val classes = classRepo.findAll()
        if (classes.isEmpty()) return null
        val byId = classes.associateBy { it.id }
        aliasesFor(supplierId)[ClassResolver.normalize(className)]?.let { alias ->
            byId[alias.classId]?.let { return Match(it, alias.confidence, ClassResolver.Method.ALIAS) }
        }
        if (!embeddings.configured) return null

        val ranking = try {
            rank(classes, className, sampleProducts)
        } catch (e: Exception) {
            // An optional service. Without it the import still finishes; it may create a class it should have reused.
            log.warn("Class '{}' could not be compared with the existing ones: {}", className, e.message)
            return null
        }
        val resolution = ClassResolver(
            classes = classes.map { ClassResolver.ClassCandidate(it.id, it.name) },
            similarity = { ranking },
            selector = { name, attributes, candidates ->
                runCatching { llmService.selectClass(describe(name, sampleProducts), attributes, candidates.map { it.name }) }
                    .onFailure { log.warn("No model could choose a class for '{}': {}", name, it.message) }
                    .getOrNull()?.let { candidates.getOrNull(it)?.id }
            },
        ).resolve(className, attributeNames)

        val chosen = resolution.classId?.let { byId[it] } ?: return null
        remember(supplierId, className, chosen, resolution)
        log.info("Class '{}' is filed under '{}' ({}, {})", className, chosen.name, resolution.method, resolution.confidence)
        return Match(chosen, resolution.confidence, resolution.method)
    }

    /**
     * The class a person's alias in [text] names, when all such aliases agree. A machine's aliases are not used: each
     * was learned from one supplier's file and holds for that supplier's catalog only.
     */
    open fun confirmedClass(text: String): Long? {
        val line = " ${ClassResolver.normalize(text)} "
        return aliasRepo.findAll().filter { it.source == ClassAlias.Source.HUMAN && " ${it.alias} " in line }.map { it.classId }.distinct().singleOrNull()
    }

    /** The classes nearest in meaning to [text], best first; empty without an embedding server. */
    open fun nearest(text: String): List<Long> = if (!embeddings.configured) emptyList() else try {
        rank(classRepo.findAll(), text, emptyList()).take(NEAREST).map { it.classId }
    } catch (e: Exception) {
        log.warn("A tender line could not be compared with the classes: {}", e.message)
        emptyList()
    }

    private fun describe(name: String, samples: List<String>) =
        if (samples.isEmpty()) name else "$name, e.g. ${samples.take(QUERY_SAMPLES).joinToString("; ")}"

    private fun rank(classes: List<ProductClass>, className: String, samples: List<String>): List<ClassResolver.ClassScore> {
        val centroids = centroids(classes)
        val query = EmbeddingClient.mean(embeddings.embed(listOf(className) + samples.take(QUERY_SAMPLES)))
        return centroids.map { (id, centroid) -> ClassResolver.ClassScore(id, similarity(query, centroid)) }
            .sortedByDescending { it.score }
    }

    /** Every class's centroid under the server's current model, embedding only the classes whose texts changed. */
    private fun centroids(classes: List<ProductClass>): Map<Long, Array<Float>> {
        val model = embeddings.model()
        val stored = embeddingRepo.findByModel(model).associateBy { it.classId }
        val samples = productRepo.sampleNamesByClass(classes.map { it.id }, CENTROID_SAMPLES)
            .groupBy({ (it[0] as Number).toLong() }, { it[1] as String })
        val texts = classes.associate { it.id to listOf(it.name) + samples[it.id].orEmpty() }
        val outdated = texts.filter { (id, list) -> stored[id]?.contentHash != hash(list) }

        val fresh = mutableMapOf<Long, ClassEmbedding>()
        if (outdated.isNotEmpty()) {
            val vectors = embeddings.embed(outdated.values.flatten()).iterator()
            outdated.forEach { (id, list) ->
                val centroid = EmbeddingClient.mean(list.map { vectors.next() }).toTypedArray()
                fresh[id] = stored[id]?.also { it.centroid = centroid; it.contentHash = hash(list); it.updatedAt = Instant.now() }
                    ?: ClassEmbedding(classId = id, model = model, centroid = centroid, contentHash = hash(list))
            }
            try {
                embeddingRepo.saveAll(fresh.values)
            } catch (_: DataIntegrityViolationException) { /* another import stored the same centroids; ours are as good */ }
        }
        return classes.mapNotNull { c -> (fresh[c.id] ?: stored[c.id])?.let { c.id to it.centroid } }.toMap()
    }

    private fun remember(supplierId: Long, className: String, chosen: ProductClass, resolution: ClassResolver.Resolution) {
        val source = when (resolution.method) {
            ClassResolver.Method.EMBEDDING -> ClassAlias.Source.EMBEDDING
            ClassResolver.Method.SELECTED -> ClassAlias.Source.SELECTED
            ClassResolver.Method.LEXICAL -> ClassAlias.Source.LEXICAL
            ClassResolver.Method.ALIAS, ClassResolver.Method.UNRESOLVED -> return
        }
        try {
            aliasRepo.save(ClassAlias(alias = ClassResolver.normalize(className), classId = chosen.id, supplierId = supplierId, source = source, confidence = resolution.confidence))
        } catch (_: DataIntegrityViolationException) { /* resolved at the same moment by another import */ }
    }

    private fun similarity(a: FloatArray, b: Array<Float>): Double {
        require(a.size == b.size) { "vectors of ${a.size} and ${b.size} dimensions cannot be compared" }
        var sum = 0.0
        for (i in a.indices) sum += a[i] * b[i]
        return sum
    }

    private fun hash(texts: List<String>): String =
        MessageDigest.getInstance("SHA-256").digest(texts.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        /** Product names averaged into a centroid beside the class's own name. */
        const val CENTROID_SAMPLES = 4
        const val QUERY_SAMPLES = 3
        const val NEAREST = 10
    }
}
