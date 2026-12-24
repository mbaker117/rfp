package com.rfp.contracts

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * The contracts in `/contracts` are a pipeline stage, not documentation (§8.2: validate every response, repair
 * once, then fall back and flag). A schema that does not parse, or that accepts output the spec forbids, is
 * worse than none — it would pass bad lines through while looking like a gate.
 *
 * So this test does three things: parses each schema, validates the spec's own Appendix A examples against it,
 * and checks that the rules the schemas exist to enforce still bite.
 */
class ContractSchemaTest {

    private val mapper = ObjectMapper()

    private companion object {
        /** The `$id` base the contracts declare; mapped onto the directory so refs resolve offline. */
        const val ID_PREFIX = "https://specta.local/contracts/"
    }

    /** `/contracts` sits at the repo root, as §13A names it; tests run from `backend/`. */
    private val contractsDir: Path = sequenceOf(Path.of("../contracts"), Path.of("contracts"))
        .firstOrNull { Files.isDirectory(it) }
        ?: error("Cannot find /contracts relative to ${Path.of("").toAbsolutePath()}")

    /**
     * The contracts reference each other by `$id` (product.schema.json reuses TenderLine's source anchor), so a
     * loader has to map the `$id` prefix onto this directory. Without the mapping the validator would try to
     * fetch `https://specta.local/...` over the network — which is also the check that no schema has drifted to
     * a `$ref` we cannot resolve offline.
     */
    private fun schema(name: String): JsonSchema {
        val dirUri = contractsDir.toUri().toString()
        val factory = JsonSchemaFactory
            .builder(JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012))
            .schemaMappers { it.mapPrefix(ID_PREFIX, dirUri) }
            .build()
        return factory.getSchema(SchemaLocation.of(ID_PREFIX + name), SchemaValidatorsConfig())
    }

    private fun json(text: String): JsonNode = mapper.readTree(text)

    private fun errorsFor(name: String, document: String): List<String> =
        schema(name).validate(json(document)).map { it.message }

    // ------------------------------------------------------------- the files

    @Test
    fun `every contract in the directory is a parseable draft 2020-12 schema`() {
        val files = Files.list(contractsDir).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".schema.json") }.toList()
        }

        assertThat(files).isNotEmpty()
        files.forEach { file ->
            val node = mapper.readTree(file.toFile())
            assertThat(node.path("\$schema").asText())
                .describedAs("%s declares its draft", file.fileName)
                .isEqualTo("https://json-schema.org/draft/2020-12/schema")
            assertThat(node.path("title").asText()).describedAs("%s has a title", file.fileName).isNotBlank()
            schema(file.fileName.toString())   // throws if the schema itself is malformed
        }
    }

    @Test
    fun `the three contracts the spec names are present`() {
        assertThat(contractsDir.resolve("tender-line.schema.json")).exists()
        assertThat(contractsDir.resolve("product.schema.json")).exists()
        assertThat(contractsDir.resolve("compliance-verdict.schema.json")).exists()
    }

    // ------------------------------------------- the spec's own examples validate

    @Test
    fun `the Appendix A TenderLine example validates`() {
        val example = """
            {
              "line_no": "3.2.14",
              "source": {"page": 17, "table_id": "t3", "row": 6, "bbox": [72,388,540,412]},
              "raw_text": "Supply MCCB 4P 63A 25kA IP54 as Schneider NSX or approved equal - Qty 24 No.",
              "description": "MCCB, 4-pole, 63 A, 25 kA, IP54",
              "qty": {"value": 24, "unit": "No.", "confidence": 0.98, "source_span": "Qty 24 No."},
              "brand_mentions": [{"brand": "Schneider", "series": "NSX", "equal_allowed": true}],
              "standards": ["IEC 60947-2"],
              "attributes": [
                {"name": "poles", "value": 4, "unit": null, "confidence": 0.97, "source_span": "4P"},
                {"name": "rated_current", "value": 63, "unit": "A", "confidence": 0.97, "source_span": "63A"},
                {"name": "breaking_capacity_icu", "value": 25, "unit": "kA", "confidence": 0.95,
                 "source_span": "25kA", "comparator": "gte"},
                {"name": "ip_rating", "value": "IP54", "confidence": 0.95, "source_span": "IP54"}
              ],
              "class_guess": {"system": "ETIM", "code": "EC00xxxx", "confidence": 0.92},
              "inherit_from": null, "composite": false, "skip_record": null,
              "requires_human_review": false
            }
        """.trimIndent()

        assertThat(errorsFor("tender-line.schema.json", example)).isEmpty()
    }

    @Test
    fun `the Appendix A ComplianceVerdict example validates`() {
        val example = """
            {
              "line_id": 8812, "product_id": 40213,
              "attribute_results": [
                {"attr": "poles", "required": "4", "offered": "4", "verdict": "COMPLIANT"},
                {"attr": "breaking_capacity_icu", "required": ">=25 kA", "offered": "36 kA", "verdict": "COMPLIANT"},
                {"attr": "ip_rating", "required": ">=IP54", "offered": null,
                 "verdict": "UNVERIFIABLE", "cause": "product_missing_attr"}
              ],
              "line_verdict": "UNVERIFIABLE",
              "staleness_note": null,
              "engine_version": "m4-1.0"
            }
        """.trimIndent()

        assertThat(errorsFor("compliance-verdict.schema.json", example)).isEmpty()
    }

    @Test
    fun `a spreadsheet-sourced line validates, because a BOQ arrives as cells`() {
        val example = """
            {
              "line_no": "14",
              "source": {"sheet": "BOQ-Electrical", "cell": "D14"},
              "raw_text": "كابل نحاس 4x16 مم2",
              "description": "Copper cable, 4x16 mm2",
              "attributes": [{"name": "cores", "value": 4, "confidence": 0.9, "source_span": "4x16"}],
              "requires_human_review": false
            }
        """.trimIndent()

        assertThat(errorsFor("tender-line.schema.json", example)).isEmpty()
    }

    @Test
    fun `a Product with provenance and an anchor validates`() {
        val example = """
            {
              "mpn": "C25B3TM250",
              "name": "ComPacT NSX250B MCCB 3P TM250D",
              "class": {"system": "ETIM", "code": "EC000123", "confidence": 0.99},
              "lifecycle": "active",
              "sellable": true,
              "attributes": [
                {"name": "poles", "value_num": 3, "provenance": "decoder", "confidence": 1.0},
                {"name": "rated_current", "value_num": 250, "unit": "A", "value_canonical": 250,
                 "provenance": "feed", "confidence": 1.0,
                 "source_document_id": 77, "source_anchor": {"page": 12, "bbox": [10,20,30,40]}},
                {"name": "ip_rating", "value_text": "IP40", "provenance": "llm_parse", "confidence": 0.82}
              ]
            }
        """.trimIndent()

        assertThat(errorsFor("product.schema.json", example)).isEmpty()
    }

    // --------------------------------------- the rules the schemas exist to enforce

    @Test
    fun `an extracted attribute without a source span is rejected`() {
        val noSpan = """
            {
              "line_no": "1", "source": {"page": 1}, "raw_text": "MCCB 63A",
              "attributes": [{"name": "rated_current", "value": 63, "unit": "A", "confidence": 0.9}],
              "requires_human_review": false
            }
        """.trimIndent()

        // §0 rule 4: a value with no span in the document is an inference, not an extraction.
        assertThat(errorsFor("tender-line.schema.json", noSpan))
            .anySatisfy { assertThat(it).contains("source_span") }
    }

    @Test
    fun `a Product carrying a price is not a Product`() {
        val withPrice = """
            {
              "mpn": "X1", "name": "Thing", "lifecycle": "active",
              "attributes": [],
              "price": 120.0
            }
        """.trimIndent()

        // Rule 9: price never enters a structure a prompt can reach. The schema refuses the field outright.
        assertThat(errorsFor("product.schema.json", withPrice))
            .anySatisfy { assertThat(it).contains("price") }
    }

    @Test
    fun `a product attribute without provenance is rejected`() {
        val noProvenance = """
            {
              "mpn": "X1", "name": "Thing", "lifecycle": "active",
              "attributes": [{"name": "poles", "value_num": 3, "confidence": 1.0}]
            }
        """.trimIndent()

        // Field-level precedence has nothing to read without it, so a lower-precedence write could overwrite
        // a human-verified value.
        assertThat(errorsFor("product.schema.json", noProvenance))
            .anySatisfy { assertThat(it).contains("provenance") }
    }

    @Test
    fun `an attribute the product does not state cannot be called compliant`() {
        val silentButCompliant = """
            {
              "line_id": 1, "product_id": 2, "line_verdict": "COMPLIANT", "engine_version": "m4-1.0",
              "attribute_results": [
                {"attr": "ip_rating", "required": ">=IP54", "offered": null, "verdict": "COMPLIANT"}
              ]
            }
        """.trimIndent()

        // A product that is silent about IP54 has not passed IP54.
        assertThat(errorsFor("compliance-verdict.schema.json", silentButCompliant)).isNotEmpty()
    }

    @Test
    fun `an unverifiable result must say why`() {
        val noCause = """
            {
              "line_id": 1, "product_id": 2, "line_verdict": "UNVERIFIABLE", "engine_version": "m4-1.0",
              "attribute_results": [
                {"attr": "ip_rating", "required": ">=IP54", "offered": null, "verdict": "UNVERIFIABLE"}
              ]
            }
        """.trimIndent()

        assertThat(errorsFor("compliance-verdict.schema.json", noCause))
            .anySatisfy { assertThat(it).contains("cause") }
    }

    @Test
    fun `a verdict without an engine version is rejected`() {
        val noEngine = """
            {"line_id": 1, "product_id": 2, "line_verdict": "COMPLIANT", "attribute_results": []}
        """.trimIndent()

        // §8.1 puts compliance in the code-only row: a verdict that cannot be reproduced cannot be defended.
        assertThat(errorsFor("compliance-verdict.schema.json", noEngine))
            .anySatisfy { assertThat(it).contains("engine_version") }
    }

    @Test
    fun `an invented class system is rejected`() {
        val madeUpSystem = """
            {
              "line_no": "1", "source": {"page": 1}, "raw_text": "x", "attributes": [],
              "class_guess": {"system": "MyOwnTaxonomy", "code": "abc", "confidence": 0.9},
              "requires_human_review": false
            }
        """.trimIndent()

        // §8.1 NEVER column: free-text class generation.
        assertThat(errorsFor("tender-line.schema.json", madeUpSystem)).isNotEmpty()
    }

    @Test
    fun `a confidence outside 0 to 1 is rejected`() {
        val percentNotFraction = """
            {
              "line_no": "1", "source": {"page": 1}, "raw_text": "MCCB",
              "attributes": [{"name": "poles", "value": 4, "confidence": 97, "source_span": "4P"}],
              "requires_human_review": false
            }
        """.trimIndent()

        assertThat(errorsFor("tender-line.schema.json", percentNotFraction)).isNotEmpty()
    }

    @Test
    fun `a line with neither a page nor a cell has no anchor and is rejected`() {
        val anchorless = """
            {"line_no": "1", "source": {}, "raw_text": "MCCB", "attributes": [], "requires_human_review": false}
        """.trimIndent()

        assertThat(errorsFor("tender-line.schema.json", anchorless)).isNotEmpty()
    }
}
