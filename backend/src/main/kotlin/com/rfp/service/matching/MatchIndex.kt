package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.OrderedSpecScales
import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.ValueNormalizer
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID

/** A value as it is compared: a number when it is one, a rank for a lettered scale, and always its text. */
data class IndexValue(val num: Double?, val numHi: Double?, val txt: String) {
    companion object {
        fun of(name: String, value: Any?): IndexValue? {
            val text = value?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            OrderedSpecScales.rank(name, text)?.let { return IndexValue(it, null, normalize(text)) }
            RANGE.matchEntire(ValueNormalizer.latinDigits(text))?.let { m ->
                val (low, high) = m.groupValues[1].toDouble() to m.groupValues[2].toDouble()
                if (low < high) return IndexValue(low, high, normalize(text))
            }
            val number = (if (value is Boolean) null else SpecNumbers.parse(ValueNormalizer.latinDigits(text)))?.takeIf { it.isFinite() }
            // 115, "115" and 115.0 are one value however each catalog page was read.
            return IndexValue(number, null, if (number != null && number % 1.0 == 0.0 && number < 1e15) number.toLong().toString() else normalize(text))
        }

        fun normalize(text: String): String = ValueNormalizer.latinDigits(text).lowercase().replace(Regex("\\s+"), " ").trim()

        private val RANGE = Regex("""(\d+(?:\.\d+)?)\s*[-–]\s*(\d+(?:\.\d+)?)""")
    }
}

/**
 * Keeps `product_index` in step with the catalog. Every reader refreshes the products it is about to search, and a
 * product is rebuilt when a hash of what it was built from no longer matches. Nothing that writes a product has to
 * remember to call this, so an import, a review or a manual change in the database are all picked up.
 */
@Service
open class MatchIndex(private val jdbc: JdbcTemplate) {
    private val mapper = ObjectMapper()
    private val log = LoggerFactory.getLogger(javaClass)

    /** Refreshes the products of [classIds], or every product when it is null. Returns how many were rebuilt. */
    open fun refresh(tenantId: UUID, supplierIds: Collection<Long>, classIds: Collection<Long>?): Int {
        if (supplierIds.isEmpty() || classIds?.isEmpty() == true) return 0
        val stale = jdbc.queryForList(
            """SELECT p.id FROM product p LEFT JOIN product_index i ON i.product_id = p.id
               WHERE p.tenant_id = ? AND p.supplier_id = ANY (?) ${if (classIds != null) "AND p.class_id = ANY (?)" else ""}
                 AND i.source_hash IS DISTINCT FROM $HASH""",
            Long::class.java, *listOfNotNull(tenantId, supplierIds.toTypedArray(), classIds?.toTypedArray()).toTypedArray(),
        )
        stale.chunked(BATCH).forEach(::rebuild)
        if (stale.isNotEmpty()) log.info("Rebuilt the match index of {} product(s)", stale.size)
        return stale.size
    }

    /** What was compared, by product and attribute. */
    open fun values(productIds: Collection<Long>): Map<Long, Map<String, String>> {
        if (productIds.isEmpty()) return emptyMap()
        val out = mutableMapOf<Long, MutableMap<String, String>>()
        jdbc.query("SELECT product_id, name, txt FROM product_index_value WHERE product_id = ANY (?)",
            { rs -> out.getOrPut(rs.getLong(1)) { mutableMapOf() }[rs.getString(2)] = rs.getString(3) }, productIds.toTypedArray())
        return out
    }

    private data class Source(val id: Long, val tenant: UUID, val name: String, val mpn: String?, val className: String?, val attributes: JsonNode, val hash: String)

    private fun rebuild(ids: List<Long>) {
        val key = ids.toTypedArray()
        val products = jdbc.query(
            "SELECT p.id, p.tenant_id, p.name, p.mpn, p.attributes::text AS attributes, c.name AS class_name, $HASH AS hash FROM product p LEFT JOIN product_class c ON c.id = p.class_id WHERE p.id = ANY (?)",
            { rs, _ -> Source(rs.getLong("id"), rs.getObject("tenant_id", UUID::class.java), rs.getString("name"), rs.getString("mpn"), rs.getString("class_name"), mapper.readTree(rs.getString("attributes")), rs.getString("hash")) },
            key,
        )
        val published = mutableMapOf<Long, MutableMap<String, IndexValue>>()
        jdbc.query(
            """SELECT a.product_id, d.name, COALESCE(a.value_canonical, a.value_num) AS num, a.value_num_hi, a.value_text, a.value_bool
               FROM product_attribute a JOIN attribute_def d ON d.id = a.attr_def_id WHERE a.product_id = ANY (?)""",
            { rs ->
                val name = rs.getString("name")
                val high = rs.getObject("value_num_hi")?.toString()?.toDoubleOrNull()
                val value = IndexValue.of(name, rs.getObject("num") ?: rs.getString("value_text") ?: rs.getObject("value_bool"))
                if (value != null) published.getOrPut(rs.getLong("product_id")) { mutableMapOf() }[name] = if (high != null && value.num != null) value.copy(numHi = high) else value
            },
            key,
        )

        jdbc.update("DELETE FROM product_index WHERE product_id = ANY (?)", key)
        val values = mutableListOf<Array<Any?>>()
        jdbc.batchUpdate("INSERT INTO product_index (product_id, tenant_id, source_hash, brand, search_text, family_key) VALUES (?,?,?,?,?,?)", products.map { p ->
            val own = p.attributes.properties().filter { it.value.isValueNode }.associate { it.key to it.value }
            val merged = own.mapNotNull { (name, node) -> IndexValue.of(name, if (node.isBoolean) node.asBoolean() else node.asText())?.let { name to it } }.toMap() + published[p.id].orEmpty()
            merged.forEach { (name, v) -> values += arrayOf(p.id, name, v.num, v.numHi, v.txt) }
            val brand = merged["brand"]?.txt
            val specs = merged.filterKeys { it !in NOT_SEARCHED }.map { (name, v) -> "${name.replace('_', ' ')} ${v.txt}" }
            arrayOf(p.id, p.tenant, p.hash, brand, listOfNotNull(p.className, brand, p.mpn, p.name).plus(specs).joinToString(" | ").take(MAX_TEXT), family(brand, p.name, p.mpn))
        })
        jdbc.batchUpdate("INSERT INTO product_index_value (product_id, name, num, num_hi, txt) VALUES (?,?,?,?,?)", values)
    }

    companion object {
        /** Bump the number when the way values are read changes, so that every product is rebuilt. */
        private const val HASH = """md5('1' || p.name || coalesce(p.mpn, '') || coalesce(p.class_id, 0) || p.attributes::text ||
            coalesce((SELECT max(x.updated_at)::text || count(*) FROM product_attribute x WHERE x.product_id = p.id), ''))"""
        private const val BATCH = 500
        private const val MAX_TEXT = 4_000
        private val NOT_SEARCHED = setOf("description", "manualLink", "brand", "mpn")

        /** Same make and name, and part numbers that differ only in their ending: "C25B3TM250" and "C25B3TM200". */
        internal fun family(brand: String?, name: String, mpn: String?): String? {
            val number = mpn?.trim()?.lowercase()?.takeIf { it.length >= 5 } ?: return null
            return "${brand.orEmpty()}|${IndexValue.normalize(name)}|${number.take((number.length * 2 + 2) / 3)}"
        }
    }
}
