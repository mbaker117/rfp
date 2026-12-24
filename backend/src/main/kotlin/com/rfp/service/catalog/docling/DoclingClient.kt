package com.rfp.service.catalog.docling

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit

/** A table cell, with the anchor §4.2 A3 requires: `{page, table_id, row, cell}` and a bbox. */
data class TableCell(
    val row: Int,
    val column: Int,
    val text: String,
    /** True for a header cell, which is what header schema induction maps to an `attribute_def`. */
    val isHeader: Boolean,
    val rowSpan: Int = 1,
    val colSpan: Int = 1,
    /** `[x0, y0, x1, y1]` in PDF points, bottom-left origin — the crop renderer's input. */
    val bbox: List<Double>? = null,
)

data class ParsedTable(
    val tableId: String,
    val page: Int,
    val rows: Int,
    val columns: Int,
    val cells: List<TableCell>,
) {
    /** Header texts by column index, taken from whichever cells Docling marked as headers. */
    fun headers(): Map<Int, String> = cells.filter { it.isHeader && it.text.isNotBlank() }
        .groupBy { it.column }
        .mapValues { (_, group) -> group.sortedBy { it.row }.joinToString(" ") { it.text }.trim() }

    /** Body cells by row, headers excluded, each row keyed by column. */
    fun bodyRows(): Map<Int, Map<Int, TableCell>> = cells.filterNot { it.isHeader }
        .groupBy { it.row }
        .toSortedMap()
        .mapValues { (_, group) -> group.associateBy { it.column } }
}

data class DoclingResult(
    val tables: List<ParsedTable>,
    /** Non-table text, kept because prose specs live outside tables (§4.1 T3). */
    val text: String,
    val pages: Int,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null
}

/**
 * Client for a **self-hosted** Docling service (spec §4.2 A3: *"Docling first (self-hosted — catalogs never
 * leave Specta infrastructure, which our NDA/data-handling terms require; it also currently benchmarks at the
 * top for complex-table structure and outputs cell boundaries we use as anchors)"*).
 *
 * Self-hosted is the requirement, not a preference: a catalog sent to a third-party parsing cloud is a breach of
 * the data-handling terms whatever the parse quality. `docker-compose.yml` runs `docling-serve` beside the
 * database, and [baseUrl] points at it — there is deliberately no hosted default, so a misconfiguration fails to
 * reach anything rather than quietly reaching someone else's service.
 *
 * Docling is Python, so this is an HTTP boundary rather than a library call. The response is mapped tolerantly:
 * the field names below follow DoclingDocument v1, and a schema change should degrade to "no tables found"
 * rather than an exception in the middle of an import.
 */
@Service
class DoclingClient(
    @Value("\${rfp.docling.base-url:}") private val baseUrl: String = "",
    @Value("\${rfp.docling.timeout-seconds:300}") timeoutSeconds: Long = 300,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper()

    // A 200-page catalog takes minutes, not seconds; the read timeout has to cover a whole document.
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    val configured: Boolean get() = baseUrl.isNotBlank()

    /**
     * Converts [bytes] and returns its tables with cell anchors.
     *
     * Returns a result carrying an error rather than throwing: §4.1 routes to Docling *first* and falls back to a
     * cheaper path, so a Docling outage should cost table structure, not the whole import.
     */
    fun convert(bytes: ByteArray, filename: String): DoclingResult {
        if (!configured) {
            return DoclingResult(emptyList(), "", 0, "rfp.docling.base-url is not set; T3 table parsing is unavailable")
        }

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("files", filename, bytes.toRequestBody(PDF.toMediaType()))
            // Cell boundaries are the reason Docling is here at all (§4.2 A3's anchors), so the structure
            // options that produce them are not optional.
            .addFormDataPart("to_formats", "json")
            .addFormDataPart("do_table_structure", "true")
            .addFormDataPart("table_structure_mode", "accurate")
            .addFormDataPart("do_ocr", "false")
            .build()

        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/v1/convert/file")
            .post(body)
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    DoclingResult(emptyList(), "", 0, "Docling returned HTTP ${response.code}: ${text.take(300)}")
                } else {
                    parse(text)
                }
            }
        } catch (e: Exception) {
            // Including a timeout. The caller falls back; it must not see an exception from an optional tier.
            DoclingResult(emptyList(), "", 0, "Docling call failed: ${e.message}")
        }
    }

    internal fun parse(json: String): DoclingResult = try {
        val root = mapper.readTree(json)
        val document = root.path("document").takeIf { !it.isMissingNode } ?: root
        val content = document.path("json_content").takeIf { !it.isMissingNode } ?: document

        DoclingResult(
            tables = content.path("tables").mapIndexedNotNull { index, table -> tableFrom(table, index) },
            text = content.path("texts").mapNotNull { it.path("text").asTextOrNull() }.joinToString("\n"),
            pages = content.path("pages").let { if (it.isObject) it.size() else it.size() },
        )
    } catch (e: Exception) {
        log.warn("Could not read Docling's response: {}", e.message)
        DoclingResult(emptyList(), "", 0, "Unreadable Docling response: ${e.message}")
    }

    private fun tableFrom(table: JsonNode, index: Int): ParsedTable? {
        val data = table.path("data")
        val cells = data.path("table_cells").mapNotNull { cellFrom(it) }
        if (cells.isEmpty()) return null

        val provenance = table.path("prov").firstOrNull()
        return ParsedTable(
            tableId = table.path("self_ref").asTextOrNull()?.substringAfterLast('/')?.let { "t$it" } ?: "t$index",
            page = provenance?.path("page_no")?.takeIf { it.isInt }?.asInt() ?: 1,
            rows = data.path("num_rows").takeIf { it.isInt }?.asInt() ?: (cells.maxOf { it.row } + 1),
            columns = data.path("num_cols").takeIf { it.isInt }?.asInt() ?: (cells.maxOf { it.column } + 1),
            cells = cells,
        )
    }

    private fun cellFrom(cell: JsonNode): TableCell? {
        val row = cell.path("start_row_offset_idx").takeIf { it.isInt }?.asInt() ?: return null
        val column = cell.path("start_col_offset_idx").takeIf { it.isInt }?.asInt() ?: return null
        return TableCell(
            row = row,
            column = column,
            text = cell.path("text").asTextOrNull()?.trim().orEmpty(),
            // Either flag marks a header; Docling sets them separately for column and row headers.
            isHeader = cell.path("column_header").asBoolean(false) || cell.path("row_header").asBoolean(false),
            rowSpan = (cell.path("end_row_offset_idx").takeIf { it.isInt }?.asInt() ?: (row + 1)) - row,
            colSpan = (cell.path("end_col_offset_idx").takeIf { it.isInt }?.asInt() ?: (column + 1)) - column,
            bbox = cell.path("bbox").takeIf { it.isObject }?.let { box ->
                val l = box.path("l").asDoubleOrNull()
                val t = box.path("t").asDoubleOrNull()
                val r = box.path("r").asDoubleOrNull()
                val b = box.path("b").asDoubleOrNull()
                // Docling's "t" is the top edge and "b" the bottom in a bottom-left origin, so the crop
                // renderer's [x0, y0, x1, y1] wants b before t. Swapping them crops the wrong band.
                if (l != null && t != null && r != null && b != null) listOf(l, minOf(b, t), r, maxOf(b, t)) else null
            },
        )
    }

    private fun JsonNode.asTextOrNull(): String? = takeIf { it.isTextual }?.asText()
    private fun JsonNode.asDoubleOrNull(): Double? = takeIf { it.isNumber }?.asDouble()

    private companion object {
        const val PDF = "application/pdf"
    }
}
