package com.rfp.service.catalog.feed

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Provenance
import java.io.BufferedReader
import java.io.Reader

/**
 * Maps the FDA's device registry, AccessGUDID: one device from the lookup API, or many from the pipe-delimited
 * release files.
 *
 * Provenance is `cert_registry`, not `feed`. A registry is authoritative about registration facts and is typed in
 * by the labeler under its own headings, so a principal's feed and a decoder both outrank it (§4.2 A8).
 *
 * **Only a `true` is a statement.** The release files write a flag as `true` or leave it blank, and the API turns
 * the same blank into `false`. "Not sterile" and "nobody said" are therefore the same byte, and storing the second
 * as the first would fail a compliant product on a tender that asks for the opposite.
 */
class GudidMapper(
    /** Attributes for size types (`Length`, `Outer Diameter`), which mean different specs in different classes. */
    private val sizeLexicon: Map<String, FeatureMapping> = emptyMap(),
) {
    private val mapper = ObjectMapper()

    fun mapJson(json: ByteArray): FeedResult {
        val root = try {
            mapper.readTree(json)
        } catch (e: Exception) {
            return failed("could not parse the GUDID response: ${e.message}")
        }
        val device = root?.path("gudid")?.path("device")
        if (device == null || !device.isObject) {
            return failed("GUDID returned no device: ${root?.path("error")?.asText().clean() ?: "the response holds none"}")
        }
        val fields = DEVICE_FIELDS.associateWith { device.text(it) } +
            listOf("deviceSterile", "sterilizationPriorToUse").associateWith { device.path("sterilization").text(it) }
        val primary = device.path("identifiers").path("identifier").firstOrNull { it.text("deviceIdType") == "Primary" }
        val sizes = device.path("deviceSizes").path("deviceSize").map {
            Size(it.text("sizeType"), it.path("size").text("value"), it.path("size").text("unit"), it.text("sizeText"))
        }
        val product = product(
            fields, primary?.text("deviceId"), primary?.text("deviceIdIssuingAgency"),
            device.path("productCodes").path("fdaProductCode").firstOrNull()?.text("productCode"), sizes,
        ) ?: return failed("the GUDID device has neither a catalog nor a model number")
        return result(listOf(product), emptyList())
    }

    /** The release files this mapper reads, each opened by the caller; only [device] is required. */
    class Release(
        val device: Reader,
        val identifiers: Reader? = null,
        val productCodes: Reader? = null,
        val deviceSizes: Reader? = null,
    )

    /**
     * Reads the devices [keep] accepts, typically by `companyName`.
     *
     * A filter is required because the registry holds millions of devices in files of several gigabytes: they are
     * streamed, and only what is kept is held.
     */
    fun mapRelease(release: Release, keep: (Map<String, String>) -> Boolean): FeedResult {
        val devices = linkedMapOf<String, Map<String, String>>()
        val agencies = mutableMapOf<String, String>()
        val codes = mutableMapOf<String, String>()
        val sizes = mutableMapOf<String, MutableList<Size>>()
        val errors = mutableListOf<String>()
        try {
            rows(release.device, "device", errors) { row -> row[KEY]?.let { if (keep(row)) devices[it] = row } }
            rows(release.identifiers, "identifiers", errors) { row ->
                val di = row[KEY]
                if (di in devices && row["deviceIdType"] == "Primary") row["deviceIdIssuingAgency"]?.let { agencies[di!!] = it }
            }
            rows(release.productCodes, "productCodes", errors) { row ->
                val di = row[KEY]
                if (di in devices) row["productCode"]?.let { codes.putIfAbsent(di!!, it) }
            }
            rows(release.deviceSizes, "deviceSizes", errors) { row ->
                val di = row[KEY]
                if (di in devices) sizes.getOrPut(di!!, ::mutableListOf) +=
                    Size(row["sizeType"], row["size (Value)"], row["size (Unit)"], row["sizeText"])
            }
        } catch (e: Exception) {
            return failed("could not read the GUDID release: ${e.message}")
        }
        val products = devices.mapNotNull { (di, row) ->
            product(row, di, agencies[di], codes[di], sizes[di].orEmpty()).also {
                if (it == null) errors += "device $di has neither a catalog nor a model number and was skipped"
            }
        }
        return result(products, errors)
    }

    private data class Size(val type: String?, val value: String?, val unit: String?, val text: String?)

    private fun product(
        fields: Map<String, String?>, di: String?, agency: String?, productCode: String?, sizes: List<Size>,
    ): FeedProduct? {
        val mpn = fields["catalogNumber"] ?: fields["versionModelNumber"] ?: return null
        val attributes = linkedMapOf<String, FeedValue>()
        FLAGS.forEach { (field, attribute) -> if (fields[field] == "true") attributes[attribute] = FeedValue("true", null) }
        fields["MRISafetyStatus"]?.takeIf { it !in NOT_EVALUATED }?.let { attributes["mri_safety"] = FeedValue(it, null) }

        val sorted = FeatureSorter(sizeLexicon)
        sizes.forEach { size ->
            // "Device Size Text, specify" keeps its value in the text column; the API can also send a size with nothing in it.
            val value = size.value ?: size.text ?: return@forEach
            sorted.add(size.type ?: "Size", value, size.unit.takeIf { size.value != null }, size.type)
        }
        return FeedProduct(
            mpn = mpn,
            manufacturerName = fields["companyName"],
            name = fields["deviceDescription"] ?: fields["brandName"],
            // A device identifier is a GTIN only when GS1 issued it; HIBCC and ICCBA codes have the same column.
            gtin = di?.takeIf { agency == "GS1" },
            classSystem = productCode?.let { "FDA" },
            classCode = productCode,
            datasheetUrl = null,
            attributes = attributes + sorted.mapped,
            unmappedFeatures = sorted.unmapped,
            // Compared whole: "Not in Commercial Distribution" contains most of the other one.
            lifecycle = when (fields["deviceCommDistributionStatus"]) {
                "In Commercial Distribution" -> FeedLifecycle.ACTIVE
                "Not in Commercial Distribution" -> FeedLifecycle.OBSOLETE
                else -> null
            },
        )
    }

    private fun result(products: List<FeedProduct>, errors: List<String>) =
        FeedResult("AccessGUDID", null, null, "en", products, errors, Provenance.CERT_REGISTRY, complete = false)

    private fun failed(reason: String) = FeedResult.failed(reason, Provenance.CERT_REGISTRY)

    /** Rows as column name to value, blanks left out. A row of the wrong width is counted, not realigned. */
    private fun rows(reader: Reader?, file: String, errors: MutableList<String>, onRow: (Map<String, String>) -> Unit) {
        if (reader == null) return
        var malformed = 0
        BufferedReader(reader).use { lines ->
            val header = lines.readLine()?.removePrefix("\uFEFF")?.split('|') ?: throw IllegalArgumentException("$file is empty")
            require(KEY in header) { "$file has no $KEY column" }
            lines.forEachLine { line ->
                val values = line.split('|')
                if (values.size != header.size) { if (line.isNotBlank()) malformed++ }
                else onRow(header.zip(values).mapNotNull { (name, value) -> value.clean()?.let { name to it } }.toMap())
            }
        }
        if (malformed > 0) errors += "$malformed row(s) of $file do not match its header and were skipped"
    }

    private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isValueNode && !it.isNull }?.asText().clean()

    private companion object {
        const val KEY = "PrimaryDI"
        val FLAGS = mapOf(
            "singleUse" to "single_use",
            "deviceSterile" to "sterile",
            "sterilizationPriorToUse" to "sterilize_before_use",
            "labeledContainsNRL" to "contains_latex",
            "labeledNoNRL" to "latex_free",
            "rx" to "prescription_only",
            "otc" to "over_the_counter",
        )
        val DEVICE_FIELDS = FLAGS.keys + setOf("catalogNumber", "versionModelNumber", "companyName", "brandName",
            "deviceDescription", "deviceCommDistributionStatus", "MRISafetyStatus")
        /** The registry's wording for "no statement", as in "Labeling does not contain MRI Safety Information". */
        val NOT_EVALUATED = setOf("Labeling does not contain MRI Safety Information")
    }
}
