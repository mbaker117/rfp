package com.rfp.service.matching

import com.rfp.service.catalog.ValueNormalizer
import com.rfp.service.embedding.EmbeddingClient
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID

/** Products in order, and how far the first one's words are ahead: 1 with nothing behind it, 0 for a tie. */
data class Ranking(val order: List<Candidate>, val margin: Double)

/**
 * M2 of §6.3: orders products by how well they fit the line's words. Exact tokens and part-number similarity form
 * one ranking, meaning (vectors, when an embedding server is configured) the other, and reciprocal rank fusion joins
 * them, because the two scores have no common scale.
 *
 * It only orders. Whether a product may be offered was settled by the filter before this runs.
 */
@Service
open class ProductRetriever(
    private val jdbc: JdbcTemplate,
    private val embeddings: EmbeddingClient,
    /** New vectors per line. The catalog fills in over several tenders instead of holding up one for an hour. */
    @Value("\${rfp.matching.embed-per-line:64}") private val embedPerLine: Int = 64,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val trigrams: Boolean by lazy {
        jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm')", Boolean::class.java) ?: false
    }

    /** [candidates] best first, at most [limit], one per product family. [first]: products a rule puts ahead, in order. [excess]: how much more than asked each is; less comes first. */
    open fun order(tenantId: UUID, text: String, candidates: List<Candidate>, first: List<Long> = emptyList(), limit: Int = TOP, excess: Map<Long, Int> = emptyMap()): Ranking {
        if (candidates.size < 2) return Ranking(candidates, 1.0)
        val byId = candidates.associateBy { it.productId }
        val words = lexical(text, tenantId, "p.id = ANY (?)", listOf(byId.keys.toTypedArray()), byId.size)
        val lexical = words.map { it.first }
        // Meaning is compared for the best lexical hits first, then for whatever else there is room for.
        val dense = dense(tenantId, text, (lexical + (byId.keys - lexical.toSet()).sorted()).take(DENSE_POOL))
        val scores = fuse(listOf(lexical, dense))
        val strength = words.toMap()
        val ordered = byId.keys.sortedWith(compareBy<Long> { first.indexOf(it).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
            // A model the line names comes before one of a closer size.
            .thenByDescending { (strength[it] ?: 0.0) >= NAMED }.thenBy { excess[it] ?: 0 }.thenByDescending { scores[it] ?: 0.0 }.thenBy { it })
        val families = families(ordered)
        val kept = ordered.distinctBy { families[it] ?: it }.take(limit)
        // Taken from the words themselves: fused scores only say who came first, never by how much.
        val (leader, second) = (strength[kept[0]] ?: 0.0) to (kept.getOrNull(1)?.let { strength[it] ?: 0.0 } ?: 0.0)
        val margin = if (kept.size < 2) 1.0 else if (leader <= 0.0) 0.0 else (1 - second / leader).coerceIn(0.0, 1.0)
        return Ranking(kept.map(byId::getValue), margin)
    }

    /** The products of [supplierIds] whose words fit best, whatever their class: for a line nobody could classify. */
    open fun search(tenantId: UUID, supplierIds: Collection<Long>, text: String, limit: Int = TOP): List<Long> =
        lexical(text, tenantId, "p.supplier_id = ANY (?) AND ${HardFilter.OFFERED}", listOf(supplierIds.toTypedArray()), limit).map { it.first }

    private fun lexical(text: String, tenantId: UUID, where: String, whereArgs: List<Any>, limit: Int): List<Pair<Long, Double>> {
        val tokens = TOKEN.findAll(ValueNormalizer.latinDigits(text).lowercase()).map { it.value.trim('.', '-', '/') }.filter { it.isNotEmpty() }.distinct().take(MAX_TOKENS).toList()
        if (tokens.isEmpty()) return emptyList()
        // Every token is quoted, so nothing in a tender is read as a search operator.
        val query = tokens.joinToString(" | ") { "'" + it.replace("'", "''").replace("\\", "") + "'" }
        val codes = if (trigrams) tokens.filter { t -> t.length >= MIN_CODE && t.any(Char::isDigit) } else emptyList()
        // "NSX100F" in a product's name is as telling as its part number; "100a" and "25ka" are only values.
        val models = tokens.filter { it.length >= MIN_CODE && it.first().isLetter() && it.any(Char::isDigit) }
        // A near-exact part number, or a model by name, outweighs any number of common words.
        val signs = codes.map { "similarity(coalesce(lower(p.mpn), ''), ?)" } + models.map { "(CASE WHEN to_tsvector('simple', p.name) @@ plainto_tsquery('simple', ?) THEN 1 ELSE 0 END)" }
        val code = if (signs.isEmpty()) "0" else "greatest(${signs.joinToString()})"
        val codeArgs = codes + models
        val sql = """SELECT id, (CASE WHEN code >= $CODE_MATCH THEN $NAMED + code ELSE 0 END) + words AS strength FROM (
              SELECT p.id, ts_rank_cd(i.tsv, q, 1) AS words, $code AS code
              FROM product p JOIN product_index i ON i.product_id = p.id, to_tsquery('simple', ?) q
              WHERE p.tenant_id = ? AND $where AND (i.tsv @@ q${if (signs.isEmpty()) "" else " OR $code >= $CODE_MATCH"})
            ) hits ORDER BY strength DESC, id LIMIT ?"""
        val args = codeArgs + query + tenantId + whereArgs + codeArgs + limit
        return jdbc.query(sql, { rs, _ -> rs.getLong(1) to rs.getDouble(2) }, *args.toTypedArray())
    }

    private fun dense(tenantId: UUID, text: String, ids: List<Long>): List<Long> {
        if (!embeddings.configured || ids.isEmpty()) return emptyList()
        return try {
            val model = embeddings.model()
            val missing = jdbc.query(
                """SELECT i.product_id, i.search_text, i.source_hash FROM product_index i
                   LEFT JOIN product_embedding e ON e.product_id = i.product_id AND e.model = ?
                   WHERE i.product_id = ANY (?) AND e.source_hash IS DISTINCT FROM i.source_hash""",
                { rs, _ -> Triple(rs.getLong(1), rs.getString(2), rs.getString(3)) }, model, ids.toTypedArray(),
            ).sortedBy { ids.indexOf(it.first) }.take(embedPerLine)
            val vectors = embeddings.embed(listOf(text) + missing.map { it.second })
            jdbc.batchUpdate(
                """INSERT INTO product_embedding (product_id, tenant_id, model, source_hash, vec) VALUES (?,?,?,?,?)
                   ON CONFLICT (product_id, model) DO UPDATE SET source_hash = EXCLUDED.source_hash, vec = EXCLUDED.vec""",
                missing.mapIndexed { i, (id, _, hash) -> arrayOf<Any>(id, tenantId, model, hash, vectors[i + 1].toTypedArray()) },
            )
            val query = vectors.first()
            jdbc.query(
                "SELECT e.product_id, e.vec FROM product_embedding e JOIN product_index i ON i.product_id = e.product_id AND i.source_hash = e.source_hash WHERE e.model = ? AND e.product_id = ANY (?)",
                { rs, _ -> rs.getLong(1) to (rs.getArray(2).array as Array<*>).let { v -> query.indices.sumOf { (query[it] * (v[it] as Number).toFloat()).toDouble() } } },
                model, ids.toTypedArray(),
            ).sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first }).map { it.first }
        } catch (e: java.io.IOException) {
            // An optional signal: without it the words alone decide the order.
            log.warn("Ranking by words only: {}", e.message)
            emptyList()
        }
    }

    private fun families(ids: Collection<Long>): Map<Long, String> = jdbc.query(
        "SELECT product_id, family_key FROM product_index WHERE product_id = ANY (?) AND family_key IS NOT NULL",
        { rs, _ -> rs.getLong(1) to rs.getString(2) }, ids.toTypedArray(),
    ).toMap()

    companion object {
        const val TOP = 50
        private const val DENSE_POOL = 200
        private const val MAX_TOKENS = 60
        private const val MIN_CODE = 5
        private const val CODE_MATCH = 0.6
        private const val NAMED = 10
        private val TOKEN = Regex("""[\p{L}\p{N}][\p{L}\p{N}./-]*""")

        /** Reciprocal rank fusion, k = 60 (§6.3). */
        internal fun fuse(rankings: List<List<Long>>, k: Int = 60): Map<Long, Double> {
            val scores = mutableMapOf<Long, Double>()
            rankings.forEach { ranking -> ranking.forEachIndexed { i, id -> scores.merge(id, 1.0 / (k + i + 1), Double::plus) } }
            return scores
        }
    }
}
