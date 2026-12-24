package com.rfp.service.catalog.feed

import com.rfp.domain.Provenance
import com.rfp.service.catalog.BMEcatMapper
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.time.LocalDate

/**
 * The FAB-DIS, Icecat and GUDID mappers (§4.2 A3). Column names, codes and quirks are taken from published files and
 * live responses of each source, not from memory; every sample below is a cut-down copy of a real one.
 */
class FeedMappersTest {

    @Nested
    inner class FabDis {
        private val depth = mapOf("EF000008" to FeatureMapping("width_mm", canonicalUnit = "mm"))

        private fun workbook(vararg sheets: Pair<String, List<List<Any?>>>): ByteArray = XSSFWorkbook().use { wb ->
            sheets.forEach { (name, rows) ->
                val sheet = wb.createSheet(name)
                rows.forEachIndexed { r, values ->
                    val row = sheet.createRow(r)
                    values.forEachIndexed { c, v -> when (v) {
                        null -> Unit
                        is Number -> row.createCell(c).setCellValue(v.toDouble())
                        else -> row.createCell(c).setCellValue(v.toString())
                    } }
                }
            }
            ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
        }

        private val cartouche = "B00_CARTOUCHE" to listOf(listOf("CARTYP", "FABDISV", "LANG", "DECSEP", "FABRICANT"), listOf("FULL", "3.00", "FR", "VIRGULE", "ROTH"))
        private val commerce = "B01_COMMERCE" to listOf(
            listOf("MARQUE", "REFCIALE", "CTYP", "GTIN", "LIBELLE40", "LIBELLE240", "TARIF", "STA"),
            listOf("ROTH", "1401000002", "ART", "8437015412016", "Cuve 500L", "Cuve fioul polyéthylène 500L", 560, "A"),
            listOf("ROTH", "1401000009", "ART", null, "Cuve 1000L", null, 900, "F"),
        )

        @Test
        fun `joins a product's blocks on brand and reference`() {
            val result = FabDisMapper(depth).map(workbook(cartouche, commerce,
                "B03_MEDIA" to listOf(listOf("MARQUE", "REFCIALE", "MTYP", "MURL", "MURLT"),
                    listOf("ROTH", "1401000002", "PHOTO", "https://x.fr/a.jpg", null),
                    listOf("ROTH", "1401000002", "FICHE", "https://x.fr/page", "https://x.fr/a.pdf")),
                "C04_ETIM" to listOf(listOf("MARQUE", "REFCIALE", "ARTCLASSID", "FEATUREID", "FVALUE", "ETIMV"),
                    listOf("ROTH", "1401000002", "EC010962", "EF000008", "1100.0", "10.0"),
                    listOf("ROTH", "1401000002", "EC010962", "EF009999", "12,5", "10.0"),
                    listOf("ROTH", "1401000002", "EC010962", "EF000010", null, "10.0"))))

            assertThat(result.errors).isEmpty()
            assertThat(result.supplier).isEqualTo("ROTH")
            assertThat(result.language).isEqualTo("fr")
            assertThat(result.complete).isTrue()
            assertThat(result.provenance).isEqualTo(Provenance.FEED)
            val tank = result.products.first()
            assertThat(tank.mpn).isEqualTo("1401000002")
            assertThat(tank.name).isEqualTo("Cuve fioul polyéthylène 500L")
            assertThat(tank.gtin).isEqualTo("8437015412016")
            assertThat(tank.classCode).isEqualTo("EC010962")
            assertThat(tank.datasheetUrl).isEqualTo("https://x.fr/a.pdf")
            assertThat(tank.attributes).isEqualTo(mapOf("width_mm" to FeedValue("1100", "mm")))
            // The file declares a decimal comma and uses both marks; the unanswered feature is not a spec.
            assertThat(tank.unmappedFeatures).containsExactly(UnmappedFeature("EF009999", "12.5", null))
            assertThat(tank.lifecycle).isEqualTo(FeedLifecycle.ACTIVE)
            assertThat(result.products.last().lifecycle).isEqualTo(FeedLifecycle.ENDING)
        }

        @Test
        fun `reads the older edition's sheet and column names`() {
            val result = FabDisMapper().map(workbook(
                "00_CARTOUCHE" to listOf(listOf("FABRICANT", "EDITION"), listOf("LEGRAND", "PATCH")),
                "01_COMMERCE" to listOf(listOf("MARQUE", "REFCIALE", "GTIN13", "LIBELLE80"), listOf("LEGRAND", "0401", "3245060040109", "Disjoncteur")),
                "03_MEDIA" to listOf(listOf("MARQUE", "REFCIALE", "TYPM", "URL"), listOf("LEGRAND", "0401", "FICHE", "http://l.fr/1.pdf"))))

            val product = result.products.single()
            assertThat(product.mpn).describedAs("a leading zero is part of the reference").isEqualTo("0401")
            assertThat(product.gtin).isEqualTo("3245060040109")
            assertThat(product.datasheetUrl).isEqualTo("http://l.fr/1.pdf")
            assertThat(result.complete).describedAs("a patch must not make absent products look discontinued").isFalse()
        }

        @Test
        fun `a feature on two rows is a range, and a sheet past the row limit continues in the next`() {
            val head = listOf("MARQUE", "REFCIALE", "ARTCLASSID", "FEATUREID", "FVALUE")
            val result = FabDisMapper(depth).map(workbook(cartouche, commerce,
                "C04_ETIM" to listOf(head, listOf("ROTH", "1401000002", "EC1", "EF000008", "100")),
                "C04_ETIM2" to listOf(head, listOf("ROTH", "1401000002", "EC1", "EF000008", "63"))))
            assertThat(result.products.first().attributes["width_mm"]!!.value).isEqualTo("63-100")
        }

        @Test
        fun `a value code is translated or staged, never stored`() {
            val etim = "C04_ETIM" to listOf(listOf("MARQUE", "REFCIALE", "ARTCLASSID", "FEATUREID", "FVALUE"),
                listOf("ROTH", "1401000002", "EC1", "EF024865", "EV000205"), listOf("ROTH", "1401000009", "EC1", "EF024865", "EV000999"))
            val lexicon = mapOf("EF024865" to FeatureMapping("material", "text", values = mapOf("EV000205" to "Plastic")))
            val (known, unknown) = FabDisMapper(lexicon).map(workbook(cartouche, commerce, etim)).products

            assertThat(known.attributes["material"]).isEqualTo(FeedValue("Plastic", null))
            assertThat(unknown.attributes).isEmpty()
            assertThat(unknown.unmappedFeatures.single().value).isEqualTo("EV000999")
        }

        @Test
        fun `withdrawn references are reported and orphan rows are not made into products`() {
            val result = FabDisMapper().map(workbook(cartouche, commerce,
                "C05_ARRET" to listOf(listOf("MQEREFARRET", "REFARRET"), listOf("ROTH", "1401000009"), listOf("ROTH", "OLD-1")),
                "B03_MEDIA" to listOf(listOf("MARQUE", "REFCIALE", "MTYP", "MURL"), listOf("ROTH", "GHOST", "FICHE", "https://x.fr/g.pdf"))))

            assertThat(result.withdrawn).containsExactly("1401000009", "OLD-1")
            assertThat(result.products.map { it.mpn }).containsExactly("1401000002", "1401000009")
            assertThat(result.products.last().lifecycle).isEqualTo(FeedLifecycle.OBSOLETE)
            assertThat(result.errors.single()).contains("GHOST")
        }

        @Test
        fun `a number in scientific notation is text, not a gigabyte of zeros`() {
            val result = FabDisMapper().map(workbook(cartouche, commerce,
                "C04_ETIM" to listOf(listOf("MARQUE", "REFCIALE", "ARTCLASSID", "FEATUREID", "FVALUE"),
                    listOf("ROTH", "1401000002", "EC1", "EF1", "1E999999999"), listOf("ROTH", "1401000002", "EC1", "EF1", "1"))))
            assertThat(result.products.first().unmappedFeatures.single().value).isEqualTo("1E999999999, 1")
        }

        @Test
        fun `a file that is not FAB-DIS is an error, not an empty catalog`() {
            assertThat(FabDisMapper().map("nope".toByteArray()).errors).isNotEmpty()
            assertThat(FabDisMapper().map(workbook("Sheet1" to listOf(listOf("a"), listOf("b")))).errors).isNotEmpty()
        }
    }

    @Nested
    inner class Icecat {
        private val lexicon = mapOf("94" to FeatureMapping("weight_g", canonicalUnit = "g"), "46" to FeatureMapping("colour", "bool"))
        private val mapper = IcecatMapper(lexicon) { LocalDate.of(2026, 12, 24) }

        private val json = """
            {"msg":"OK","data":{"GeneralInfo":{"Title":"HP Color LaserJet M855dn","Brand":"HP","BrandPartCode":"A2W77A",
              "GTIN":["887111402820","0887111402820"],"EndOfLifeDate":"21-07-2020",
              "Category":{"CategoryID":"235","Name":{"Value":"Laser Printers","Language":"EN"}},
              "Description":{"LeafletPDFURL":"https://objects.icecat.biz/a.pdf","ManualPDFURL":""}},
             "FeaturesGroups":[{"Features":[
              {"Type":"numerical","Value":"86280","RawValue":"86280","PresentationValue":"86.3 kg",
               "Feature":{"ID":"94","Sign":"","Measure":{"Sign":"","Signs":{"_":"g"}},"Name":{"Value":"Weight"}}},
              {"Type":"y_n","Value":"Y","RawValue":"Y","PresentationValue":"Yes",
               "Feature":{"ID":"46","Measure":{"Signs":{"_":""}},"Name":{"Value":"Colour"}}},
              {"Type":"range","Value":"4000 - 25000","RawValue":"4000 - 25000",
               "Feature":{"ID":"6269","Measure":{"Signs":{"_":"pages per month"}},"Name":{"Value":"Duty cycle"}}}]}]}}
        """.trimIndent()

        @Test
        fun `takes the raw value with its own unit, never the rounded text shown to readers`() {
            val result = mapper.mapJson(json.toByteArray())
            val printer = result.products.single()
            assertThat(printer.attributes["weight_g"]).isEqualTo(FeedValue("86280", "g"))
            assertThat(printer.attributes["colour"]).isEqualTo(FeedValue("true", null))
            assertThat(printer.unmappedFeatures).containsExactly(UnmappedFeature("6269", "4000 - 25000", "pages per month", "Duty cycle"))
            assertThat(printer.gtin).isEqualTo("0887111402820")
            assertThat(printer.datasheetUrl).isEqualTo("https://objects.icecat.biz/a.pdf")
            assertThat(printer.classCode).isEqualTo("235")
            assertThat(printer.lifecycle).isEqualTo(FeedLifecycle.OBSOLETE)
            assertThat(result.complete).isFalse()
        }

        @Test
        fun `a miss is reported with Icecat's own reason`() {
            val miss = """{"StatusCode":8,"Code":404,"Error":"Not Found","Message":"The requested product is not present in the Icecat database"}"""
            assertThat(mapper.mapJson(miss.toByteArray()).errors.single()).contains("not present")
            assertThat(mapper.mapJson("<html>".toByteArray()).errors).hasSize(1)
            val xml = """<ICECAT-interface><Product Code="-1" ID="??" ErrorMessage="The requested XML data-sheet is not present"/></ICECAT-interface>"""
            assertThat(mapper.mapXml(xml.toByteArray()).errors.single()).contains("not present")
        }

        private fun xml(doctype: String = """<!DOCTYPE ICECAT-interface SYSTEM "http://127.0.0.1:9/never.dtd">""", title: String = "HP 10") = """
            <?xml version="1.0" encoding="UTF-8"?>
            $doctype
            <ICECAT-interface><Product Code="1" ID="4794974" Prod_id="C4844A" Name="10 Black" Title="$title">
              <Supplier ID="1" Name="HP"/><EANCode EAN="0088698205440"/><Category ID="377"/>
              <ProductDescription PDFURL="http://objects.icecat.biz/b.pdf" langid="1"/>
              <ProductFeature Value="69" Presentation_Value="69 g"><Feature ID="94">
                <Measure ID="1" Sign=""><Signs><Sign ID="38" langid="1"><![CDATA[g]]></Sign></Signs></Measure><Name ID="1" Value="Weight"/></Feature></ProductFeature>
              <ProductRelated><Product ID="2" Prod_id="OTHER" Name="Other"><ProductFeature Value="1"><Feature ID="94"/></ProductFeature></Product></ProductRelated>
            </Product></ICECAT-interface>
        """.trimIndent().toByteArray()

        @Test
        fun `reads the XML export, whose DOCTYPE is allowed and not followed`() {
            val result = mapper.mapXml(xml())
            assertThat(result.errors).isEmpty()
            val ink = result.products.single()
            assertThat(ink.mpn).isEqualTo("C4844A")
            assertThat(ink.manufacturerName).isEqualTo("HP")
            assertThat(ink.attributes).isEqualTo(mapOf("weight_g" to FeedValue("69", "g")))
            assertThat(ink.datasheetUrl).isEqualTo("http://objects.icecat.biz/b.pdf")
        }

        @Test
        fun `an entity in the file cannot read ours or expand into memory`(@org.junit.jupiter.api.io.TempDir dir: File) {
            val secret = File(dir, "secret.txt").apply { writeText("TOP-SECRET") }
            val read = """<!DOCTYPE ICECAT-interface [<!ENTITY x SYSTEM "${secret.toURI()}">]>"""
            val bomb = """<!DOCTYPE ICECAT-interface [<!ENTITY a "aaaaaaaaaa"><!ENTITY b "&a;&a;&a;&a;"><!ENTITY x "&b;&b;&b;&b;">]>"""
            listOf(read, bomb).forEach { doctype ->
                val result = mapper.mapXml(xml(doctype, title = if (doctype == bomb) "&x;" else "plain"))
                assertThat(result.products).isEmpty()
                assertThat(result.errors.toString()).doesNotContain("TOP-SECRET")
            }
        }
    }

    @Nested
    inner class Gudid {
        @Test
        fun `maps a device at registry precedence, and takes only a true as a statement`() {
            val json = """
                {"gudid":{"device":{"deviceCommDistributionStatus":"Not in Commercial Distribution",
                 "identifiers":{"identifier":[{"deviceId":"08717648200274","deviceIdType":"Primary","deviceIdIssuingAgency":"GS1"}]},
                 "brandName":"XIENCE ALPINE","versionModelNumber":"1145350-28","catalogNumber":null,"companyName":"ABBOTT VASCULAR INC.",
                 "deviceDescription":"Coronary Stent 3.50 mm","singleUse":true,"labeledNoNRL":false,"MRISafetyStatus":"MR Conditional","rx":true,"otc":false,
                 "productCodes":{"fdaProductCode":[{"productCode":"NIQ"}]},"sterilization":{"deviceSterile":true},
                 "deviceSizes":{"deviceSize":[{"sizeType":"Length","size":{"unit":"Millimeter","value":"28"},"sizeText":null},
                   {"sizeType":"Device Size Text, specify","size":{"unit":"","value":""},"sizeText":""}]}}},"productCodes":[]}
            """.trimIndent()
            val result = GudidMapper().mapJson(json.toByteArray())
            val stent = result.products.single()

            assertThat(result.provenance).isEqualTo(Provenance.CERT_REGISTRY)
            assertThat(stent.mpn).isEqualTo("1145350-28")
            assertThat(stent.gtin).isEqualTo("08717648200274")
            assertThat(stent.classCode).isEqualTo("NIQ")
            assertThat(stent.lifecycle).isEqualTo(FeedLifecycle.OBSOLETE)
            assertThat(stent.attributes.keys).containsExactlyInAnyOrder("single_use", "sterile", "prescription_only", "mri_safety")
            // What a length means depends on the class, so it waits for a person; the empty size is nothing.
            assertThat(stent.unmappedFeatures).containsExactly(UnmappedFeature("Length", "28", "Millimeter", "Length"))
        }

        @Test
        fun `an unknown device is an error at registry precedence`() {
            val result = GudidMapper().mapJson("""{"error":"No device found for DI 99999999999"}""".toByteArray())
            assertThat(result.errors.single()).contains("No device found")
            assertThat(result.provenance).isEqualTo(Provenance.CERT_REGISTRY)
        }

        @Test
        fun `reads the release files for the labelers asked for`() {
            val device = "PrimaryDI|deviceCommDistributionStatus|brandName|versionModelNumber|catalogNumber|companyName|deviceDescription|singleUse|MRISafetyStatus|deviceSterile\n" +
                "07630031760326|In Commercial Distribution|n!ce|Milling|010.7179|Institut Straumann AG|ZirconiaLT 20mm|true|Labeling does not contain MRI Safety Information|\n" +
                "00000000000001|In Commercial Distribution|Other|X|Y|Somebody Else|Z|||\n" +
                "broken|row\n" +
                "+H1234|In Commercial Distribution|b|||Institut Straumann AG|no number|||\n"
            val result = GudidMapper(mapOf("Height" to FeatureMapping("height_mm"))).mapRelease(GudidMapper.Release(
                device = StringReader(device),
                identifiers = StringReader("PrimaryDI|deviceId|deviceIdType|deviceIdIssuingAgency\n07630031760326|07630031760326|Primary|GS1\n07630031760326|17630031760323|Unit of Use|HIBCC\n"),
                deviceSizes = StringReader("PrimaryDI|sizeType|size (Unit)|size (Value)|sizeText\n07630031760326|Height|Millimeter|20|\n00000000000001|Height|Millimeter|9|\n"),
            )) { it["companyName"] == "Institut Straumann AG" }

            val blank = result.products.single()
            assertThat(blank.mpn).isEqualTo("010.7179")
            assertThat(blank.gtin).describedAs("leading zero kept").isEqualTo("07630031760326")
            assertThat(blank.attributes).isEqualTo(mapOf("single_use" to FeedValue("true", null), "height_mm" to FeedValue("20", "Millimeter")))
            assertThat(blank.lifecycle).isEqualTo(FeedLifecycle.ACTIVE)
            assertThat(result.errors).hasSize(2)
        }
    }

    @Test
    fun `a BMEcat update is not a full catalog, and its value codes are staged too`() {
        val xml = """<BMECAT><T_UPDATE_PRODUCTS prev_version="1"><PRODUCT><SUPPLIER_PID>A1</SUPPLIER_PID><PRODUCT_FEATURES>
            <FEATURE><FNAME>EF1</FNAME><FVALUE>EV000123</FVALUE></FEATURE></PRODUCT_FEATURES></PRODUCT></T_UPDATE_PRODUCTS></BMECAT>"""
        val result = BMEcatMapper(mapOf("EF1" to FeatureMapping("material", "text"))).map(xml.toByteArray())
        assertThat(result.complete).isFalse()
        assertThat(result.products.single().attributes).isEmpty()
        assertThat(result.stagingList).containsExactly("EF1" to 1)
    }
}
