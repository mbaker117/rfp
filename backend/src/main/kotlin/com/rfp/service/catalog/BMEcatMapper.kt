package com.rfp.service.catalog

import com.rfp.service.catalog.feed.FeatureMapping
import com.rfp.service.catalog.feed.FeatureSorter
import com.rfp.service.catalog.feed.FeedProduct
import com.rfp.service.catalog.feed.FeedResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Maps a BMEcat feed carrying an ETIM payload into candidate records (spec §4.1 tier **T1**, §4.2 A3).
 *
 * T1 is *"full attributes, classes, datasheet URLs"* at provenance `feed` — the best source short of a human,
 * and the reason §4.1 says to ask every principal for one during onboarding. It is **pure code plus schema
 * validation**: no model reads a feed, because a feed is already structured and a model could only make it worse.
 *
 * ETIM feature codes (`EF000234`) are opaque identifiers, not names. §4.2 A3 says unknown codes go to a
 * *"staging list for attribute_def creation"* rather than being invented into attributes, so this mapper reports
 * them and refuses to guess what they mean.
 */
class BMEcatMapper(
    /** ETIM feature code to local attribute name, built up as a human confirms each one. */
    private val featureLexicon: Map<String, FeatureMapping> = emptyMap(),
) {
    fun map(xml: ByteArray): FeedResult {
        val document = try {
            parse(xml)
        } catch (e: Exception) {
            return FeedResult.failed("could not parse feed: ${e.message}")
        }

        val header = document.firstElement("HEADER")
        val catalog = header?.firstElement("CATALOG")
        val errors = mutableListOf<String>()

        val products = document.getElementsByTagName("PRODUCT").asList()
            .filterIsInstance<Element>()
            .mapNotNull { element ->
                val mpn = element.firstText("SUPPLIER_PID")
                    ?: element.firstElement("PRODUCT_DETAILS")?.firstText("MANUFACTURER_PID")
                if (mpn.isNullOrBlank()) {
                    // Identity is the one field a feed row cannot do without: §4.1 makes MPN the join key, and a
                    // row with no identity cannot be merged with anything or looked up again.
                    errors += "a PRODUCT element has no SUPPLIER_PID or MANUFACTURER_PID and was skipped"
                    return@mapNotNull null
                }
                productFrom(element, mpn.trim())
            }

        return FeedResult(
            supplier = header?.firstElement("SUPPLIER")?.firstText("SUPPLIER_NAME"),
            catalogId = catalog?.firstText("CATALOG_ID"),
            catalogVersion = catalog?.firstText("CATALOG_VERSION"),
            language = catalog?.firstText("LANGUAGE"),
            products = products,
            errors = errors,
            // T_UPDATE_PRODUCTS and T_UPDATE_PRICES carry only what changed.
            complete = UPDATES.none { document.firstElement(it) != null },
        )
    }

    private fun productFrom(element: Element, mpn: String): FeedProduct {
        val details = element.firstElement("PRODUCT_DETAILS")
        val features = element.firstElement("PRODUCT_FEATURES")

        val sorted = FeatureSorter(featureLexicon)

        features?.getElementsByTagName("FEATURE")?.asList()?.filterIsInstance<Element>()?.forEach { feature ->
            val code = feature.firstText("FNAME")?.trim() ?: return@forEach
            // FVALUE repeats for a multi-valued feature; joined rather than taking the first, because taking the
            // first would silently narrow "WiFi, Bluetooth" to "WiFi".
            val value = feature.getElementsByTagName("FVALUE").asList()
                .mapNotNull { it.textContent?.trim() }.filter { it.isNotEmpty() }
                .joinToString(", ")
                .ifEmpty { return@forEach }
            val unit = feature.firstText("FUNIT")?.trim()?.takeIf { it.isNotEmpty() }
            sorted.add(code, value, unit)
        }

        return FeedProduct(
            mpn = mpn,
            manufacturerName = details?.firstText("MANUFACTURER_NAME"),
            name = details?.firstText("DESCRIPTION_SHORT"),
            gtin = details?.getElementsByTagName("INTERNATIONAL_PID")?.asList()
                ?.filterIsInstance<Element>()
                ?.firstOrNull { it.getAttribute("type").equals("gtin", ignoreCase = true) || it.getAttribute("type").isEmpty() }
                ?.textContent?.trim()?.takeIf { it.isNotEmpty() },
            classSystem = features?.firstText("REFERENCE_FEATURE_SYSTEM_NAME"),
            classCode = features?.firstText("REFERENCE_FEATURE_GROUP_ID"),
            datasheetUrl = datasheetFrom(element),
            attributes = sorted.mapped,
            unmappedFeatures = sorted.unmapped,
        )
    }

    /** §4.4 measures datasheet coverage, so the link is pulled out rather than left in the MIME block. */
    private fun datasheetFrom(element: Element): String? =
        element.firstElement("MIME_INFO")?.getElementsByTagName("MIME")?.asList()
            ?.filterIsInstance<Element>()
            ?.firstOrNull { it.firstText("MIME_PURPOSE")?.lowercase() in DATASHEET_PURPOSES }
            ?.firstText("MIME_SOURCE")
            ?.trim()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

    /**
     * A hardened XML parser. A feed arrives from outside, so external entities, DTDs and XIncludes are all off:
     * an unhardened parser turns a supplier's catalog file into a way to read our filesystem or reach our
     * internal network.
     */
    private fun parse(xml: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            isXIncludeAware = false
            isExpandEntityReferences = false
            isNamespaceAware = false
        }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
    }

    private companion object {
        val UPDATES = listOf("T_UPDATE_PRODUCTS", "T_UPDATE_PRICES")
        val DATASHEET_PURPOSES = setOf("data_sheet", "datasheet", "technical_data_sheet")
    }
}

private fun org.w3c.dom.NodeList.asList(): List<Node> = (0 until length).map { item(it) }

private fun Document.firstElement(tag: String): Element? =
    getElementsByTagName(tag).asList().filterIsInstance<Element>().firstOrNull()

private fun Element.firstElement(tag: String): Element? =
    getElementsByTagName(tag).asList().filterIsInstance<Element>().firstOrNull()

private fun Element.firstText(tag: String): String? =
    firstElement(tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
