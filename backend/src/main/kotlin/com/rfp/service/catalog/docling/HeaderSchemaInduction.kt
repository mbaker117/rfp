package com.rfp.service.catalog.docling

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory

/**
 * Header schema induction (spec §4.2 A3).
 *
 * > *"Per extracted table: header schema induction — map column headers to `attribute_def`s via a header lexicon
 * > (exact/synonym match) and, only for unmapped headers, one LLM call proposing a mapping (human confirms once
 * > per catalog; mapping is then cached for the whole document)."*
 *
 * Three things in that sentence are doing work, and each is a cost decision:
 *
 * - **Lexicon first.** Most headers in an electrical catalog are the same fifty words. Asking a model about
 *   "Rated Current (A)" is paying for an answer already known.
 * - **Only for unmapped headers.** Not per table and not per row — per *distinct unmapped header string*.
 * - **Cached for the whole document.** A 200-page catalog repeats its header row on every page; without the
 *   cache that is 200 identical calls, which is how a cheap tier becomes an expensive one.
 */
class HeaderSchemaInduction(
    /** Normalised header text to local attribute name. Grows as a human confirms proposals. */
    private val lexicon: Map<String, String> = DEFAULT_LEXICON,
    /** Proposes a mapping for headers the lexicon does not cover; null means no model call is made. */
    private val proposer: HeaderMappingProposer? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper()

    /** One header column, and what it was decided to mean. */
    data class MappedColumn(
        val column: Int,
        val header: String,
        /** Null when nothing could map it; the column's values are then not extracted rather than guessed. */
        val attribute: String?,
        val source: Source,
    ) {
        enum class Source { LEXICON, PROPOSED, IDENTITY, UNMAPPED }
    }

    /** A candidate record: one table row, with an anchor per value (rule 4). */
    data class CandidateRecord(
        val values: Map<String, AnchoredValue>,
        val page: Int,
        val tableId: String,
        val row: Int,
    )

    data class AnchoredValue(val text: String, val anchorJson: String, val sourceSpan: String)

    data class Induction(
        val columns: List<MappedColumn>,
        val records: List<CandidateRecord>,
        /** Distinct headers nothing could map, for the staging list a human confirms once per catalog. */
        val unmappedHeaders: List<String>,
    )

    /**
     * Maps [tables]' headers once and turns their rows into candidate records.
     *
     * The mapping is resolved across the whole document rather than per table, which is what the spec means by
     * *"cached for the whole document"*.
     */
    fun induce(tables: List<ParsedTable>): Induction {
        val distinctHeaders = tables.flatMap { it.headers().values }
            .map { normalize(it) }
            .filter { it.isNotBlank() }
            .distinct()

        val resolved = mutableMapOf<String, Pair<String?, MappedColumn.Source>>()
        val unmapped = mutableListOf<String>()

        distinctHeaders.forEach { header ->
            val fromLexicon = lexicon[header]
            when {
                fromLexicon != null -> resolved[header] = fromLexicon to MappedColumn.Source.LEXICON
                IDENTITY_HEADERS.any { header.contains(it) } ->
                    // Identity columns are not attributes — AttributeSchemaService removes item_no and mpn defs
                    // — but they must still be read, so they map to themselves and are labelled as identity.
                    resolved[header] = identityNameFor(header) to MappedColumn.Source.IDENTITY
                else -> unmapped += header
            }
        }

        // One call for all of them together, not one per header: the model sees the whole header row, which is
        // also the context that makes an ambiguous header readable.
        val mappingProposer = proposer
        if (unmapped.isNotEmpty() && mappingProposer != null) {
            val proposals = runCatching { mappingProposer.propose(unmapped) }
                .onFailure { log.warn("Header mapping proposal failed: {}", it.message) }
                .getOrDefault(emptyMap())
            proposals.forEach { (header, attribute) ->
                val key = normalize(header)
                if (key in unmapped && attribute.isNotBlank()) {
                    resolved[key] = normalizeAttribute(attribute) to MappedColumn.Source.PROPOSED
                }
            }
        }

        val stillUnmapped = unmapped.filterNot { it in resolved }

        val columns = mutableListOf<MappedColumn>()
        val records = mutableListOf<CandidateRecord>()

        tables.forEach { table ->
            val headers = table.headers()
            val columnMapping = headers.mapValues { (_, header) ->
                val key = normalize(header)
                resolved[key] ?: (null to MappedColumn.Source.UNMAPPED)
            }
            headers.forEach { (column, header) ->
                val (attribute, source) = columnMapping.getValue(column)
                columns += MappedColumn(column, header, attribute, source)
            }

            table.bodyRows().forEach { (rowIndex, cellsByColumn) ->
                val values = cellsByColumn.mapNotNull { (column, cell) ->
                    val attribute = columnMapping[column]?.first ?: return@mapNotNull null
                    if (cell.text.isBlank()) return@mapNotNull null
                    attribute to AnchoredValue(
                        text = cell.text,
                        anchorJson = anchorJson(table, cell),
                        sourceSpan = cell.text,
                    )
                }.toMap()
                // A row that mapped nothing is not a record. Emitting it would add a product with no attributes,
                // which looks like a parse success and is a parse failure.
                if (values.isNotEmpty()) {
                    records += CandidateRecord(values, table.page, table.tableId, rowIndex)
                }
            }
        }

        return Induction(columns.distinctBy { it.column to it.header }, records, stillUnmapped)
    }

    /** `{page, table_id, row, bbox}` — the shape `/contracts/tender-line.schema.json` defines for an anchor. */
    private fun anchorJson(table: ParsedTable, cell: TableCell): String {
        val node = mapper.createObjectNode()
        node.put("page", table.page)
        node.put("table_id", table.tableId)
        node.put("row", cell.row)
        cell.bbox?.let { box -> node.putArray("bbox").apply { box.forEach { add(it) } } }
        return mapper.writeValueAsString(node)
    }

    private fun normalize(header: String) =
        header.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun normalizeAttribute(name: String) =
        name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    private fun identityNameFor(header: String) = when {
        header.contains("mpn") || header.contains("part") || header.contains("order") -> "mpn"
        else -> "item_no"
    }

    companion object {
        /**
         * The headers an electrical or mechanical catalog actually uses. Deliberately short: a lexicon that
         * guesses is worse than one that defers, because a wrong mapping files a real value under the wrong
         * attribute and nothing downstream can tell.
         */
        val DEFAULT_LEXICON: Map<String, String> = mapOf(
            "rated current a" to "rated_current_a",
            "rated current" to "rated_current_a",
            "current a" to "rated_current_a",
            "in a" to "rated_current_a",
            "poles" to "poles",
            "no of poles" to "poles",
            "number of poles" to "poles",
            "breaking capacity ka" to "breaking_capacity_ka",
            "icu ka" to "breaking_capacity_ka",
            "icu" to "breaking_capacity_ka",
            "ics ka" to "ics_ka",
            "voltage v" to "voltage_v",
            "rated voltage" to "voltage_v",
            "ue v" to "voltage_v",
            "power w" to "power_w",
            "power kw" to "power_kw",
            "output kw" to "power_kw",
            "ip rating" to "ip_rating",
            "ip" to "ip_rating",
            "protection degree" to "ip_rating",
            "frequency hz" to "frequency_hz",
            "weight kg" to "weight_kg",
            "frame size" to "frame_size_a",
            "insulation class" to "insulation_class",
            "efficiency class" to "efficiency_class",
            "cross section mm2" to "cross_section_mm2",
            "cores" to "cores",
            "colour temperature k" to "colour_temperature_k",
            "cct k" to "colour_temperature_k",
            "luminous flux lm" to "luminous_flux_lm",
        )

        /** Headers that identify the product rather than describe it. */
        val IDENTITY_HEADERS = listOf("item no", "item number", "catalogue", "catalog", "order code", "mpn", "part no", "part number", "reference")
    }
}

/**
 * Proposes attribute names for headers the lexicon does not cover (§4.2 A3's single LLM call).
 *
 * Returns header-to-attribute for whatever it can map and omits the rest. An omission is the right answer for a
 * header nobody can interpret — a guess becomes a `feed`- or `llm_parse`-provenance value filed under the wrong
 * attribute, which nothing downstream can detect.
 */
fun interface HeaderMappingProposer {
    fun propose(headers: List<String>): Map<String, String>
}
