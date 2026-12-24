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
import java.io.IOException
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
    /** `[x0, y0, x1, y1]` in PDF points, bottom-left origin whatever Docling reported — the crop renderer's input. */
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
    /**
     * Pages holding a table Docling found but could not structure. TableFormer stops at 1,024 decode steps, and a
     * dense catalog page (60 rows by 13 columns) exceeds that; Docling then returns the whole table as one cell.
     * Such a table is dropped here, because a "cell" the size of the page is not a cell anchor.
     */
    val unstructuredPages: Set<Int> = emptySet(),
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
open class DoclingClient(
    @Value("\${rfp.docling.base-url:}") private val baseUrl: String = "",
    @Value("\${rfp.docling.timeout-seconds:900}") private val timeoutSeconds: Long = 900,
    private val pollIntervalMs: Long = 250,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper()

    // Per request, not per document: conversion is polled, so no single call waits for a whole one.
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Which TableFormer model reads the tables. Neither is better on every page: ACCURATE keeps rows apart far more
     * often (70 of 71 products on one measured page), but runs into its decode limit sooner on a dense page, where
     * FAST still returns cells.
     */
    enum class TableMode { ACCURATE, FAST }

    open val configured: Boolean get() = baseUrl.isNotBlank()

    /**
     * Converts [bytes] and returns its tables with cell anchors.
     *
     * Uses the asynchronous API: `/v1/convert/file` answers 504 after 120 seconds (`DOCLING_SERVE_MAX_SYNC_WAIT`),
     * and a dense catalog page alone takes 30-45 seconds on a CPU, so the synchronous call fails on any real
     * catalog however long this client is prepared to wait.
     *
     * Returns a result carrying an error rather than throwing: §4.1 routes to Docling *first* and falls back to a
     * cheaper path, so a Docling outage should cost table structure, not the whole import.
     */
    open fun convert(bytes: ByteArray, filename: String, mode: TableMode = TableMode.ACCURATE): DoclingResult {
        if (!configured) return failed("rfp.docling.base-url is not set; T3 table parsing is unavailable")
        return try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            val taskId = mapper.readTree(send(submission(bytes, filename, mode))).path("task_id").asTextOrNull()
                ?: return failed("Docling accepted the document but returned no task_id")
            var result: DoclingResult? = null
            while (result == null) {
                val status = mapper.readTree(send(get("/v1/status/poll/$taskId?wait=$POLL_WAIT_SECONDS")))
                when (status.path("task_status").asTextOrNull()) {
                    "success" -> result = parse(send(get("/v1/result/$taskId")))
                    "failure" -> result = failed("Docling could not convert the document: " +
                        (status.path("error_message").asTextOrNull() ?: "no reason given"))
                }
                if (result == null && System.nanoTime() > deadline) {
                    result = failed("Docling did not finish within $timeoutSeconds seconds (rfp.docling.timeout-seconds)")
                }
                // `wait` long-polls, but a server that ignores it would otherwise be hit in a tight loop.
                if (result == null) Thread.sleep(pollIntervalMs)
            }
            result
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            failed("Docling call was interrupted")
        } catch (e: Exception) {
            // Including a timeout. The caller falls back; it must not see an exception from an optional tier.
            failed("Docling call failed: ${e.message}")
        }
    }

    private fun submission(bytes: ByteArray, filename: String, mode: TableMode): Request {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("files", filename, bytes.toRequestBody(PDF.toMediaType()))
            // Cell boundaries are the reason Docling is here at all (§4.2 A3's anchors), so the structure
            // options that produce them are not optional.
            .addFormDataPart("to_formats", "json")
            .addFormDataPart("do_table_structure", "true")
            .addFormDataPart("table_mode", mode.name.lowercase())
            .addFormDataPart("do_ocr", "false")
            .addFormDataPart("include_images", "false")
            .build()
        return Request.Builder().url(url("/v1/convert/file/async")).post(body).build()
    }

    private fun get(path: String) = Request.Builder().url(url(path)).get().build()

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun send(request: Request): String = http.newCall(request).execute().use { response ->
        val text = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${text.take(300)}")
        text
    }

    private fun failed(reason: String) = DoclingResult(emptyList(), "", 0, reason)

    internal fun parse(json: String): DoclingResult = try {
        val root = mapper.readTree(json)
        val document = root.path("document").takeIf { !it.isMissingNode } ?: root
        val content = document.path("json_content").takeIf { !it.isMissingNode } ?: document

        val heights = content.path("pages").properties().associate { (number, page) ->
            number.toIntOrNull() to page.path("size").path("height").asDoubleOrNull()
        }
        val (tables, unstructured) = content.path("tables")
            .mapIndexedNotNull { index, table -> tableFrom(table, index, heights) }
            .partition { it.cells.size > 1 }
        DoclingResult(
            tables = tables,
            unstructuredPages = unstructured.map { it.page }.toSet(),
            text = content.path("texts").mapNotNull { it.path("text").asTextOrNull() }.joinToString("\n"),
            pages = content.path("pages").size(),
        )
    } catch (e: Exception) {
        log.warn("Could not read Docling's response: {}", e.message)
        DoclingResult(emptyList(), "", 0, "Unreadable Docling response: ${e.message}")
    }

    private fun tableFrom(table: JsonNode, index: Int, pageHeights: Map<Int?, Double?>): ParsedTable? {
        val data = table.path("data")
        val provenance = table.path("prov").firstOrNull()
        val page = provenance?.path("page_no")?.takeIf { it.isInt }?.asInt() ?: 1
        val cells = data.path("table_cells").mapNotNull { cellFrom(it, pageHeights[page]) }
        if (cells.isEmpty()) return null

        return ParsedTable(
            tableId = table.path("self_ref").asTextOrNull()?.substringAfterLast('/')?.let { "t$it" } ?: "t$index",
            page = page,
            rows = data.path("num_rows").takeIf { it.isInt }?.asInt() ?: (cells.maxOf { it.row } + 1),
            columns = data.path("num_cols").takeIf { it.isInt }?.asInt() ?: (cells.maxOf { it.column } + 1),
            cells = cells,
        )
    }

    private fun cellFrom(cell: JsonNode, pageHeight: Double?): TableCell? {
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
            bbox = cell.path("bbox").takeIf { it.isObject }?.let { bboxFrom(it, pageHeight) },
        )
    }

    /**
     * The cell's box as the crop renderer wants it: `[x0, y0, x1, y1]`, measured from the bottom-left.
     *
     * Docling states the origin per box, and it differs within one document: a table's own `prov` box is
     * BOTTOMLEFT while its cells are TOPLEFT. Reading a TOPLEFT box as BOTTOMLEFT crops the mirrored band of the
     * page, which is a plausible-looking picture of the wrong rows. A TOPLEFT box on a page of unknown height
     * cannot be converted, so it yields no box rather than that wrong one.
     */
    private fun bboxFrom(box: JsonNode, pageHeight: Double?): List<Double>? {
        val l = box.path("l").asDoubleOrNull() ?: return null
        val t = box.path("t").asDoubleOrNull() ?: return null
        val r = box.path("r").asDoubleOrNull() ?: return null
        val b = box.path("b").asDoubleOrNull() ?: return null
        val (y0, y1) = if (box.path("coord_origin").asTextOrNull() == "TOPLEFT") {
            val height = pageHeight ?: return null
            height - b to height - t
        } else {
            b to t
        }
        return listOf(l, minOf(y0, y1), r, maxOf(y0, y1))
    }

    private fun JsonNode.asTextOrNull(): String? = takeIf { it.isTextual }?.asText()
    private fun JsonNode.asDoubleOrNull(): Double? = takeIf { it.isNumber }?.asDouble()

    private companion object {
        const val PDF = "application/pdf"
        const val POLL_WAIT_SECONDS = 5
    }
}
