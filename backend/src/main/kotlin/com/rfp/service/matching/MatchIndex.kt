package com.rfp.service.matching

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.OrderedSpecScales
import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.Make
import com.rfp.service.catalog.ValueNormalizer
import com.rfp.service.tender.Grounding
import com.rfp.service.tender.LineValidator
import com.rfp.service.tender.Units
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * A value as it is compared: a number when it is one, a rank for a lettered scale, and always its text. [key] is the text
 * without what only spelling changes, and decides whether two texts are the same.
 */
data class IndexValue(val num: Double?, val numHi: Double?, val txt: String, val key: String = spelling(txt)) {
    companion object {
        fun of(name: String, value: Any?): IndexValue? {
            val text = value?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            OrderedSpecScales.rank(name, text)?.let { return IndexValue(it, null, normalize(text)) }
            RANGE.matchEntire(ValueNormalizer.latinDigits(text))?.let { m ->
                val (low, high) = m.groupValues[1].toDouble() to m.groupValues[2].toDouble()
                if (low < high) return IndexValue(low, high, normalize(text))
            }
            val number = (if (value is Boolean) null else SpecNumbers.parse(ValueNormalizer.latinDigits(text)) ?: hundredths(name, ValueNormalizer.latinDigits(text)))?.takeIf { it.isFinite() }
            // 115, "115" and 115.0 are one value however each catalog page was read.
            if (number != null) return IndexValue(horsepower(name, number), null, if (number % 1.0 == 0.0 && number < 1e15) number.toLong().toString() else normalize(text))
            // "Three phase" of output_phase, "24VAC" of coil_voltage_v: the text stays as printed, the number is read from it.
            val own = withoutOwnName(name, normalize(text))
            return IndexValue(if (value is Boolean) null else (SpecNumbers.parse(own) ?: Grounding.numberWord(own) ?: measured(name, own))?.let { horsepower(name, it) }, null, normalize(text), key(name, own))
        }

        /** [text] as a number of the unit the property's name says, when it is one number and such a unit. */
        private fun measured(name: String, text: String): Double? {
            val unit = Units.ofProperty(name) ?: return null
            val (number, printed) = MEASURE.matchEntire(text)?.destructured ?: return null
            val plain = if (Units.dimension(unit) == "voltage") printed.replace(CURRENT_SUFFIX, "").trim() else printed
            return SpecNumbers.parse(number)?.takeIf { it.isFinite() }?.let { Units.convert(it, plain, unit) }
        }

        /**
         * Small motors are sold in thirds, sixths and so on, which catalogs print as 0.33, 0.333 or 0.3333. All of them are 1/3.
         * Only for horsepower: 0.33 µF is a value of its own.
         */
        private fun horsepower(name: String, number: Double): Double =
            if (name.lowercase().split('_').none { it == "hp" || it == "horsepower" }) number
            else HORSEPOWER.firstOrNull { SpecNumbers.isRounded(number, it) } ?: number

        /**
         * Small fuses are sized in hundredths ("15/100 A"), which is not a fraction in its lowest terms. Whole tens are left
         * alone, because "30/100 A" can be two currents.
         */
        private fun hundredths(name: String, text: String): Double? {
            if (name.lowercase().split('_').none { it == "amps" || it == "amp" }) return null
            val (part, whole) = HUNDREDTHS.matchEntire(text.lowercase())?.destructured ?: return null
            return if (part.toInt() % 10 == 0) null else part.toDouble() / whole.toDouble()
        }

        /** "H Series" of `belt_series` is H, and "3-phase" of `output_phase` is 3. */
        private fun withoutOwnName(name: String, text: String): String {
            val words = text.replace(COUNTED, "$1 $2").split(' ')
            val said = name.lowercase().split('_').filter { it.length > 2 }.toSet()
            return words.dropWhile { it in said }.dropLastWhile { it in said }.joinToString(" ").ifEmpty { text }
        }

        private fun key(name: String, text: String): String {
            // Two ratings have no order: a motor for 60/50 Hz is one for 50/60 Hz.
            DUAL.matchEntire(text)?.let { m ->
                val (a, b, unit) = m.destructured
                val said = Units.ofProperty(name)
                if (a.toDouble() > 0 && b.toDouble() > 0 && (unit.isEmpty() || said != null && Units.dimension(unit) == Units.dimension(said) && !CURRENT_SUFFIX.containsMatchIn(unit)))
                    return listOf(a, b).sortedBy { it.toDouble() }.joinToString("/")
            }
            return spelling(text)
        }

        /**
         * [text] without the spaces and hyphens a writer may leave out. One between two figures stays, because "1-1/2" is
         * not "11/2", and so does one between single letters, which can be a range.
         */
        internal fun spelling(text: String): String = text.replace(OPTIONAL, "")

        /** AC or DC, when [text] says exactly one of them. */
        internal fun current(text: String): String? = CURRENT.findAll(text.lowercase()).map { if (it.groupValues[1].first() in "aم" && it.groupValues[1] != "مستمر") "ac" else "dc" }.toSet().singleOrNull()

        fun normalize(text: String): String = ValueNormalizer.latinDigits(text).lowercase().replace(Regex("\\s+"), " ").trim()

        private val HORSEPOWER = listOf(1.0 / 3, 2.0 / 3, 1.0 / 6, 1.0 / 7, 1.0 / 9, 1.0 / 12, 1.0 / 15)
        private val HUNDREDTHS = Regex("""(\d{1,2})\s*[/⁄]\s*(100|200)(?:\s*a(?:mps?)?)?""")
        private val MEASURE = Regex("""(-?\d[\d./⁄ -]*?)\s*([^\d\s./-].*)""")
        private val COUNTED = Regex("""^(\d+)-(\p{L}{3,})$""")
        private val DUAL = Regex("""(\d+(?:\.\d+)?)\s*/\s*(\d+(?:\.\d+)?)\s*(\D*)""")
        private val CURRENT_SUFFIX = Regex("""\s*(?:ac|dc|a\.c\.?|d\.c\.?)$""")
        private val CURRENT = Regex("""(?<!\p{L})(?:v|volts?)?\s*(ac|dc|a\.c\.?|d\.c\.?|متردد|متناوب|مستمر)(?!\p{L})""")
        private val OPTIONAL = Regex("""(?<=\p{L}{2})[\s‐‑-]+(?=[\p{L}\d])|(?<=\p{L})[\s‐‑-]+(?=\p{L}{2}|\d)|(?<=\d)[\s‐‑-]+(?=\p{L})""")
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

    /**
     * How far past what was asked each of [ids] is, for requirements that any larger or smaller value meets: 0 is just right,
     * and every step is about a fifth more. All of them comply, and a 7.5 hp motor is still a better answer to 5 hp than a 100 hp one.
     */
    open fun excess(ids: Collection<Long>, requirements: List<Requirement>): Map<Long, Int> {
        val asked = requirements.filter { it.op in PASSED && (it.value.num ?: 0.0) > 0 }.associateBy { it.name }
        if (asked.isEmpty() || ids.size < 2) return emptyMap()
        val far = mutableMapOf<Long, Double>()
        jdbc.query("SELECT product_id, name, num, num_hi FROM product_index_value WHERE product_id = ANY (?) AND name = ANY (?) AND num > 0", { rs ->
            val want = asked.getValue(rs.getString(2)).value.num!!
            // A product adjustable over a range can be set to what was asked.
            val got = want.coerceIn(rs.getDouble(3), maxOf(rs.getDouble(3), rs.getDouble(4)))
            far.merge(rs.getLong(1), Math.abs(Math.log(got / want)), Double::plus)
        }, ids.toTypedArray(), asked.keys.toTypedArray())
        return far.mapValues { (_, f) -> if (f < 0.005) 0 else Math.ceil(f / 0.2).toInt() }
    }

    /**
     * Classes whose products state a code the line asks for, when no product of the classes searched states it anywhere: a
     * starter of size M-0 was not found among switches because it is not a switch. The one stating it most comes first.
     */
    open fun classesStating(scope: Scope, requirements: List<Requirement>): List<Long> {
        val codes = requirements.map { it.value }.filter(::isCode).map { it.key }.distinct()
        if (codes.isEmpty() || scope.supplierIds.isEmpty()) return emptyList()
        val found = jdbc.query("""SELECT v.match_key, p.class_id, count(DISTINCT p.id) FROM product_index_value v JOIN product p ON p.id = v.product_id
            WHERE p.tenant_id = ? AND p.supplier_id = ANY (?) AND ${HardFilter.OFFERED} AND p.class_id IS NOT NULL AND v.match_key = ANY (?) GROUP BY 1, 2""",
            { rs, _ -> Triple(rs.getString(1), rs.getLong(2), rs.getLong(3)) }, scope.tenantId, scope.supplierIds.toTypedArray(), codes.toTypedArray())
        return found.groupBy { it.first }.values.filter { rows -> rows.none { it.second in scope.classIds } }.flatten()
            .groupBy({ it.second }, { it.third }).entries.sortedWith(compareByDescending<Map.Entry<Long, List<Long>>> { it.value.sum() }.thenBy { it.key }).take(OTHER_CLASSES).map { it.key }
    }

    /**
     * What the products of [classId] call the properties of [asked] that they do not state under that name: the same name but
     * for a word that adds nothing, or the only property that holds the code asked for. Nothing is guessed from two.
     */
    open fun namesIn(classId: Long, asked: Map<String, Any?>): Map<String, String> {
        val used = jdbc.queryForList("SELECT DISTINCT v.name FROM product_index_value v JOIN product p ON p.id = v.product_id WHERE p.class_id = ?", String::class.java, classId)
        val free = used - asked.keys
        return asked.filterKeys { it !in used && it != Requirement.BRAND && it != "mpn" }.mapNotNull { (name, stated) ->
            val same = free.filter { LineValidator.words(it) == LineValidator.words(name) }.singleOrNull()
                ?: IndexValue.of(name, stated)?.takeIf(::isCode)?.let { code ->
                    jdbc.queryForList("SELECT DISTINCT v.name FROM product_index_value v JOIN product p ON p.id = v.product_id WHERE p.class_id = ? AND v.match_key = ?", String::class.java, classId, code.key).singleOrNull()?.takeIf { it in free }
                }
            same?.let { name to it }
            // Two properties of the line under one name would hide one of them.
        }.groupBy { it.second }.values.mapNotNull { it.singleOrNull() }.toMap()
    }

    /** The names the classes use today for properties of [asked] that were once called otherwise: a line keeps the names of the day it was read. */
    open fun renamed(classIds: Collection<Long>, asked: Set<String>): Map<String, String> {
        if (classIds.isEmpty() || asked.isEmpty()) return emptyMap()
        return jdbc.query("SELECT alias, canonical_name FROM attribute_alias WHERE class_id = ANY (?) AND alias = ANY (?) ORDER BY id DESC",
            { rs, _ -> rs.getString(1) to rs.getString(2) }, classIds.toTypedArray(), asked.toTypedArray()).toMap()
    }

    /**
     * The yes-or-no properties of [asked] that products of [classId] do not have but state in other words, with those words:
     * `time_delay` is `fuse_action: time-delay` where exactly one property has that value.
     */
    open fun wordsIn(classId: Long, asked: Map<String, Any?>): Map<String, Pair<String, String>> =
        asked.filterValues { it == true }.keys.mapNotNull { name ->
            val rows = jdbc.query("""SELECT v.name, v.txt FROM product_index_value v JOIN product p ON p.id = v.product_id
                WHERE p.class_id = ? AND (v.name = ? OR regexp_replace(v.match_key, '[^a-z0-9]', '', 'g') = ?) GROUP BY 1, 2 ORDER BY count(*) DESC, 1, 2""",
                { rs, _ -> rs.getString(1) to rs.getString(2) }, classId, name, name.lowercase().filter { it.isLetterOrDigit() })
            rows.takeIf { found -> found.none { it.first == name } && found.map { it.first }.distinct().size == 1 }?.first()?.takeIf { it.first !in asked }?.let { name to it }
        }.toMap()

    /** A size or series such as M-0 or 324T, which says more about what a thing is than a number or a word does. */
    private fun isCode(value: IndexValue): Boolean =
        value.num == null && value.txt.length in 2..20 && value.txt.none(Char::isWhitespace) && value.txt.any(Char::isLetter) && value.txt.any(Char::isDigit)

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
            val merged = (own.mapNotNull { (name, node) -> IndexValue.of(name, if (node.isBoolean) node.asBoolean() else node.asText())?.let { name to it } }.toMap() + published[p.id].orEmpty()).let { it + StandIn.powers(it) }
                // Products stored before imports knew the difference.
                .let { if (Make.isSeries(it[Requirement.BRAND]?.txt, p.mpn, p.name)) it - Requirement.BRAND else it }
            merged.forEach { (name, v) -> values += 
                (if (v.num == null) VoltageRatings.of(name, v.txt) else null).let { r -> arrayOf(p.id, name, v.num, v.numHi, v.txt, v.key, r?.ac?.toTypedArray(), r?.dc?.toTypedArray()) } }
            val brand = merged["brand"]?.txt
            val specs = merged.filterKeys { it !in NOT_SEARCHED }.map { (name, v) -> "${name.replace('_', ' ')} ${v.txt}" }
            arrayOf(p.id, p.tenant, p.hash, brand, listOfNotNull(p.className, brand, p.mpn, p.name).plus(specs).joinToString(" | ").take(MAX_TEXT), family(brand, p.name, p.mpn))
        })
        jdbc.batchUpdate("INSERT INTO product_index_value (product_id, name, num, num_hi, txt, match_key, volts_ac, volts_dc) VALUES (?,?,?,?,?,?,?,?)", values)
    }

    companion object {
        /** Bump the number when the way values are read changes, so that every product is rebuilt. */
        private const val HASH = """md5('9' || p.name || coalesce(p.mpn, '') || coalesce(p.class_id, 0) || p.attributes::text ||
            coalesce((SELECT max(x.updated_at)::text || count(*) FROM product_attribute x WHERE x.product_id = p.id), ''))"""
        private const val BATCH = 500
        private val PASSED = setOf("gte", "lte", "gt", "lt")
        private const val MAX_TEXT = 4_000
        private const val OTHER_CLASSES = 5
        private val NOT_SEARCHED = setOf("description", "manualLink", "brand", "mpn")

        /** Same make and name, and part numbers that differ only in their ending: "C25B3TM250" and "C25B3TM200". */
        internal fun family(brand: String?, name: String, mpn: String?): String? {
            val number = mpn?.trim()?.lowercase()?.takeIf { it.length >= 5 } ?: return null
            return "${brand.orEmpty()}|${IndexValue.normalize(name)}|${number.take((number.length * 2 + 2) / 3)}"
        }
    }
}
