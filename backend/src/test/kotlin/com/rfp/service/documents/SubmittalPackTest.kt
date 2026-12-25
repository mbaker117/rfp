package com.rfp.service.documents

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.service.matching.Answer
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination
import org.apache.pdfbox.text.PDFTextStripper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class SubmittalPackTest {
    /** A data sheet whose pages say which page they are; landscape and turned, as catalogs often are. */
    private fun sheet(pages: Int, name: String): ByteArray = PDDocument().use { doc ->
        (1..pages).forEach { n ->
            val page = PDPage(if (n % 2 == 0) PDRectangle(900f, 500f) else PDRectangle.A4).also(doc::addPage)
            if (n == 3) page.rotation = 90
            PDPageContentStream(doc, page).use { it.beginText(); it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 20f); it.newLineAtOffset(60f, 60f); it.showText("$name sheet $n"); it.endText() }
        }
        ByteArrayOutputStream().also(doc::save).toByteArray()
    }

    private val files = mapOf(50L to sheet(4, "NSX"), 51L to sheet(1, "CATALOG"))
    private val good = Dossiers.good.copy(sheets = listOf(CutSheet(50, "nsx.pdf", "d".repeat(64), 2, 4, "datasheet")))
    private val bad = Dossiers.deviating.copy(sheets = listOf(CutSheet(51, "catalog.pdf", "c".repeat(64), 1, 1, "catalog_page")))
    private fun dossier(language: String = "en", lines: List<DossierLine> = listOf(good, bad, Dossiers.missing, Dossiers.unquoted)) = Dossiers.dossier(language, if (language == "ar") "arabic" else "latin", lines)
    private fun render(d: Dossier) = SubmittalPack.render(d, Dossiers.issue(d), files::get)
    private fun pages(bytes: ByteArray): List<String> = Loader.loadPDF(bytes).use { doc -> (1..doc.numberOfPages).map { n -> PDFTextStripper().apply { startPage = n; endPage = n; sortByPosition = true }.getText(doc) } }

    @Test
    fun `the contents name the page where each part really is`() {
        val pack = render(dossier())
        val pages = pages(pack.bytes)
        val contents = pages[0].lines()
        listOf("Schedule of offered items", "Deviation schedule", "Gap report", "Source trail").forEach { title ->
            val page = contents.first { it.startsWith(title) }.substringAfterLast(' ').trim().toInt()
            assertThat(pages[page - 1].trimStart()).describedAs(title).startsWith(title)
        }
        assertThat(pack.sheetPages).isEqualTo(mapOf(11L to 3..5, 12L to 6..6))
        assertThat(contents).anyMatch { it.startsWith("1.1") && it.endsWith("3") }.anyMatch { it.startsWith("1.2") && it.endsWith("6") }
        assertThat(pages.mapIndexed { i, text -> text.contains("Page ${i + 1} of ${pages.size}") }).doesNotContain(false)
        Loader.loadPDF(pack.bytes).use { doc ->
            val targets = doc.getPage(0).annotations.filterIsInstance<PDAnnotationLink>().map { doc.pages.indexOf((it.destination as PDPageDestination).page) + 1 }
            assertThat(targets).containsExactly(2, 3, 3, 6, 7, 8, 9)
            assertThat(doc.documentCatalog.documentOutline.children().map { it.title }).containsExactly("Contents", "Schedule of offered items", "Data sheets", "Deviation schedule", "Gap report", "Source trail")
        }
    }

    @Test
    fun `a cut sheet is the chosen pages whole, marked with the item they belong to`() {
        val pages = pages(render(dossier()).bytes)
        assertThat(pages[2]).contains("NSX sheet 2", "Item 1.1", "Schneider · NSX100F", "Hospital extension", "nsx.pdf, p. 2")
        assertThat(pages[3]).contains("NSX sheet 3")
        assertThat(pages[5]).contains("CATALOG sheet 1", "Item 1.2")
        assertThat(pages.joinToString()).doesNotContain("NSX sheet 1")
    }

    @Test
    fun `a cut sheet keeps its own colours`() {
        Loader.loadPDF(render(dossier()).bytes).use { doc ->
            val image = org.apache.pdfbox.rendering.PDFRenderer(doc).renderImageWithDPI(2, 60f)
            val dark = (0 until image.height).drop(image.height / 10).flatMap { y -> (0 until image.width).map { image.getRGB(it, y) and 0xFFFFFF } }.minBy { (it shr 16) + (it shr 8 and 0xFF) + (it and 0xFF) }
            val channels = listOf(dark shr 16, dark shr 8 and 0xFF, dark and 0xFF)
            // Not "black": how dark a thin letter gets depends on the machine that draws it. A tint does not.
            assertThat(channels.max() - channels.min()).describedAs("grey to black, not the blue of our headings: $channels").isLessThan(12)
        }
    }

    @Test
    fun `deviations, gaps and sources are all there`() {
        val pages = pages(render(dossier(lines = listOf(good, bad.copy(sheets = emptyList()), Dossiers.missing, Dossiers.unquoted))).bytes).map { it.replace(Regex("\\s+"), " ") }
        val deviations = pages.first { it.startsWith("Deviation schedule") }
        assertThat(deviations).contains("1.2 Breaking capacity ≥ 50 kA 25 kA Deviation").doesNotContain("1.1 ")
        val gaps = pages.first { it.startsWith("Gap report") }
        assertThat(gaps).contains("No suitable product: The required make is not carried", "Not quoted", "No data sheet is attached", "Cannot be confirmed: Depth", "Needed with it and not offered: XX-9")
        val trail = pages.first { it.startsWith("Source trail") }
        assertThat(trail).contains("boq.xlsx, BOQ, A5", "NSX100F (#101)", "Breaking capacity:", "36 kA", "catalog.pdf, p. 12", "3-5")
    }

    @Test
    fun `a file that is gone or cut short stops the pack instead of leaving a hole`() {
        val d = dossier()
        assertThatThrownBy { SubmittalPack.render(d, Dossiers.issue(d)) { null } }.isInstanceOf(MissingSourceException::class.java).hasMessageContaining("nsx.pdf is missing")
        assertThatThrownBy { SubmittalPack.render(d, Dossiers.issue(d)) { "no pdf".toByteArray() } }.isInstanceOf(MissingSourceException::class.java)
        val beyond = dossier(lines = listOf(good.copy(sheets = listOf(good.sheets[0].copy(to = 9)))))
        assertThatThrownBy { render(beyond) }.isInstanceOf(MissingSourceException::class.java).hasMessageContaining("no page 5")
    }

    @Test
    fun `Arabic letters are joined and run from right to left, and part numbers do not`() {
        Loader.loadPDF(render(dossier("ar")).bytes).use { doc ->
            // What is drawn, in the order it is drawn, from left to right.
            val drawn = object : PDFTextStripper() { val glyphs = StringBuilder(); override fun processTextPosition(t: org.apache.pdfbox.text.TextPosition) { glyphs.append(t.unicode) } }
                .also { it.startPage = 1; it.endPage = 1; it.getText(doc) }.glyphs.toString()
            assertThat(drawn).contains("Hospital extension", "T-77")
            assertThat(java.text.Normalizer.normalize(drawn, java.text.Normalizer.Form.NFKC)).describedAs("the word for revision, its last letter first").contains("المراجعة".reversed())
            assertThat(doc.documentCatalog.language).isEqualTo("ar")
        }
        val runs = PDDocument().use { PdfFonts(it).runs("المطلوب ${LRM}≥ 50 kA$LRM", bold = false, rtl = true).joinToString("") { r -> r.second } }
        assertThat(runs).describedAs("the sign is not mirrored and stands before its number").startsWith("≥ 50 kA ")
        assertThat(PDDocument().use { PdfFonts(it).runs("مُعَدّة", false, true).joinToString("") { r -> r.second } }).describedAs("no mark is left standing beside its letter").hasSize(4)
        assertThat(runs.last()).describedAs("the first letter, in its joined form, is at the right").isEqualTo('\uFE8D')
    }

    @Test
    fun `no text is too long, too strange or too tall`() {
        val awkward = good.copy(lineNo = "7".repeat(60), description = "word ".repeat(3000) + "x".repeat(400) + "\t\u0007 \uD83D\uDE00 日本", sheets = emptyList())
        val pages = pages(render(dossier(lines = listOf(awkward) + List(80) { good.copy(lineId = 1000L + it, lineNo = "9.$it", sheets = emptyList()) })).bytes)
        assertThat(pages.joinToString("").split("word").size).describedAs("nothing of it is lost").isGreaterThan(6000)
        assertThat(pages.count { it.contains("Offered product") }).describedAs("the heading is repeated").isGreaterThan(5)
        assertThat(pages.joinToString("")).contains("9.79").contains("??")
        assertThat(render(dossier(lines = emptyList())).bytes).isNotEmpty()
    }

    @Test
    fun `a draft says so on every page, foreign ones included`() {
        val d = dossier(lines = listOf(good.copy(decided = false)))
        val drawn = Loader.loadPDF(render(d).bytes).use { doc -> (1..doc.numberOfPages).map { n -> PDFTextStripper().apply { startPage = n; endPage = n }.getText(doc).replace(Regex("\\s"), "") } }
        assertThat(drawn).allSatisfy { assertThat(it).contains("DRAFT-NOTFORSUBMISSION") }
        assertThat(pages(render(dossier()).bytes)).noneMatch { it.contains("DRAFT") }
    }

    @Test
    fun `the same dossier gives the same pack and trail at any time`() {
        val d = dossier("ar")
        val first = render(d)
        Thread.sleep(1100)
        val second = render(Snapshot.parse(Snapshot(d, Dossiers.issue(d)).toJson()).dossier)
        assertThat(second.bytes).isEqualTo(first.bytes)
        Loader.loadPDF(first.bytes).use { assertThat(it.documentInformation.getCustomMetadataValue("Specta-Input-Hash")).isEqualTo(d.hash()) }

        val trail = ObjectMapper().readTree(SourceTrail.json(d, Dossiers.issue(d), first.sheetPages))
        assertThat(trail["input_hash"].asText()).isEqualTo(d.hash())
        val line = trail["lines"][0]
        assertThat(line["tender_place"]["cell"].asText()).isEqualTo("A5")
        assertThat(line["values"][1]["source"]["place"]["page"].asInt()).isEqualTo(12)
        assertThat(line["pack_pages"].map { it.asInt() }).containsExactly(3, 5)
        assertThat(line["cut_sheets"][0]["fileHash"].asText()).isEqualTo("d".repeat(64))
        assertThat(trail["lines"][2]["reason"].asText()).isEqualTo("brand_not_carried")
    }

    @Test
    fun `the quick report has the schedules and no data sheets`() {
        val d = dossier()
        val pages = pages(SubmittalPack.report(d, Dossiers.issue(d)))
        assertThat(pages[0]).contains("Matching report")
        assertThat(pages.joinToString()).contains("Schedule of offered items", "Deviation schedule").doesNotContain("sheet 2").doesNotContain("Source trail")
        assertThat(d.lines.first { it.verdict == Answer.DEVIATION }.lineNo).isEqualTo("1.2")
    }
}
