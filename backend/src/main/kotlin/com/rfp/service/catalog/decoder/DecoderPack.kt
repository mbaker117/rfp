package com.rfp.service.catalog.decoder

/**
 * A per-principal part-number decoder (spec §4.1 tier T2, §4.2 A3, Appendix B).
 *
 * The MPN of an industrial product is not an opaque key — it is an encoding of the product. Schneider's
 * `C25B3TM250` says frame 250 A, Icu 25 kA, 3 poles, thermal-magnetic trip unit at 250 A, and a rule pack reads
 * all of that without a model, without a PDF, and without a network call. §4.1 ranks it below a feed and above
 * any parse for exactly that reason: it is deterministic, so its values carry `confidence = 1.0`.
 *
 * Packs are **declarative data, not code**, for the same reason the harness fixtures are: a token grammar written
 * as JSON can be reviewed by someone who knows breakers rather than Kotlin, and the ≥30-case suite the spec
 * demands sits beside it in the same directory.
 */
data class DecoderPack(
    /** The manufacturer whose numbering this decodes. One pack per principal per family. */
    val principal: String,
    val family: String,
    /** Bumped whenever the grammar changes; recorded on decoded values so a re-decode is traceable. */
    val version: String,
    /**
     * The whole-MPN grammar, as a single anchored regex with one capture group per token. Anchored because a
     * partial match against a longer code is how a decoder confidently decodes the wrong product.
     */
    val mpnPattern: String,
    val tokens: List<TokenRule>,
    /** Attributes true of every product the pattern matches — the family, the device type. */
    val constantAttributes: Map<String, String> = emptyMap(),
    /** Cross-field rules a correctly decoded product must satisfy (§4.2 A6). */
    val consistency: List<ConsistencyRule> = emptyList(),
) {
    val id: String get() = "$principal/$family@$version"
}

/**
 * One captured token and the attribute it yields.
 *
 * [lookup] is the common case: a letter or a short code standing for a value from a published table
 * (`B` → 25 kA). [numeric] reads the token as the number it is. A token with neither is carried through as text.
 */
data class TokenRule(
    /** Which capture group of [DecoderPack.mpnPattern] this rule reads. */
    val group: Int,
    val attribute: String,
    val datatype: String = "numeric",
    val unit: String? = null,
    /** Token value to attribute value. A token not in the table is a decode failure, never a passthrough. */
    val lookup: Map<String, String> = emptyMap(),
    /**
     * True when the grammar allows this token to be absent. An optional token that is missing yields no
     * attribute — which is different from yielding a default, because a default would be an invented fact.
     */
    val optional: Boolean = false,
)

/**
 * A relationship between decoded attributes that must hold, e.g. a breaker's rated current cannot exceed its
 * frame size. A pack whose own test cases violate its own consistency rules is broken, and the suite says so.
 */
data class ConsistencyRule(
    val left: String,
    /** `lte`, `lt`, `gte`, `gt` or `eq`. */
    val op: String,
    val right: String,
    /** What to tell a reviewer when it fails. */
    val message: String,
)

/**
 * What a decode produced.
 *
 * [attributes] holds only what the grammar certainly determined. [unmatched] is set when the MPN did not fit the
 * grammar at all — §4.2 A3 requires *"partial decode → emit what's certain + flag remainder"*, and a pack that
 * silently returned nothing would be indistinguishable from a product with no encodable attributes.
 */
data class DecodeResult(
    val packId: String?,
    val attributes: Map<String, DecodedValue>,
    val unmatched: String? = null,
    /** Consistency rules the decoded values broke. A non-empty list means the result must go to review. */
    val violations: List<String> = emptyList(),
) {
    val decoded: Boolean get() = attributes.isNotEmpty()
    val clean: Boolean get() = decoded && unmatched == null && violations.isEmpty()
}

data class DecodedValue(
    val num: java.math.BigDecimal? = null,
    val text: String? = null,
    val bool: Boolean? = null,
    val unit: String? = null,
) {
    fun display(): String = listOfNotNull(num?.toPlainString() ?: text ?: bool?.toString(), unit).joinToString(" ")
}
