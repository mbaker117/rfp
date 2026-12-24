package com.rfp.service.catalog

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * T1 feed mapping (§4.1, §4.2 A3). Pure code, no model: a feed is already structured, and the two things that
 * can go wrong are trusting an ETIM code nobody has defined and trusting the XML itself.
 */
class BMEcatMapperTest {

    private val lexicon = mapOf(
        "EF000234" to BMEcatMapper.FeatureMapping("rated_current_a", "numeric", "A"),
        "EF000912" to BMEcatMapper.FeatureMapping("poles", "numeric"),
        "EF001455" to BMEcatMapper.FeatureMapping("ip_rating", "text"),
    )

    private fun feed(products: String, supplier: String = "Schneider Electric"): ByteArray = """
        <?xml version="1.0" encoding="UTF-8"?>
        <BMECAT version="2005">
          <HEADER>
            <CATALOG>
              <CATALOG_ID>SE-2027-01</CATALOG_ID>
              <CATALOG_VERSION>1.2</CATALOG_VERSION>
              <LANGUAGE>eng</LANGUAGE>
            </CATALOG>
            <SUPPLIER><SUPPLIER_NAME>$supplier</SUPPLIER_NAME></SUPPLIER>
          </HEADER>
          <T_NEW_CATALOG>
            $products
          </T_NEW_CATALOG>
        </BMECAT>
    """.trimIndent().trimStart().toByteArray()

    private val oneProduct = """
        <PRODUCT mode="new">
          <SUPPLIER_PID>C25B3TM250</SUPPLIER_PID>
          <PRODUCT_DETAILS>
            <DESCRIPTION_SHORT>ComPacT NSX250B 3P TM250D</DESCRIPTION_SHORT>
            <MANUFACTURER_PID>C25B3TM250</MANUFACTURER_PID>
            <MANUFACTURER_NAME>Schneider Electric</MANUFACTURER_NAME>
            <INTERNATIONAL_PID type="gtin">3606480081736</INTERNATIONAL_PID>
          </PRODUCT_DETAILS>
          <MIME_INFO>
            <MIME>
              <MIME_SOURCE>https://example.com/nsx250b.pdf</MIME_SOURCE>
              <MIME_PURPOSE>data_sheet</MIME_PURPOSE>
            </MIME>
            <MIME>
              <MIME_SOURCE>https://example.com/nsx250b.jpg</MIME_SOURCE>
              <MIME_PURPOSE>normal</MIME_PURPOSE>
            </MIME>
          </MIME_INFO>
          <PRODUCT_FEATURES>
            <REFERENCE_FEATURE_SYSTEM_NAME>ETIM-9.0</REFERENCE_FEATURE_SYSTEM_NAME>
            <REFERENCE_FEATURE_GROUP_ID>EC000123</REFERENCE_FEATURE_GROUP_ID>
            <FEATURE><FNAME>EF000234</FNAME><FVALUE>250</FVALUE><FUNIT>A</FUNIT></FEATURE>
            <FEATURE><FNAME>EF000912</FNAME><FVALUE>3</FVALUE></FEATURE>
            <FEATURE><FNAME>EF009999</FNAME><FVALUE>42</FVALUE><FUNIT>mm</FUNIT></FEATURE>
          </PRODUCT_FEATURES>
        </PRODUCT>
    """.trimIndent()

    @Test
    fun `a feed yields identity, class, datasheet and mapped attributes`() {
        val result = BMEcatMapper(lexicon).map(feed(oneProduct))

        assertThat(result.errors).isEmpty()
        assertThat(result.supplier).isEqualTo("Schneider Electric")
        assertThat(result.catalogId).isEqualTo("SE-2027-01")
        assertThat(result.catalogVersion).isEqualTo("1.2")

        val product = result.products.single()
        assertThat(product.mpn).isEqualTo("C25B3TM250")
        assertThat(product.gtin).isEqualTo("3606480081736")
        assertThat(product.classSystem).isEqualTo("ETIM-9.0")
        assertThat(product.classCode).isEqualTo("EC000123")
        assertThat(product.datasheetUrl).isEqualTo("https://example.com/nsx250b.pdf")
        assertThat(product.attributes["rated_current_a"]).isEqualTo(BMEcatMapper.FeedValue("250", "A"))
        assertThat(product.attributes["poles"]).isEqualTo(BMEcatMapper.FeedValue("3", null))
    }

    @Test
    fun `an ETIM code nobody has defined goes to the staging list, not into an attribute`() {
        val result = BMEcatMapper(lexicon).map(feed(oneProduct))

        // §4.2 A3: unknown feature codes become a staging list for attribute_def creation. Guessing that
        // EF009999 means "depth" because its unit is mm would put an invented spec in the catalog at the second
        // highest provenance there is.
        assertThat(result.products.single().unmappedFeatures)
            .containsExactly(BMEcatMapper.UnmappedFeature("EF009999", "42", "mm"))
        assertThat(result.products.single().attributes).doesNotContainKey("EF009999")
    }

    @Test
    fun `the staging list is ordered by how many products are waiting on each code`() {
        val products = (1..5).joinToString("\n") { n ->
            """
            <PRODUCT>
              <SUPPLIER_PID>P$n</SUPPLIER_PID>
              <PRODUCT_FEATURES>
                <FEATURE><FNAME>EF00COMMON</FNAME><FVALUE>x</FVALUE></FEATURE>
                ${if (n == 1) "<FEATURE><FNAME>EF00RARE</FNAME><FVALUE>y</FVALUE></FEATURE>" else ""}
              </PRODUCT_FEATURES>
            </PRODUCT>
            """.trimIndent()
        }

        val staging = BMEcatMapper(lexicon).map(feed(products)).stagingList

        // A reviewer's minute is better spent on the code blocking 5 products than the one blocking 1.
        assertThat(staging.first()).isEqualTo("EF00COMMON" to 5)
        assertThat(staging.last()).isEqualTo("EF00RARE" to 1)
    }

    @Test
    fun `a multi-valued feature keeps all its values`() {
        val product = """
            <PRODUCT>
              <SUPPLIER_PID>P1</SUPPLIER_PID>
              <PRODUCT_FEATURES>
                <FEATURE><FNAME>EF001455</FNAME><FVALUE>IP54</FVALUE><FVALUE>IP65</FVALUE></FEATURE>
              </PRODUCT_FEATURES>
            </PRODUCT>
        """.trimIndent()

        val result = BMEcatMapper(lexicon).map(feed(product))

        // Taking the first would silently narrow what the product offers.
        assertThat(result.products.single().attributes["ip_rating"]?.value).isEqualTo("IP54, IP65")
    }

    @Test
    fun `a product with no identity is skipped and reported`() {
        val product = """
            <PRODUCT><PRODUCT_DETAILS><DESCRIPTION_SHORT>mystery item</DESCRIPTION_SHORT></PRODUCT_DETAILS></PRODUCT>
        """.trimIndent()

        val result = BMEcatMapper(lexicon).map(feed(product))

        assertThat(result.products).isEmpty()
        assertThat(result.errors).anySatisfy { assertThat(it).contains("no SUPPLIER_PID") }
    }

    @Test
    fun `only a datasheet MIME counts as the datasheet`() {
        val product = """
            <PRODUCT>
              <SUPPLIER_PID>P1</SUPPLIER_PID>
              <MIME_INFO>
                <MIME><MIME_SOURCE>https://example.com/photo.jpg</MIME_SOURCE><MIME_PURPOSE>normal</MIME_PURPOSE></MIME>
              </MIME_INFO>
            </PRODUCT>
        """.trimIndent()

        // §4.4 gates on datasheet coverage, so counting a product photo as a datasheet would inflate the gate.
        assertThat(BMEcatMapper(lexicon).map(feed(product)).products.single().datasheetUrl).isNull()
    }

    @Test
    fun `a non-http datasheet reference is ignored`() {
        val product = """
            <PRODUCT>
              <SUPPLIER_PID>P1</SUPPLIER_PID>
              <MIME_INFO>
                <MIME><MIME_SOURCE>file:///etc/passwd</MIME_SOURCE><MIME_PURPOSE>data_sheet</MIME_PURPOSE></MIME>
              </MIME_INFO>
            </PRODUCT>
        """.trimIndent()

        assertThat(BMEcatMapper(lexicon).map(feed(product)).products.single().datasheetUrl).isNull()
    }

    // ------------------------------------------------------------- hardening

    @Test
    fun `an external entity in a feed is refused, not resolved`() {
        // A supplier's catalog file is untrusted input. An unhardened parser turns this into a file read.
        val xxe = """
            <?xml version="1.0"?>
            <!DOCTYPE BMECAT [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <BMECAT version="2005">
              <T_NEW_CATALOG>
                <PRODUCT><SUPPLIER_PID>&xxe;</SUPPLIER_PID></PRODUCT>
              </T_NEW_CATALOG>
            </BMECAT>
        """.trimIndent().trimStart().toByteArray()

        val result = BMEcatMapper(lexicon).map(xxe)

        assertThat(result.products).isEmpty()
        // Asserted on the reason, not just on failure: this test passed for the wrong reason once already, when
        // a stray newline made the XML declaration illegal and the DOCTYPE was never reached.
        assertThat(result.errors.single())
            .containsIgnoringCase("doctype")
        assertThat(result.errors.single()).doesNotContainIgnoringCase("passwd")
    }

    @Test
    fun `malformed XML is an error rather than an exception out of the mapper`() {
        val result = BMEcatMapper(lexicon).map("<BMECAT><PRODUCT>".toByteArray())

        assertThat(result.errors).anySatisfy { assertThat(it).contains("could not parse feed") }
        assertThat(result.products).isEmpty()
    }

    @Test
    fun `an empty lexicon maps nothing and stages everything`() {
        val result = BMEcatMapper().map(feed(oneProduct))

        // A new principal starts here: every code is unknown until someone confirms it, and the mapper says so
        // instead of producing an empty-looking product.
        val product = result.products.single()
        assertThat(product.attributes).isEmpty()
        assertThat(product.unmappedFeatures).hasSize(3)
        assertThat(product.mpn).describedAs("identity still works without a lexicon").isEqualTo("C25B3TM250")
    }
}
