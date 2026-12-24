package com.rfp.service.catalog.feed

import com.rfp.domain.Provenance

/** What a feed's feature code means locally, once someone has said so. */
data class FeatureMapping(
    val attribute: String,
    val datatype: String = "numeric",
    val canonicalUnit: String? = null,
    /** Meanings of the feed's own value codes (ETIM's `EV000205`), which are as opaque as its feature codes. */
    val values: Map<String, String> = emptyMap(),
)

data class FeedValue(val value: String, val unit: String?)

/** A feature nothing maps yet. [name] is what the feed calls it, when the feed says; ETIM feeds carry only the code. */
data class UnmappedFeature(val code: String, val value: String, val unit: String?, val name: String? = null)

/** What a feed says about availability. It never decides `sellable`: only the distributor's own file does (§4.1). */
enum class FeedLifecycle { ACTIVE, ENDING, OBSOLETE }

data class FeedProduct(
    val mpn: String,
    val manufacturerName: String?,
    val name: String?,
    val gtin: String?,
    /** The class code with the system that issued it, e.g. ETIM `EC000123`. */
    val classSystem: String?,
    val classCode: String?,
    val datasheetUrl: String?,
    /** Mapped attributes, keyed by local name. */
    val attributes: Map<String, FeedValue>,
    /** Features present on this product that the lexicon does not yet cover. */
    val unmappedFeatures: List<UnmappedFeature>,
    val lifecycle: FeedLifecycle? = null,
)

data class FeedResult(
    val supplier: String?,
    val catalogId: String?,
    val catalogVersion: String?,
    val language: String?,
    val products: List<FeedProduct>,
    val errors: List<String>,
    val provenance: Provenance = Provenance.FEED,
    /**
     * False when the file lists only what changed. A product missing from such a file is not a product that
     * disappeared, so it must not be proposed obsolete (§4.3).
     */
    val complete: Boolean = true,
    /** References the feed declares withdrawn, whether or not it still describes them. */
    val withdrawn: List<String> = emptyList(),
) {
    /**
     * Every feature code the feed used that nothing maps, with how often: the staging list §4.2 A3 asks for.
     * Ordered by frequency, because the code on 4,000 products is worth a human's minute before the one on
     * three.
     */
    val stagingList: List<Pair<String, Int>>
        get() = products.flatMap { it.unmappedFeatures }
            .groupingBy { it.code }.eachCount()
            .entries.sortedByDescending { it.value }
            .map { it.key to it.value }

    companion object {
        fun failed(reason: String, provenance: Provenance = Provenance.FEED) =
            FeedResult(null, null, null, null, emptyList(), listOf(reason), provenance)
    }
}

/** Sorts one product's features into mapped attributes and the staging list. Shared so every mapper refuses alike. */
internal class FeatureSorter(private val lexicon: Map<String, FeatureMapping>) {
    val mapped = linkedMapOf<String, FeedValue>()
    val unmapped = mutableListOf<UnmappedFeature>()

    fun add(code: String, value: String, unit: String? = null, name: String? = null) {
        val mapping = lexicon[code]
        // A value code nobody has translated is staged with its feature. Storing "EV000205" as a spec would fill
        // the catalog with text no tender line can ever match, at a provenance that outranks almost everything.
        val meaning = (mapping?.values?.get(value) ?: value.takeUnless { VALUE_CODE.matches(it) })
            ?.let { if (mapping?.datatype == "bool") BOOLEANS[it.lowercase()] else it }
        if (mapping == null || meaning == null) unmapped += UnmappedFeature(code, value, unit, name)
        else mapped[mapping.attribute] = FeedValue(meaning, unit ?: mapping.canonicalUnit)
    }

    private companion object {
        val VALUE_CODE = Regex("EV\\d{6}")
        /** How the formats write a yes or no. Read as such only for a feature mapped as one: "N" is also a size. */
        val BOOLEANS = mapOf("true" to "true", "y" to "true", "yes" to "true", "oui" to "true",
            "false" to "false", "n" to "false", "no" to "false", "non" to "false")
    }
}

internal fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/** A link worth storing: a relative path or a file name cannot be opened by anyone reading the catalog. */
internal fun String?.webLink(): String? = clean()?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
