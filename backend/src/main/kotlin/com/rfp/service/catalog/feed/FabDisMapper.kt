package com.rfp.service.catalog.feed

import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.util.CellReference
import org.apache.poi.util.XMLHelper
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable
import org.apache.poi.xssf.eventusermodel.XSSFReader
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler
import org.apache.poi.xssf.usermodel.XSSFComment
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream

/**
 * Maps a FAB-DIS workbook, the exchange format of the French electrical and building trades (§4.1 tier **T1**).
 *
 * One sheet per block, one row per product (or per product and media, or product and ETIM feature), joined on
 * brand and commercial reference. Written against a published 3.0 file and the 2.3 manual, whose sheets and a few
 * columns are named differently; both are read.
 *
 * - **Prices are read by nobody here.** `TARIF` is a public list price and `TARIFD` a confidential one, and §4.1
 *   lets only the distributor's own file state a price.
 * - **`STA` is lifecycle, not `sellable`.** A manufacturer ending a product does not say what the distributor stocks.
 * - ETIM values arrive without a unit. The unit belongs to the ETIM feature, so it comes from the mapping a person
 *   confirmed, and an unmapped feature is staged without one.
 *
 * Sheets are streamed: an ETIM block runs to a million rows, and the usual workbook model would hold them all.
 */
class FabDisMapper(private val featureLexicon: Map<String, FeatureMapping> = emptyMap()) {

    private data class Key(val brand: String, val reference: String)

    private class Draft {
        var name: String? = null
        var gtin: String? = null
        var lifecycle: FeedLifecycle? = null
        var datasheet: String? = null
        var classCode: String? = null
        /** Values per feature, in file order: a range is the same feature on two rows. */
        val features = linkedMapOf<String, MutableList<String>>()
    }

    fun map(xlsx: ByteArray): FeedResult {
        val header = mutableMapOf<String, String>()
        val drafts = linkedMapOf<Key, Draft>()
        val described = mutableSetOf<Key>()
        val errors = mutableListOf<String>()
        val withdrawn = linkedSetOf<Key>()
        var commerceSeen = false
        var unidentified = 0

        try {
            read(xlsx) { block, row ->
                fun key(brand: String = "MARQUE", reference: String = "REFCIALE") =
                    row[reference]?.let { Key(row[brand].orEmpty(), it) }
                when (block) {
                    "CARTOUCHE" -> row.forEach { (column, value) -> header.putIfAbsent(column, value) }
                    "COMMERCE" -> {
                        commerceSeen = true
                        val key = key()
                        if (key == null) unidentified++
                        else {
                            described += key
                            drafts.getOrPut(key, ::Draft).apply {
                                name = NAMES.firstNotNullOfOrNull { row[it] }
                                gtin = row["GTIN"] ?: row["GTIN13"]
                                lifecycle = lifecycleOf(row["STA"])
                            }
                        }
                    }
                    "MEDIA" -> if ((row["MTYP"] ?: row["TYPM"]) == DATASHEET) key()?.let { key ->
                        val draft = drafts.getOrPut(key, ::Draft)
                        // The download link first: the display link may be a web page rather than the file.
                        if (draft.datasheet == null) draft.datasheet = LINKS.firstNotNullOfOrNull { row[it].webLink() }
                    }
                    "ETIM" -> key()?.let { key ->
                        val draft = drafts.getOrPut(key, ::Draft)
                        row["ARTCLASSID"]?.let { draft.classCode = it }
                        val feature = row["FEATUREID"]
                        val value = row["FVALUE"]
                        // A feature with no value is one the manufacturer left unanswered, not a spec.
                        if (feature != null && value != null) draft.features.getOrPut(feature, ::mutableListOf) += value
                    }
                    "ARRET" -> key("MQEREFARRET", "REFARRET")?.let { withdrawn += it }
                }
            }
        } catch (e: Exception) {
            return FeedResult.failed("could not read the FAB-DIS workbook: ${e.message}")
        }
        if (!commerceSeen && drafts.isEmpty()) return FeedResult.failed("no FAB-DIS commerce block with products was found")
        if (unidentified > 0) errors += "$unidentified commerce row(s) have no REFCIALE and were skipped"
        val orphans = drafts.keys - described
        if (orphans.isNotEmpty()) {
            // Not invented into products: without a commerce row there is no name, status or identity to stand on.
            errors += "${orphans.size} reference(s) have media or ETIM rows but no commerce row, e.g. ${orphans.first().reference}"
        }

        return FeedResult(
            supplier = header["FABRICANT"] ?: header["CARMARQUE"],
            catalogId = null,
            catalogVersion = header["FABDISV"] ?: header["VERSION"],
            language = header["LANG"]?.lowercase(),
            products = drafts.filterKeys { it in described }.map { (key, draft) -> product(key, draft, key in withdrawn) },
            errors = errors,
            complete = (header["CARTYP"] ?: header["EDITION"])?.uppercase().let { it == null || it == "FULL" },
            withdrawn = withdrawn.map { it.reference },
        )
    }

    private fun product(key: Key, draft: Draft, withdrawn: Boolean): FeedProduct {
        val features = FeatureSorter(featureLexicon)
        draft.features.forEach { (code, values) -> features.add(code, joined(values.map(::plain))) }
        return FeedProduct(
            mpn = key.reference,
            manufacturerName = key.brand.clean(),
            name = draft.name,
            gtin = draft.gtin,
            classSystem = draft.classCode?.let { "ETIM" },
            classCode = draft.classCode,
            datasheetUrl = draft.datasheet,
            attributes = features.mapped,
            unmappedFeatures = features.unmapped,
            lifecycle = if (withdrawn) FeedLifecycle.OBSOLETE else draft.lifecycle,
        )
    }

    /** Two numbers under one feature are a range's limits, in either order; anything else repeated is a list. */
    private fun joined(values: List<String>): String {
        // The strict pattern, not whatever BigDecimal accepts: "1E999999999" is a valid BigDecimal and prints as a gigabyte.
        val numbers = values.filter { NUMBER.matches(it) }.map { it.toBigDecimal() }
        return if (values.size == 2 && numbers.size == 2) "${numbers.min().toPlainString()}-${numbers.max().toPlainString()}"
        else values.distinct().joinToString(", ")
    }

    /**
     * The file declares its decimal mark (`DECSEP`), but a published file declares a comma and writes `1100.0`, so
     * the value decides. Nothing is ambiguous: the format forbids thousands separators.
     */
    private fun plain(value: String): String =
        if (NUMBER.matches(value)) value.replace(',', '.').toBigDecimal().stripTrailingZeros().toPlainString() else value

    /** Active, end of life announced, deleted. An unknown code says nothing. */
    private fun lifecycleOf(status: String?) = when (status?.uppercase()) {
        "A" -> FeedLifecycle.ACTIVE
        "F" -> FeedLifecycle.ENDING
        "S" -> FeedLifecycle.OBSOLETE
        else -> null
    }

    /** Calls [onRow] with each row's non-blank cells by column name, for every block this mapper uses. */
    private fun read(xlsx: ByteArray, onRow: (String, Map<String, String>) -> Unit) {
        OPCPackage.open(ByteArrayInputStream(xlsx)).use { pkg ->
            val reader = XSSFReader(pkg)
            val strings = ReadOnlySharedStringsTable(pkg)
            val sheets = reader.sheetsData as XSSFReader.SheetIterator
            while (sheets.hasNext()) {
                sheets.next().use { stream ->
                    val block = BLOCK.matchEntire(sheets.sheetName.trim().uppercase())?.groupValues?.get(1)
                    if (block in BLOCKS) {
                        val handler = XSSFSheetXMLHandler(reader.stylesTable, null, strings, RowReader { onRow(block!!, it) }, RawCells, false)
                        XMLHelper.newXMLReader().apply { contentHandler = handler }.parse(InputSource(stream))
                    }
                }
            }
        }
    }

    private class RowReader(private val onRow: (Map<String, String>) -> Unit) : XSSFSheetXMLHandler.SheetContentsHandler {
        private val columns = mutableMapOf<Int, String>()
        private var cells = mutableMapOf<Int, String>()

        override fun startRow(rowNum: Int) { cells = mutableMapOf() }

        override fun cell(reference: String?, value: String?, comment: XSSFComment?) {
            val column = reference?.let { CellReference(it).col.toInt() } ?: return
            value.clean()?.let { cells[column] = it }
        }

        override fun endRow(rowNum: Int) {
            if (rowNum == 0) cells.forEach { (index, name) -> columns[index] = name.uppercase() }
            else if (cells.isNotEmpty()) onRow(cells.mapNotNull { (index, value) -> columns[index]?.let { it to value } }.toMap())
        }
    }

    /** Numbers as stored, not as displayed: a cell format would round them or add separators the format forbids. */
    private object RawCells : DataFormatter() {
        override fun formatRawCellContents(value: Double, formatIndex: Int, formatString: String?, use1904Windowing: Boolean): String =
            value.toBigDecimal().stripTrailingZeros().toPlainString()

        override fun formatRawCellContents(value: Double, formatIndex: Int, formatString: String?): String =
            formatRawCellContents(value, formatIndex, formatString, false)
    }

    private companion object {
        /** `B01_COMMERCE` in 3.0, `01_COMMERCE` in 2.3; a block past the sheet limit continues as `C04_ETIM2`. */
        val BLOCK = Regex("[A-Z]?\\d{2}_([A-Z]+)\\d*")
        val BLOCKS = setOf("CARTOUCHE", "COMMERCE", "MEDIA", "ETIM", "ARRET")
        val NAMES = listOf("LIBELLE240", "LIBELLE80", "LIBELLE40", "LIBELLE30")
        val LINKS = listOf("MURLT", "MURL", "URLT", "URL")
        const val DATASHEET = "FICHE"
        val NUMBER = Regex("-?\\d+(?:[.,]\\d+)?")
    }
}
