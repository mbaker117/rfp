package com.rfp.service.catalog.feed

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Maps an Icecat product data-sheet, from the live JSON API or the older XML export (§4.1 tier **T1**).
 *
 * One response is one product, so a caller asks for the distributor's own SKUs rather than importing Icecat, and
 * the result is never a complete list of anything.
 *
 * Values come from `RawValue`/`Value` with the measure's sign, never from the presentation text. That text is
 * converted and rounded for readers: a printer weighing `86280 g` is presented as `86.3 kg`, so pairing one's
 * number with the other's unit is wrong by a factor of a thousand.
 */
class IcecatMapper(
    /** Icecat feature id (`488`) to local attribute. Names are localised and reworded; the id is stable. */
    private val featureLexicon: Map<String, FeatureMapping> = emptyMap(),
    private val today: () -> LocalDate = LocalDate::now,
) {
    private val mapper = ObjectMapper()

    fun mapJson(json: ByteArray): FeedResult {
        val root = try {
            mapper.readTree(json)
        } catch (e: Exception) {
            return FeedResult.failed("could not parse the Icecat response: ${e.message}")
        }
        val data = root?.path("data")
        if (data == null || !data.isObject) {
            val reason = root?.path("Message")?.asText().clean() ?: "it holds no product data"
            return FeedResult.failed("Icecat returned no product: $reason")
        }
        val info = data.path("GeneralInfo")
        val mpn = info.text("BrandPartCode") ?: return FeedResult.failed("the Icecat product has no BrandPartCode")

        val features = FeatureSorter(featureLexicon)
        data.path("FeaturesGroups").flatMap { it.path("Features") }.forEach { feature ->
            val definition = feature.path("Feature")
            val id = definition.text("ID") ?: return@forEach
            val value = feature.text("RawValue") ?: feature.text("Value") ?: return@forEach
            features.add(id, value, definition.path("Measure").path("Signs").text("_"), definition.path("Name").text("Value"))
        }
        val description = info.path("Description")
        return one(
            FeedProduct(
                mpn = mpn,
                manufacturerName = info.text("Brand"),
                name = info.text("Title") ?: info.text("ProductName"),
                gtin = gtin(info.path("GTIN").map { it.asText() }),
                classSystem = info.path("Category").text("CategoryID")?.let { SYSTEM },
                classCode = info.path("Category").text("CategoryID"),
                datasheetUrl = description.text("LeafletPDFURL").webLink(),
                attributes = features.mapped,
                unmappedFeatures = features.unmapped,
                lifecycle = info.text("EndOfLifeDate")
                    ?.let { runCatching { LocalDate.parse(it, DATE) }.getOrNull() }
                    ?.let { if (it.isAfter(today())) FeedLifecycle.ENDING else FeedLifecycle.OBSOLETE },
            ),
            info.path("Category").path("Name").text("Language")?.lowercase(),
        )
    }

    fun mapXml(xml: ByteArray): FeedResult {
        val product = try {
            parse(xml).documentElement.let { if (it.tagName == "Product") it else it.child("Product") }
        } catch (e: Exception) {
            return FeedResult.failed("could not parse the Icecat file: ${e.message}")
        } ?: return FeedResult.failed("the Icecat file holds no Product")
        // Icecat answers a miss with a well-formed Product that carries the reason, not with an empty document.
        product.attr("ErrorMessage")?.let { return FeedResult.failed("Icecat returned no product: $it") }
        val mpn = product.attr("Prod_id") ?: return FeedResult.failed("the Icecat product has no Prod_id")

        val features = FeatureSorter(featureLexicon)
        product.children("ProductFeature").forEach { feature ->
            val definition = feature.child("Feature") ?: return@forEach
            val id = definition.attr("ID") ?: return@forEach
            val value = feature.attr("Value") ?: return@forEach
            val measure = definition.child("Measure")
            // Measure/@Sign is blank in practice; the sign is the text of the nested element.
            val unit = measure?.child("Signs")?.child("Sign")?.textContent.clean() ?: measure?.attr("Sign")
            features.add(id, value, unit, definition.child("Name")?.attr("Value"))
        }
        val supplier = product.child("Supplier")
        val category = product.child("Category")
        return one(
            FeedProduct(
                mpn = mpn,
                manufacturerName = supplier?.attr("Name"),
                name = product.attr("Title") ?: product.attr("Name"),
                gtin = gtin(product.children("EANCode").mapNotNull { it.attr("EAN") }),
                classSystem = category?.attr("ID")?.let { SYSTEM },
                classCode = category?.attr("ID"),
                datasheetUrl = product.children("ProductDescription").firstNotNullOfOrNull { it.attr("PDFURL").webLink() },
                attributes = features.mapped,
                unmappedFeatures = features.unmapped,
            ),
            language = null,
        )
    }

    private fun one(product: FeedProduct, language: String?) =
        FeedResult(SYSTEM, null, null, language, listOf(product), emptyList(), complete = false)

    /** Icecat lists one GTIN with and without its leading zero, and may list many; the first full one is used. */
    private fun gtin(codes: List<String>): String? {
        val clean = codes.mapNotNull { it.clean() }
        return clean.firstOrNull { it.length >= 13 } ?: clean.firstOrNull()
    }

    /**
     * Every Icecat file opens with a DOCTYPE naming its DTD, so the declaration cannot simply be refused as
     * [com.rfp.service.catalog.BMEcatMapper] does. It is allowed and never followed: no DTD or entity is loaded,
     * and a DOCTYPE that defines entities of its own is refused, since Icecat's never does and an entity bomb must.
     */
    private fun parse(xml: ByteArray): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
            setErrorHandler(null)
        }.parse(ByteArrayInputStream(xml))
        require(document.doctype?.internalSubset.isNullOrBlank()) { "its DOCTYPE defines entities, which an Icecat file never does" }
        return document
    }

    private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isValueNode && !it.isNull }?.asText().clean()

    private companion object {
        const val SYSTEM = "Icecat"
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}

/** Direct children only: an Icecat product nests whole related products, whose features are not this one's. */
private fun Element.children(tag: String): List<Element> =
    (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName == tag }

private fun Element.child(tag: String): Element? = children(tag).firstOrNull()

private fun Element.attr(name: String): String? = getAttribute(name).clean()
