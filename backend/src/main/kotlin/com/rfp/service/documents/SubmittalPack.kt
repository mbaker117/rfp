package com.rfp.service.documents

import com.rfp.service.matching.Answer
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentInformation
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.time.ZoneOffset
import java.util.GregorianCalendar
import java.util.TimeZone

/** A file a document needs is gone or cannot be read. Said out loud: a pack with a hole in it is worse than none. */
class MissingSourceException(message: String) : RuntimeException(message)

/** [sheetPages]: the pages of the pack that hold each line's cut sheets, for the source trail. */
data class Pack(val bytes: ByteArray, val sheetPages: Map<Long, IntRange>)

/**
 * The technical submittal (§7, output 3): contents, schedule of items, the cut sheets themselves, deviations, gaps and
 * the source trail, in one PDF.
 */
object SubmittalPack {

    fun render(d: Dossier, issue: Issue, files: (Long) -> ByteArray?): Pack {
        val sources = mutableMapOf<Long, PDDocument>()
        try {
            fun open(sheet: CutSheet) = sources.getOrPut(sheet.documentId) {
                val bytes = files(sheet.documentId) ?: throw MissingSourceException("The file ${sheet.file} is missing from the document store")
                runCatching { Loader.loadPDF(bytes) }.getOrElse { throw MissingSourceException("The file ${sheet.file} cannot be read: ${it.message}") }
            }
            // Page numbers are printed before the pages they name exist, so the pack is laid out until they settle.
            var plan = Plan()
            repeat(MAX_PASSES) {
                PDDocument().use { trial ->
                    val next = Layout(trial, d, issue, plan) { sheet, _ -> open(sheet); null }.write()
                    if (next == plan) return PDDocument().use { doc -> Layout(doc, d, issue, plan) { sheet, _ -> open(sheet) }.finish() }
                    plan = next
                }
            }
            error("The page numbers of the pack did not settle")
        } finally {
            sources.values.forEach { it.close() }
        }
    }

    /** The same schedules without contents, data sheets and trail. */
    fun report(d: Dossier, issue: Issue): ByteArray = PDDocument().use { doc -> Layout(doc, d.copy(lines = d.lines.map { it.copy(sheets = emptyList()) }), issue, Plan(), short = true) { _, _ -> null }.finish().bytes }

    /** First page of every section, and the pages of every line's cut sheets. */
    private data class Plan(val sections: Map<String, Int> = emptyMap(), val sheets: Map<Long, IntRange> = emptyMap())

    private class Layout(
        private val doc: PDDocument, private val d: Dossier, private val issue: Issue, private val plan: Plan, private val short: Boolean = false,
        private val source: (CutSheet, Int) -> PDDocument?,
    ) {
        private val w = Wording(d.project.language, d.project.digits)
        private val out = PdfPages(doc, w)
        private val sections = linkedMapOf<String, Int>()
        private val sheets = linkedMapOf<Long, IntRange>()
        private val links = mutableListOf<Triple<PDPage, PDRectangle, Int>>()

        fun write(): Plan {
            if (short) intro("report") else { letter(); contents() }
            schedule()
            cutSheets()
            deviations()
            if (!short) { gaps(); trail() }
            out.close()
            return Plan(sections, sheets)
        }

        fun finish(): Pack {
            write()
            links.forEach { (page, box, target) ->
                page.annotations.add(PDAnnotationLink().apply {
                    rectangle = box
                    borderStyle = PDBorderStyleDictionary().apply { width = 0f }
                    destination = PDPageFitDestination().apply { this.page = doc.getPage(target - 1) }
                })
            }
            out.finish(listOfNotNull(d.project.name, d.project.reference, "${w["revision"]} ${w.number(issue.revision)}").joinToString("  |  "), w["draft"].takeIf { issue.draft })
            bookmarks()
            metadata()
            // PDFBox makes the file's id from the clock unless it is given one.
            doc.documentId = issue.inputHash.take(15).toLong(16)
            return Pack(ByteArrayOutputStream().also(doc::save).toByteArray(), sheets)
        }

        private fun section(key: String) { out.newPage(); sections[key] = out.pageCount; out.heading(w[key]) }
        private fun page(n: Int?) = n?.let { w.number(it) } ?: "-"

        private fun letter() {
            if (d.letter == null) return
            out.newPage()
            sections["letter"] = out.pageCount
            LetterDocument.parts(d, issue, w).forEach { (kind, text) ->
                when (kind) {
                    LetterDocument.Part.SENDER -> { out.paragraph(text, 15f, bold = true, color = PdfPages.NAVY); out.space(14f) }
                    LetterDocument.Part.SUBJECT -> { out.space(8f); out.paragraph(text, 10.5f, bold = true); out.space(6f) }
                    LetterDocument.Part.BODY -> { out.paragraph(text, 10.5f); out.space(5f) }
                    LetterDocument.Part.PLAIN -> out.paragraph(text, 10.5f)
                }
            }

        }

        private fun intro(title: String) {
            out.newPage()
            out.paragraph(w[title], 20f, bold = true, color = PdfPages.NAVY)
            if (issue.draft) {
                out.paragraph(w["draft_because"], 10f, bold = true, color = DARK_RED)
                d.blockers().forEach { out.paragraph("• " + w.blocker(it), 9f, color = DARK_RED) }
            }
            details(d, issue, w).forEach { (label, value) -> out.paragraph("$label: $value") }
        }

        private fun contents() {
            intro("submittal")
            sections["contents"] = out.pageCount
            out.space(10f)
            out.heading(w["contents"])
            fun entry(title: String, target: Int?, indent: Float = 0f) {
                val box = out.entry(title, page(target), indent)
                if (target != null) links += Triple(doc.getPage(doc.numberOfPages - 1), box, target)
            }
            SECTIONS.filter { it != "letter" || d.letter != null }.forEach { key ->
                if (key == "cut_sheets") {
                    if (withSheets.isNotEmpty()) entry(w[key], plan.sections[key])
                    withSheets.forEach { entry("${it.lineNo}  ${w.outcome(it)}", plan.sheets[it.lineId]?.first, 14f) }
                } else entry(w[key], plan.sections[key])
            }
        }

        private val withSheets = d.lines.filter { it.sheets.isNotEmpty() }

        private fun schedule() {
            section("schedule")
            out.table(listOf(0.8f, 4f, 1f, 3.6f, 1.6f, 1f), listOf("item", "description", "qty", "offered_product", "verdict", "cut_sheet").map { w[it] }, d.lines.map { line ->
                PdfRow(listOf(line.lineNo, line.description, listOfNotNull(line.qty?.let { w.number(it) }, line.unit).joinToString(" "), w.offered(line) + also(line), w.verdict(line.verdict), page(plan.sheets[line.lineId]?.first)),
                    fills = listOfNotNull(fill(line.verdict)?.let { 4 to it }).toMap())
            })
        }

        private fun also(line: DossierLine) = if (line.accessories.isEmpty()) "" else "\n${w["also_needed"]}: ${line.accessories.joinToString("; ") { w.accessory(it) }}"

        private fun cutSheets() {
            withSheets.forEach { line ->
                val from = out.pageCount + 1
                sections.putIfAbsent("cut_sheets", from)
                line.sheets.forEach { sheet ->
                    (sheet.from..sheet.to).forEach { n ->
                        val file = source(sheet, n)
                        if (file == null) out.newPage() else {
                            if (n > file.numberOfPages) throw MissingSourceException("${sheet.file} has no page $n")
                            out.foreignPage(file, n - 1, "${w["item"]} ${line.lineNo}  |  ${w.outcome(line)}",
                                listOfNotNull(d.project.name, d.project.reference, "${w["revision"]} ${w.number(issue.revision)}", "${sheet.file}, ${w["page_short"]} ${w.number(n)}").joinToString("  |  "))
                        }
                    }
                }
                sheets[line.lineId] = from..out.pageCount
            }
        }

        private fun deviations() {
            section("deviation_schedule")
            val rows = d.lines.filter { it.product != null }.flatMap { line ->
                line.results.filter { it.verdict != Answer.COMPLIANT }.map { r ->
                    PdfRow(listOf(line.lineNo, w.label(r), r.required, r.offered ?: "-", w.verdict(r.verdict), w.remark(r)), fills = listOfNotNull(fill(r.verdict)?.let { 4 to it }).toMap())
                } + listOfNotNull(PdfRow(listOf(line.lineNo, "", "", "", w["unverifiable"], w["nothing_to_check"]), fills = mapOf(4 to PdfPages.AMBER)).takeIf { line.results.isEmpty() })
            }
            if (rows.isEmpty()) out.paragraph(w["no_deviations"])
            else out.table(listOf(0.8f, 2f, 1.7f, 1.7f, 1.6f, 3.6f), listOf("item", "requirement", "required", "offered", "verdict", "remark").map { w[it] }, rows)
        }

        private fun gaps() {
            section("gap_report")
            out.paragraph(w["gap_intro"])
            out.space(4f)
            val rows = gapRows(d, w)
            if (rows.isEmpty()) out.paragraph(w["no_gaps"])
            else out.table(listOf(0.8f, 4f, 5f), listOf("item", "description", "gap").map { w[it] }, rows.map { (line, gap) -> PdfRow(listOf(line.lineNo, line.description, gap)) })
        }

        private fun trail() {
            section("trail")
            out.paragraph(w["trail_intro"])
            out.space(4f)
            out.table(listOf(0.8f, 2.6f, 2f, 1.8f, 3f, 1f), listOf("item", "tender_place", "offered_product", "requirement", "source", "cut_sheet").map { w[it] }, d.lines.flatMap { line ->
                val product = line.product?.let { "${it.mpn ?: it.name} (#${it.id})" } ?: w.outcome(line)
                val sheet = plan.sheets[line.lineId]?.let { page(it.first) + if (it.last > it.first) "-${page(it.last)}" else "" } ?: "-"
                val values = line.results.filter { it.offered != null }
                val head = listOf(line.lineNo, w.place(line.place).ifEmpty { "-" }, product)
                if (values.isEmpty()) listOf(PdfRow(head + listOf("", "", sheet)))
                else values.mapIndexed { i, r -> PdfRow((if (i == 0) head else listOf("", "", "")) + listOf("${w.label(r)}: ${r.offered}", w.source(r.source).ifEmpty { w["untraced"] }, if (i == 0) sheet else "")) }
            })
            out.paragraph("${w["fingerprint"]}: ${issue.inputHash}", 7f, color = PdfPages.GREY)
            out.paragraph("${w["tender_file"]}: ${d.tenderFile.file} ${d.tenderFile.fileHash.orEmpty()}", 7f, color = PdfPages.GREY)
        }

        private fun bookmarks() {
            val outline = PDDocumentOutline()
            fun item(title: String, n: Int) = PDOutlineItem().apply { this.title = title; destination = PDPageFitDestination().apply { page = doc.getPage(n - 1) } }
            sections.forEach { (key, n) ->
                val top = item(w[key], n)
                outline.addLast(top)
                if (key == "cut_sheets") withSheets.forEach { line -> top.addLast(item("${line.lineNo}  ${w.outcome(line)}", sheets.getValue(line.lineId).first)) }
            }
            doc.documentCatalog.documentOutline = outline
        }

        private fun metadata() {
            val day = GregorianCalendar.from(issue.date.atStartOfDay(ZoneOffset.UTC)).apply { timeZone = TimeZone.getTimeZone("UTC") }
            doc.documentInformation = PDDocumentInformation().apply {
                title = listOfNotNull(w["submittal"], d.project.name).joinToString(" - "); creator = "Specta"; producer = "Specta"; creationDate = day; modificationDate = day
                OfficeFiles.metadata(d, issue).forEach { (k, v) -> cosObject.setString(COSName.getPDFName(k), v) }
            }
            doc.documentCatalog.language = d.project.language
        }

        private fun fill(v: Answer?): Color? = when (v) { Answer.COMPLIANT -> PdfPages.GREEN; Answer.DEVIATION -> PdfPages.RED; Answer.UNVERIFIABLE -> PdfPages.AMBER; null -> null }
    }

    /** Everything the client does not get, and why. */
    internal fun gapRows(d: Dossier, w: Wording): List<Pair<DossierLine, String>> = d.lines.flatMap { line ->
        val open = line.results.filter { it.verdict == Answer.UNVERIFIABLE && !it.informational }
        listOfNotNull(
            "${w["not_found"]}: ${w.reason(line.reason)}".takeIf { line.outcome == Outcome.NOT_FOUND },
            w["no_bid"].takeIf { line.outcome == Outcome.NO_BID },
            w["gap.no_sheet"].takeIf { line.product != null && line.sheets.isEmpty() },
            w.stale(line),
            open.takeIf { it.isNotEmpty() }?.let { "${w["gap.unconfirmed"]}: ${it.joinToString(if (w.rtl) "، " else ", ") { r -> w.label(r) }}" },
            line.accessories.filterNot { it.offered }.takeIf { it.isNotEmpty() }?.let { "${w["gap.accessory"]}: ${it.joinToString(", ") { a -> a.mpn }}" },
        ).map { line to it }
    }

    private val SECTIONS = listOf("letter", "schedule", "cut_sheets", "deviation_schedule", "gap_report", "trail")
    private val DARK_RED = Color(0x9C, 0x1C, 0x1C)
    private const val MAX_PASSES = 6
}

/** The source trail for machines (§7, output 4): line, place in the tender, product, place in its data sheet. */
object SourceTrail {
    fun json(d: Dossier, issue: Issue, sheetPages: Map<Long, IntRange>): ByteArray {
        val body = linkedMapOf(
            "revision" to issue.revision, "date" to issue.date, "draft" to issue.draft, "blockers" to d.blockers(), "input_hash" to issue.inputHash,
            "engine_version" to d.engineVersion, "prompt_version" to d.promptVersion, "documents_version" to d.documentsVersion,
            "project" to d.project, "tender_file" to d.tenderFile,
            "lines" to d.lines.map { line ->
                linkedMapOf(
                    "line_no" to line.lineNo, "tender_place" to line.place, "raw_text" to line.rawText, "outcome" to line.outcome.name.lowercase(), "reason" to line.reason,
                    "product" to line.product, "line_verdict" to line.verdict, "decided_by_person" to line.decided,
                    "values" to line.results.map { r -> linkedMapOf("attr" to r.attr, "required" to r.required, "offered" to r.offered, "verdict" to r.verdict, "cause" to r.cause, "safety_critical" to r.safety, "source" to r.source) },
                    "cut_sheets" to line.sheets, "pack_pages" to sheetPages[line.lineId]?.let { listOf(it.first, it.last) },
                )
            },
        )
        return Dossier.mapper.writerWithDefaultPrettyPrinter().with(com.fasterxml.jackson.core.util.DefaultPrettyPrinter().withObjectIndenter(com.fasterxml.jackson.core.util.DefaultIndenter("  ", "\n"))).writeValueAsBytes(body)
    }
}
