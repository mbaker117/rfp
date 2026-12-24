package com.rfp.service.catalog.docling

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * T3 table parsing with cell anchors (§4.2 A3).
 *
 * The first group runs against a small hand-written DoclingDocument; the last pins down what a running
 * docling-serve 1.43 was seen to do that the documentation did not lead us to expect.
 */
class DoclingParsingTest {

    private val client = DoclingClient(baseUrl = "http://localhost:5001")
    private val mapper = ObjectMapper()

    /** A two-column header over three data rows, as Docling reports a ruled catalog table. */
    private fun cell(row: Int, col: Int, text: String, header: Boolean = false, bbox: String? = null) = """
        {"start_row_offset_idx":$row,"end_row_offset_idx":${row + 1},
         "start_col_offset_idx":$col,"end_col_offset_idx":${col + 1},
         "text":"$text","column_header":$header,"row_header":false
         ${bbox?.let { ",\"bbox\":$it" } ?: ""}}
    """.trimIndent()

    private val response = """
        {"document":{"json_content":{
          "pages":{"1":{}},
          "texts":[{"text":"SCHNEIDER COMPACT NSX RANGE"}],
          "tables":[{
            "self_ref":"#/tables/0",
            "prov":[{"page_no":7}],
            "data":{
              "num_rows":4,"num_cols":3,
              "table_cells":[
                ${cell(0, 0, "Order Code", header = true)},
                ${cell(0, 1, "Rated Current (A)", header = true)},
                ${cell(0, 2, "Shelf Location", header = true)},
                ${cell(1, 0, "C25B3TM250", bbox = """{"l":72.0,"t":388.0,"r":180.0,"b":372.0}""")},
                ${cell(1, 1, "250", bbox = """{"l":190.0,"t":388.0,"r":260.0,"b":372.0}""")},
                ${cell(1, 2, "A-14-3")},
                ${cell(2, 0, "C16N3TM160")},
                ${cell(2, 1, "160")},
                ${cell(3, 0, "")},
                ${cell(3, 1, "")}
              ]
            }
          }]
        }}}
    """.trimIndent()

    // ------------------------------------------------------------- the mapping

    @Test
    fun `tables, pages and cells come through with their anchors`() {
        val result = client.parse(response)

        assertThat(result.ok).isTrue()
        val table = result.tables.single()
        assertThat(table.page).isEqualTo(7)
        assertThat(table.tableId).isEqualTo("t0")
        assertThat(table.headers()).containsEntry(0, "Order Code").containsEntry(1, "Rated Current (A)")
        assertThat(table.bodyRows()).hasSize(3)
        assertThat(result.text).contains("SCHNEIDER COMPACT NSX RANGE")
    }

    @Test
    fun `a bbox is reordered to the crop renderer's x0 y0 x1 y1`() {
        val cell = client.parse(response).tables.single().cells.first { it.text == "C25B3TM250" }

        // Docling's "t" is the top edge and "b" the bottom in a bottom-left origin. Passing them through in
        // Docling's order would give y0 > y1 and crop the wrong band — or nothing at all.
        assertThat(cell.bbox).containsExactly(72.0, 372.0, 180.0, 388.0)
    }

    @Test
    fun `a malformed response degrades to no tables rather than throwing`() {
        // Docling is a separate service on its own release cycle; a schema change must cost table structure,
        // not an exception in the middle of an import.
        assertThat(client.parse("{}").tables).isEmpty()
        assertThat(client.parse("not json").ok).isFalse()
        assertThat(client.parse("""{"document":{"json_content":{"tables":[{"data":{}}]}}}""").tables).isEmpty()
    }

    @Test
    fun `an unconfigured client reaches nothing and says so`() {
        // No hosted default: a catalog must never leave Specta infrastructure, so a missing base URL has to
        // fail rather than silently find someone else's parser.
        val result = DoclingClient(baseUrl = "").convert("pdf".toByteArray(), "x.pdf")

        assertThat(result.ok).isFalse()
        assertThat(result.error).contains("not set")
        assertThat(DoclingClient(baseUrl = "").configured).isFalse()
    }

    // ------------------------------------------------- header schema induction

    @Test
    fun `a known header maps from the lexicon without a model call`() {
        var asked = false
        val induction = HeaderSchemaInduction(proposer = { asked = true; emptyMap() })
            .induce(client.parse(response).tables)

        val current = induction.columns.single { it.header == "Rated Current (A)" }
        assertThat(current.attribute).isEqualTo("rated_current_a")
        assertThat(current.source).isEqualTo(HeaderSchemaInduction.MappedColumn.Source.LEXICON)
        // "Shelf Location" is unmapped, so a call happens — but not for the header the lexicon already knew.
        assertThat(asked).isTrue()
    }

    @Test
    fun `an identity column is read but marked as identity, not as an attribute`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        val code = induction.columns.single { it.header == "Order Code" }
        assertThat(code.attribute).isEqualTo("mpn")
        assertThat(code.source).isEqualTo(HeaderSchemaInduction.MappedColumn.Source.IDENTITY)
    }

    @Test
    fun `an unmapped header is staged rather than guessed`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        // A wrong mapping files a real value under the wrong attribute and nothing downstream can tell, so
        // deferring beats guessing.
        assertThat(induction.unmappedHeaders).containsExactly("shelf location")
        assertThat(induction.columns.single { it.header == "Shelf Location" }.attribute).isNull()
    }

    @Test
    fun `the proposer is asked once for all unmapped headers together`() {
        val asked = mutableListOf<List<String>>()
        val induction = HeaderSchemaInduction(proposer = { headers ->
            asked += headers
            mapOf("shelf location" to "Warehouse Bay")
        }).induce(client.parse(response).tables)

        // One call, not one per header and certainly not one per page: a 200-page catalog repeats its header row
        // on every page, and that is how a cheap tier becomes an expensive one.
        assertThat(asked).hasSize(1)
        assertThat(asked.single()).containsExactly("shelf location")
        assertThat(induction.columns.single { it.header == "Shelf Location" }.attribute).isEqualTo("warehouse_bay")
    }

    @Test
    fun `a failing proposer leaves the headers unmapped instead of failing the import`() {
        val induction = HeaderSchemaInduction(proposer = { error("model unavailable") })
            .induce(client.parse(response).tables)

        assertThat(induction.unmappedHeaders).isNotEmpty()
        assertThat(induction.records).describedAs("the mapped columns still produce records").isNotEmpty()
    }

    // --------------------------------------------------------------- records

    @Test
    fun `each row becomes a record whose every value carries an anchor`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        val first = induction.records.first()
        assertThat(first.page).isEqualTo(7)
        assertThat(first.tableId).isEqualTo("t0")
        assertThat(first.values.keys).contains("mpn", "rated_current_a")

        val anchor = mapper.readTree(first.values.getValue("rated_current_a").anchorJson)
        // Rule 4's shape, and what SourceCropRenderer consumes.
        assertThat(anchor.path("page").asInt()).isEqualTo(7)
        assertThat(anchor.path("table_id").asText()).isEqualTo("t0")
        assertThat(anchor.path("row").asInt()).isEqualTo(1)
        assertThat(anchor.path("bbox").size()).isEqualTo(4)
    }

    @Test
    fun `a value keeps its verbatim span`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        assertThat(induction.records.first().values.getValue("mpn").sourceSpan).isEqualTo("C25B3TM250")
    }

    @Test
    fun `a row that mapped nothing is not a record`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        // The blank row would otherwise become a product with no attributes, which looks like a parse success
        // and is a parse failure.
        assertThat(induction.records).hasSize(2)
        assertThat(induction.records.map { it.row }).containsExactly(1, 2)
    }

    @Test
    fun `a value in an unmapped column is not extracted`() {
        val induction = HeaderSchemaInduction().induce(client.parse(response).tables)

        assertThat(induction.records.first().values.values.map { it.text }).doesNotContain("A-14-3")
    }

    // ------------------------------------------- what a live docling-serve 1.43 does

    private fun liveTable(cells: String, page: Int = 1) = """
        {"document":{"json_content":{
          "pages":{"$page":{"size":{"width":535.5,"height":738.0},"page_no":$page}},
          "tables":[{"self_ref":"#/tables/0","prov":[{"page_no":$page}],"data":{"num_rows":2,"num_cols":1,"table_cells":[$cells]}}]}}}
    """.trimIndent()

    @Test
    fun `a box measured from the top is turned the right way up`() {
        val box = """{"l":485.0,"t":677.0,"r":500.0,"b":683.0,"coord_origin":"TOPLEFT"}"""
        val cells = client.parse(liveTable(cell(0, 0, "Item No.", header = true) + "," + cell(1, 0, "5K618", bbox = box))).tables.single().cells

        // 738 points high: 677 from the top is 61 from the bottom. Unconverted, the crop shows the top of the page.
        assertThat(cells.last().bbox).containsExactly(485.0, 55.0, 500.0, 61.0)
    }

    @Test
    fun `a box measured from the top of a page of unknown height is dropped, not guessed`() {
        val box = """{"l":485.0,"t":677.0,"r":500.0,"b":683.0,"coord_origin":"TOPLEFT"}"""
        val json = liveTable(cell(0, 0, "Item No.", header = true) + "," + cell(1, 0, "5K618", bbox = box))
            .replace(""""size":{"width":535.5,"height":738.0},""", "")
        assertThat(client.parse(json).tables.single().cells.last().bbox).isNull()
    }

    @Test
    fun `a table collapsed into one cell is reported as unstructured`() {
        val result = client.parse(liveTable(cell(0, 0, "1 /6 1,725 6XH64 1 /4 1,140 617L20"), page = 3))
        assertThat(result.ok).isTrue()
        assertThat(result.tables).isEmpty()
        assertThat(result.unstructuredPages).containsExactly(3)
    }

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)

    @Test
    fun `converts through the asynchronous API, because the synchronous one gives up after two minutes`() {
        MockWebServer().use { server ->
            server.enqueue(json("""{"task_id":"abc","task_status":"pending"}"""))
            server.enqueue(json("""{"task_id":"abc","task_status":"started"}"""))
            server.enqueue(json("""{"task_id":"abc","task_status":"success"}"""))
            server.enqueue(json(response))
            val result = DoclingClient(server.url("/").toString(), 30, pollIntervalMs = 1).convert("pdf".toByteArray(), "x.pdf")

            assertThat(result.error).isNull()
            assertThat(result.tables).hasSize(1)
            val submitted = server.takeRequest()
            assertThat(submitted.path).isEqualTo("/v1/convert/file/async")
            assertThat(submitted.body.readUtf8()).contains("table_mode").doesNotContain("table_structure_mode")
            assertThat(server.takeRequest().path).startsWith("/v1/status/poll/abc")
            server.takeRequest()
            assertThat(server.takeRequest().path).isEqualTo("/v1/result/abc")
        }
    }

    @Test
    fun `a failed, refused or endless conversion is an error result, never an exception`() {
        MockWebServer().use { server ->
            val client = DoclingClient(server.url("/").toString(), timeoutSeconds = 0, pollIntervalMs = 1)
            server.enqueue(json("""{"task_id":"abc"}"""))
            server.enqueue(json("""{"task_status":"failure","error_message":"bad xref"}"""))
            assertThat(client.convert(ByteArray(1), "x.pdf").error).contains("bad xref")

            server.enqueue(json("busy", 503))
            assertThat(client.convert(ByteArray(1), "x.pdf").error).contains("503")

            server.enqueue(json("""{"task_id":"abc"}"""))
            server.enqueue(json("""{"task_status":"started"}"""))
            assertThat(client.convert(ByteArray(1), "x.pdf").error).contains("did not finish")
        }
    }
}
