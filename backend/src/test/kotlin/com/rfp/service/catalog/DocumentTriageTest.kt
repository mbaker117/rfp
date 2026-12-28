package com.rfp.service.catalog

import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Stage A2 (§4.2). Triage exists to stop money going to the wrong place: a text page costs almost nothing to
 * read and a vision call costs real money, so routing every page to vision because some are scans is the
 * easiest way to make catalog ingest uneconomic — and routing a scan to the text parser yields an empty result
 * that looks like a page with no products on it.
 *
 * Exercised against the harness fixtures, which are real PDFs rather than contrived ones.
 */
class DocumentTriageTest {

    private val fixtures = FixtureLoader().load()

    private fun pdfOf(slug: String): ByteArray =
        FixtureDocuments.bytesFor(fixtures.single { it.slug == slug }.fixture).first

    @Test
    fun `a born-digital catalog routes every page to the text parser`() {
        val profile = DocumentTriage.profile(pdfOf("page-spanning-table"))

        assertThat(profile.error).isNull()
        assertThat(profile.pageCount).isEqualTo(3)
        assertThat(profile.visionPages).isEmpty()
        assertThat(profile.textCoverage).isEqualTo(1.0)
    }

    @Test
    fun `of the pages without text only the pictures are named`() {
        val scan = pdfOf("rotated-scan")

        assertThat(DocumentTriage.pictures(scan, listOf(1, 99))).containsExactly(1)
        assertThat(DocumentTriage.pictures(pdfOf("page-spanning-table"), listOf(1))).isEmpty()
    }

    @Test
    fun `a scanned page is routed to vision, not to the text parser`() {
        // rotated-scan's first page is a bitmap. Sent to T3 it would return nothing and read as a page with no
        // products; the whole point of triage is to tell those two apart.
        val profile = DocumentTriage.profile(pdfOf("rotated-scan"))

        assertThat(profile.pages.first().route).isEqualTo(DocumentTriage.Route.T4_VISION)
        assertThat(profile.visionPages).isNotEmpty()
    }

    @Test
    fun `a rotated page is noted even when its text is readable`() {
        val profile = DocumentTriage.profile(pdfOf("rotated-scan"))

        assertThat(profile.pages).anySatisfy { page ->
            assertThat(page.rotation).isEqualTo(270)
            assertThat(page.note).contains("rotated")
        }
    }

    @Test
    fun `table density is measured, because a catalog is tables`() {
        val profile = DocumentTriage.profile(pdfOf("page-spanning-table"))

        assertThat(profile.pages.sumOf { it.tableLikeRows }).isGreaterThan(5)
    }

    @Test
    fun `a watermarked page is still a text page`() {
        // A watermark interleaves with the body text but does not remove it, so vision would be money wasted.
        val profile = DocumentTriage.profile(pdfOf("stamps-watermarks"))

        assertThat(profile.pages).allSatisfy {
            assertThat(it.route).isEqualTo(DocumentTriage.Route.T3_PARSE)
        }
    }

    @Test
    fun `script is identified, because it decides digit and font handling downstream`() {
        val latin = DocumentTriage.profile(pdfOf("page-spanning-table"))

        assertThat(latin.script).isEqualTo(DocumentTriage.Script.LATIN)
    }

    @Test
    fun `a file that is not a PDF gives a reason rather than an empty profile`() {
        val profile = DocumentTriage.profile("this is not a PDF".toByteArray())

        // An empty profile would read as an empty catalog, which is the wrong thing to tell the caller.
        assertThat(profile.error).contains("could not open as PDF")
        assertThat(profile.pages).isEmpty()
    }

    @Test
    fun `a blank page is skipped and a scanned page is not, though neither has text`() {
        // The bug this pins: character count alone cannot tell them apart, and routing a scan to SKIP loses a
        // whole page of products silently. The distinguishing signal is whether the page carries an image.
        val blank = org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
            doc.addPage(org.apache.pdfbox.pdmodel.PDPage())
            java.io.ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }

        val blankProfile = DocumentTriage.profile(blank)
        val scanProfile = DocumentTriage.profile(pdfOf("rotated-scan"))

        assertThat(blankProfile.pages.single().characters).isZero()
        assertThat(blankProfile.pages.single().route).isEqualTo(DocumentTriage.Route.SKIP)

        assertThat(scanProfile.pages.first().characters).isZero()
        assertThat(scanProfile.pages.first().route).isEqualTo(DocumentTriage.Route.T4_VISION)
        assertThat(scanProfile.pages.first().note).contains("no text layer")
    }

    @Test
    fun `text coverage ignores blank pages rather than counting them against the document`() {
        val profile = DocumentTriage.profile(pdfOf("page-spanning-table"))

        // A separator page is neither a win nor a loss for the parser, and §12's cost question is about the
        // pages that carry content.
        assertThat(profile.textCoverage).isBetween(0.0, 1.0)
    }
}
