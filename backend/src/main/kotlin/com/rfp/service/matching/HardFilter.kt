package com.rfp.service.matching

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID

/** How a product answers one requirement. */
enum class Answer { COMPLIANT, DEVIATION, UNVERIFIABLE }

/** A product in scope and its answer to every requirement, in the order they were asked. */
data class Candidate(val productId: Long, val answers: List<Answer>, val relaxations: List<String> = emptyList()) {
    val compliant: Int get() = answers.count { it == Answer.COMPLIANT }
    val eligible: Boolean get() = answers.all { it == Answer.COMPLIANT }
}

/** Where to look: the suppliers chosen for the tender and the classes the line was scoped to. */
data class Scope(
    val tenantId: UUID,
    val supplierIds: Collection<Long>,
    val classIds: Collection<Long>,
    /** Set when no class is known: the products found by text, whatever their class. */
    val productIds: Collection<Long>? = null,
)

/**
 * M1 of §6.2: the line's requirements compiled into one SQL statement over the match index. Postgres does the
 * comparing, in canonical units, so this statement is the only definition of what satisfies a requirement.
 *
 * It returns every product in scope with its answers instead of only those that pass. The relaxation ladder needs to
 * know what the others fail, and a missing value (UNVERIFIABLE) must never look like a wrong one (rule 5).
 */
@Service
open class HardFilter(private val jdbc: JdbcTemplate) {

    open fun pool(scope: Scope, requirements: List<Requirement>): List<Candidate> {
        if (scope.supplierIds.isEmpty() || (scope.productIds ?: scope.classIds).isEmpty()) return emptyList()
        return select(requirements, "p.tenant_id = ? AND p.supplier_id = ANY (?) AND ${if (scope.productIds != null) "p.id" else "p.class_id"} = ANY (?) AND $OFFERED",
            listOf(scope.tenantId, scope.supplierIds.toTypedArray(), (scope.productIds ?: scope.classIds).toTypedArray()))
    }

    /** The same answers for products already chosen, whether or not they are still on offer. */
    open fun answers(tenantId: UUID, productIds: Collection<Long>, requirements: List<Requirement>): List<Candidate> =
        if (productIds.isEmpty()) emptyList() else select(requirements, "p.tenant_id = ? AND p.id = ANY (?)", listOf(tenantId, productIds.toTypedArray()))

    private fun select(requirements: List<Requirement>, where: String, whereArgs: List<Any>): List<Candidate> {
        val selectArgs = mutableListOf<Any>()
        val answers = requirements.mapIndexed { i, r -> "${answer("v$i", r, selectArgs)} AS a$i" }
        val joins = requirements.indices.joinToString("\n") { "LEFT JOIN product_index_value v$it ON v$it.product_id = p.id AND v$it.name = ?" }
        val sql = """SELECT p.id${answers.joinToString("") { ", $it" }}
            FROM product p JOIN product_index i ON i.product_id = p.id
            $joins
            WHERE $where
            ORDER BY p.id"""
        val args = selectArgs + requirements.map { it.name } + whereArgs
        return jdbc.query(sql, { rs, _ ->
            Candidate(rs.getLong(1), requirements.indices.map { ANSWERS.getValue(rs.getString(it + 2)) })
        }, *args.toTypedArray())
    }

    /** Whether any product these suppliers offer is of make [brand], in whatever class. */
    open fun carries(scope: Scope, brand: String): Boolean = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM product p JOIN product_index i ON i.product_id = p.id WHERE p.tenant_id = ? AND p.supplier_id = ANY (?) AND $OFFERED AND ($SAME_MAKE OR i.brand IS NULL AND $OWN_MAKE))",
        Boolean::class.java, scope.tenantId, scope.supplierIds.toTypedArray(), brand, brand, brand, brand, brand, brand,
    ) ?: false

    /** Values are always parameters; only the shape of the comparison is text, and it comes from this function. */
    private fun answer(v: String, r: Requirement, args: MutableList<Any>): String {
        fun case(unknown: String, satisfied: String, vararg values: Any): String {
            args.addAll(values)
            return "CASE WHEN $unknown THEN 'U' WHEN $satisfied THEN 'C' ELSE 'D' END"
        }
        if (r.op == Requirement.BRAND) {
            repeat(6) { args += r.value.txt }
            return "CASE WHEN i.brand IS NULL THEN CASE WHEN $OWN_MAKE THEN 'C' ELSE 'U' END WHEN $SAME_MAKE THEN 'C' ELSE 'D' END"
        }
        if (r.op == "superset") return case("$v.txt IS NULL",
            "string_to_array(regexp_replace($v.txt, '\\s*[,;&]\\s*', ';', 'g'), ';') @> string_to_array(?, ';')", r.value.txt.replace(Regex("""\s*[,;&]\s*"""), ";"))
        val num = r.value.num
        // "Bolt-Down; DIN Rail" can be mounted either way.
        r.kind?.let { return kind(v, r.value.key, it, args) }
        if (num == null) return case("$v.txt IS NULL",
            "$v.match_key = ? OR ? = ANY (regexp_split_to_array($v.match_key, '\\s*;\\s*'))", r.value.key, r.value.key)
        // Unit conversion leaves rounding behind: 4 in is 101.6 mm however many decimals either side kept, and 4.1 kW is sold as 5.5 HP.
        val slack = maxOf(Math.abs(num) * when (r.op) { Requirement.NEAR -> NEARBY; Requirement.FITS -> ROUNDING; else -> if (StandIn.isPower(r.name)) ROUNDING else TOLERANCE }, 1e-9)
        // A product that gives only the speed of its field answers by that. First, because the arguments follow the text.
        val field = r.fieldSpeed?.let {
            args.addAll(listOf(num * SLOWEST, num * SLOWER, it))
            "CASE WHEN $v.txt IS NULL THEN coalesce((SELECT CASE WHEN f.num IS NULL THEN 'U' WHEN ${SLIPS.format("f.num")} THEN 'C' ELSE 'D' END FROM product_index_value f WHERE f.product_id = p.id AND f.name = ?), 'U')"
        }
        val several = severalVoltages(v, r, num, slack, args)
        val unknown = "$v.num IS NULL"
        // 24 V DC is not 24 V AC. A product that states neither is taken at its number.
        val current = r.otherCurrent?.let { " AND ($v.txt ~ '$it$') IS NOT TRUE" }.orEmpty()
        fun number(unknown: String, satisfied: String, vararg values: Any) = case(unknown, satisfied, *values).replaceFirst("CASE ", "CASE $several")
        val own = when (r.op) {
            Requirement.SLIP -> number(unknown, SLIPS.format("$v.num"), num * SLOWEST, num * SLOWER)
            // Equal is equal; any other number may be better or worse, and calling it wrong would claim to know.
            Requirement.UNDEFINED -> number("$unknown OR abs($v.num - ?) > ?", "TRUE$current", num, slack)
            "gte" -> number(unknown, "coalesce($v.num_hi, $v.num) >= ?$current", num - slack)
            "gt" -> number(unknown, "coalesce($v.num_hi, $v.num) > ?$current", num + slack)
            "lte" -> number(unknown, "$v.num <= ?$current", num + slack)
            "lt" -> number(unknown, "$v.num < ?$current", num - slack)
            // An adjustable product answers a single value inside its range; a fixed one cannot answer a range.
            // "00" has no number, and is still known not to be 0.
            else -> number("$unknown AND ($v.txt ~ '^00+$') IS NOT TRUE", "$v.num <= ? AND coalesce($v.num_hi, $v.num) >= ?$current", num + slack, (r.value.numHi ?: num) - slack)
        }
        return if (field == null) own else "$field ELSE $own END"
    }

    /**
     * A product that names its kind more fully than the line does, "Male Plain" for male. It is confirmed only when the class
     * shows that the rest is a property of its own, by combining it with another kind ("Female Plain"). Otherwise nobody can
     * tell: "Copper Clad Aluminium" is not copper, and saying it is wrong would hide a right "Double Sealed Contact Seal".
     */
    private fun kind(v: String, key: String, asked: String, args: MutableList<Any>): String {
        fun plain(text: String) = "regexp_replace($text, '[[:space:]‐‑-]+', ' ', 'g')"
        val rest = "substr(${plain("$v.txt")}, ${asked.length + 1})"
        args.addAll(listOf(key, key, "^$asked [a-z ]+$", CHANGES_KIND, "^$asked "))
        return """CASE WHEN $v.txt IS NULL THEN 'U'
            WHEN $v.match_key = ? OR ? = ANY (regexp_split_to_array($v.match_key, '\s*;\s*')) THEN 'C'
            WHEN ${plain("$v.txt")} !~ ? THEN 'D'
            WHEN $rest !~ ? AND EXISTS (
                SELECT 1 FROM product_index_value w JOIN product q ON q.id = w.product_id CROSS JOIN LATERAL (SELECT ${plain("w.txt")} AS txt) o
                WHERE q.class_id = p.class_id AND w.name = $v.name AND length(o.txt) > length($rest) AND right(o.txt, length($rest)) = $rest AND o.txt !~ ?
                AND cardinality(string_to_array(left(o.txt, length(o.txt) - length($rest)), ' ')) = ${asked.count { it == ' ' } + 1}) THEN 'C'
            ELSE 'U' END"""
    }

    /**
     * The branches for a product that states several voltages: one of them has to answer, of the kind the tender asks for.
     * When it does not say which, AC is meant, and a voltage the product has only as DC can be neither confirmed nor denied.
     */
    private fun severalVoltages(v: String, r: Requirement, num: Double, slack: Double, args: MutableList<Any>): String {
        val (test, bound) = when (r.op) {
            "eq", Requirement.UNDEFINED -> "abs(x - ?) <= $slack" to num
            "gte" -> "x >= ?" to num - slack
            "gt" -> "x > ?" to num + slack
            else -> return ""
        }
        fun any(list: String): String { args += bound; return "EXISTS (SELECT 1 FROM unnest($list) x WHERE $test)" }
        val several = "$v.num IS NULL AND $v.volts_ac IS NOT NULL"
        val right = any(when (r.current) { "ac" -> "$v.volts_ac"; "dc" -> "$v.volts_dc"; else -> "CASE WHEN cardinality($v.volts_ac) > 0 THEN $v.volts_ac ELSE $v.volts_dc END" })
        val unsure = if (r.op == Requirement.UNDEFINED) "TRUE" else if (r.current == null) any("$v.volts_dc") else "FALSE"
        return "WHEN $several AND $right THEN 'C' WHEN $several AND $unsure THEN 'U' WHEN $several THEN 'D' "
    }

    companion object {
        /** Sellable null means nobody has confirmed it, which stays matchable (build plan, *T0 origin and sellable*). */
        const val OFFERED = "NOT p.is_stale AND p.lifecycle = 'active' AND p.sellable IS DISTINCT FROM FALSE"
        /** "Schneider" and "Schneider Electric" are one make; "ABB" and "ABBA" are not. */
        private const val SAME_MAKE = "(i.brand = ? OR starts_with(i.brand, ? || ' ') OR starts_with(?, i.brand || ' '))"
        /**
         * A maker's own list does not repeat its name on every product, so a product that states no make is of the make asked for
         * when its supplier has that name. It never tells that it is of another: a dealer's list may just leave the make out.
         */
        private const val OWN_MAKE = "EXISTS (SELECT 1 FROM supplier s CROSS JOIN LATERAL (SELECT lower(btrim(regexp_replace(s.name, '\\s+', ' ', 'g'))) AS name) n WHERE s.id = p.supplier_id AND (n.name = ? OR starts_with(n.name, ? || ' ') OR starts_with(?, n.name || ' ')))"
        private const val TOLERANCE = 1e-4
        /** 1-1/8 in printed as 28.6 mm. The next size of anything is further away. */
        private const val ROUNDING = 0.002
        /**
         * A tender often gives the speed of the field (1,800), and the motor's plate the speed under load (1,725). In a real
         * catalog that is up to a twentieth; at one mains frequency the next standard speed is several times further away.
         * The common ratios of a speed reducer lie at least 15% apart.
         */
        private const val NEARBY = 0.05
        /** A loaded motor turns at more than nine tenths of its field's speed. 900 rpm under a field of 1,000 is left out: it is the field of another motor. */
        private const val SLIPS = "%1\$s >= ? AND %1\$s < ?"
        private const val SLOWEST = 0.998
        private const val SLOWER = 1 / 0.9
        /** Words that make a longer name another thing, a second one, or only something like the first. */
        private const val CHANGES_KIND = "\\m(and|or|on|except|not|without|start|run|kit|cable|holder|bracket|cover|adapter|set|spare|ready|compatible|clad|plated|coated|lined|look|style|effect|like|imitation|free|less|replacement|retrofit|equivalent)\\M"
        private val ANSWERS = mapOf("C" to Answer.COMPLIANT, "D" to Answer.DEVIATION, "U" to Answer.UNVERIFIABLE)
    }
}

/**
 * The relaxation ladder of §6.2, climbed only when no product answers everything. The order is fixed: set aside as few
 * requirements as possible, and prefer a product that does not state a value over one that states a wrong one. Each
 * requirement set aside is written on the candidate, and a fixed one never is.
 */
object RelaxationLadder {
    fun climb(pool: List<Candidate>, requirements: List<Requirement>): List<Candidate> {
        val eligible = pool.filter { it.eligible }
        if (eligible.isNotEmpty()) return eligible
        val possible = pool.filter { c -> c.answers.withIndex().none { (i, a) -> a != Answer.COMPLIANT && requirements[i].fixed } }
            // Setting nearly everything aside finds a product, not an answer.
            .filter { it.compliant * 100 >= requirements.size * MIN_COMPLIANT_PCT }
        val rung = possible.minOfOrNull(::cost) ?: return emptyList()
        return possible.filter { cost(it) == rung }.map { c ->
            c.copy(relaxations = c.answers.mapIndexedNotNull { i, a -> requirements[i].name.takeIf { a != Answer.COMPLIANT } })
        }
    }

    private fun cost(c: Candidate): Int = c.answers.count { it != Answer.COMPLIANT } * 1_000 + c.answers.count { it == Answer.DEVIATION }

    const val MIN_COMPLIANT_PCT = 40
}
