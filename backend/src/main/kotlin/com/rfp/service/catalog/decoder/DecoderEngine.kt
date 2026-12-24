package com.rfp.service.catalog.decoder

import org.slf4j.LoggerFactory
import java.math.BigDecimal

/**
 * Applies decoder packs to MPNs (spec §4.1 T2, §4.2 A3).
 *
 * The engine is deliberately unforgiving. A decoder that half-understands a part number is worse than none: it
 * produces attributes that look authoritative — provenance `decoder`, confidence 1.0, outranking any parse — and
 * are wrong. So a token outside its lookup table is a decode failure rather than a passthrough, the pattern is
 * anchored, and a pack that fails its own test suite cannot be loaded at all.
 */
class DecoderEngine(packs: List<LoadedPack> = emptyList()) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Only packs whose suite passes. §4.2 A3: *"a pack that fails its suite cannot deploy"* — enforced here
     * rather than in a deployment script, because the rule has to hold wherever the engine is constructed.
     */
    private val usable: List<LoadedPack> = packs.filter { loaded ->
        val failures = DecoderSuite.run(loaded)
        if (failures.isNotEmpty()) {
            log.error(
                "Decoder pack {} is NOT loaded: {} of its {} test cases fail. First: {}",
                loaded.pack.id, failures.size, loaded.cases.size, failures.first(),
            )
        }
        failures.isEmpty()
    }

    val loadedPackIds: List<String> get() = usable.map { it.pack.id }

    /** Packs that were offered but rejected for failing their suite, so the gap is visible rather than silent. */
    val rejectedPackIds: List<String> = packs.map { it.pack.id } - usable.map { it.pack.id }.toSet()

    /**
     * Decodes [mpn] with the first pack whose principal matches and whose grammar accepts it.
     *
     * [principal] narrows the search: two manufacturers can and do use overlapping code shapes, and decoding a
     * Siemens part with a Schneider grammar would produce confident nonsense.
     */
    fun decode(mpn: String, principal: String? = null): DecodeResult {
        val candidates = usable.filter { principal == null || it.pack.principal.equals(principal, ignoreCase = true) }
        val trimmed = mpn.trim().uppercase()

        for (loaded in candidates) {
            val result = apply(loaded.pack, trimmed)
            if (result.decoded) return result
        }
        return DecodeResult(packId = null, attributes = emptyMap(), unmatched = trimmed)
    }

    companion object {

        /** Applies one pack to one MPN. Public so a pack's own suite can exercise it without an engine. */
        fun apply(pack: DecoderPack, mpn: String): DecodeResult {
            val match = Regex(pack.mpnPattern).matchEntire(mpn.trim().uppercase())
                ?: return DecodeResult(pack.id, emptyMap(), unmatched = mpn)

            val attributes = linkedMapOf<String, DecodedValue>()
            pack.constantAttributes.forEach { (name, value) -> attributes[name] = DecodedValue(text = value) }

            val unresolved = mutableListOf<String>()

            for (rule in pack.tokens) {
                val token = match.groupValues.getOrNull(rule.group)?.takeIf { it.isNotEmpty() }
                if (token == null) {
                    // A missing optional token yields nothing. Supplying a default here would invent a fact and
                    // stamp it `decoder`, which outranks every parse that might have corrected it.
                    if (!rule.optional) unresolved += "token ${rule.group} (${rule.attribute}) is absent"
                    continue
                }
                val value = resolve(rule, token)
                if (value == null) {
                    unresolved += "token '$token' is not in the ${rule.attribute} table"
                    continue
                }
                attributes[rule.attribute] = value
            }

            val violations = pack.consistency.mapNotNull { check(it, attributes) }

            return DecodeResult(
                packId = pack.id,
                attributes = attributes,
                // Everything the grammar could not resolve, reported rather than dropped (§4.2 A3).
                unmatched = unresolved.takeIf { it.isNotEmpty() }?.joinToString("; "),
                violations = violations,
            )
        }

        private fun resolve(rule: TokenRule, token: String): DecodedValue? {
            val raw = if (rule.lookup.isEmpty()) token else rule.lookup[token] ?: return null
            return when (rule.datatype) {
                "numeric" -> raw.toBigDecimalOrNull()?.let { DecodedValue(num = it, unit = rule.unit) }
                "bool" -> raw.toBooleanStrictOrNull()?.let { DecodedValue(bool = it) }
                else -> DecodedValue(text = raw, unit = rule.unit)
            }
        }

        private fun check(rule: ConsistencyRule, attributes: Map<String, DecodedValue>): String? {
            val left = attributes[rule.left]?.num ?: return null     // nothing decoded, nothing to contradict
            val right = attributes[rule.right]?.num ?: return null
            val cmp = left.compareTo(right)
            val holds = when (rule.op) {
                "lte" -> cmp <= 0
                "lt" -> cmp < 0
                "gte" -> cmp >= 0
                "gt" -> cmp > 0
                "eq" -> cmp == 0
                else -> throw IllegalArgumentException("Unknown consistency op '${rule.op}'")
            }
            return if (holds) null else "${rule.message} (${rule.left}=$left, ${rule.right}=$right)"
        }

        private fun String.toBigDecimalOrNull(): BigDecimal? = runCatching { BigDecimal(this) }.getOrNull()
    }
}

/** A pack together with the test cases that license it to run. */
data class LoadedPack(val pack: DecoderPack, val cases: List<DecoderCase>)

/**
 * One MPN and what the pack must produce for it.
 *
 * §4.2 A3 requires at least 30 of these per pack. The number matters less than what they contain: a suite of 30
 * variations on one frame size proves nothing, so the loader also checks that the cases exercise every entry of
 * every lookup table the grammar declares.
 */
data class DecoderCase(
    val mpn: String,
    /** attribute name to expected display value, e.g. `breaking_capacity_ka` to `25 kA`. */
    val expect: Map<String, String> = emptyMap(),
    /** True when the grammar should reject this MPN outright — a negative case. */
    val shouldNotMatch: Boolean = false,
    /** Why this case is in the suite, where that is not obvious. */
    val note: String? = null,
)
