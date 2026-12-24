package com.rfp.service.catalog

import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import javax.imageio.ImageIO

/**
 * §4.2 A7's source crop. This is what makes a review a check rather than a vote: shown a value alone a reviewer
 * can only judge plausibility, shown the cell it came from they can see whether it is right.
 */
class SourceCropRendererTest {

    private val renderer = SourceCropRenderer()
    private val pdf = FixtureDocuments.bytesFor(
        FixtureLoader().load().single { it.slug == "page-spanning-table" }.fixture
    ).first

    private fun decode(png: ByteArray?) = png?.let { ImageIO.read(it.inputStream()) }

    @Test
    fun `a bbox anchor yields a crop of that region`() {
        val png = renderer.crop(pdf, """{"page":1,"bbox":[40,700,400,740]}""")

        val image = decode(png)
        assertThat(image).isNotNull
        // A band 40 points tall at 150 dpi is roughly 83 pixels plus the margin, and certainly not a whole A4
        // page (about 1754 pixels) — a crop that silently returned the full page would look plausible and be
        // useless.
        assertThat(image!!.height).isLessThan(300)
        assertThat(image.width).isLessThan(1000)
    }

    @Test
    fun `an anchor with only a page yields the whole page`() {
        val image = decode(renderer.crop(pdf, """{"page":2}"""))

        assertThat(image).isNotNull
        assertThat(image!!.height).isGreaterThan(1000)
    }

    @Test
    fun `a page outside the document yields nothing, not a blank image`() {
        // Null is a claim about us; a blank image is a claim about the document.
        assertThat(renderer.crop(pdf, """{"page":99}""")).isNull()
        assertThat(renderer.crop(pdf, """{"page":0}""")).isNull()
    }

    @Test
    fun `a spreadsheet anchor has no page to render and yields nothing`() {
        assertThat(renderer.crop(pdf, """{"sheet":"BOQ","cell":"D14"}""")).isNull()
    }

    @Test
    fun `an absent or unreadable anchor yields nothing`() {
        assertThat(renderer.crop(pdf, null)).isNull()
        assertThat(renderer.crop(pdf, "")).isNull()
        assertThat(renderer.crop(pdf, "not json at all")).isNull()
    }

    @Test
    fun `a malformed bbox falls back to the page rather than cropping nonsense`() {
        // An inverted or short box is a bug upstream; rendering the page is still useful to a reviewer, whereas
        // a zero-width crop is not.
        val image = decode(renderer.crop(pdf, """{"page":1,"bbox":[400,700,40,740]}"""))

        assertThat(image).isNotNull
        assertThat(image!!.height).isGreaterThan(1000)
    }

    @Test
    fun `a file that is not a PDF yields nothing rather than throwing`() {
        assertThat(renderer.crop("not a pdf".toByteArray(), """{"page":1}""")).isNull()
    }

    @Test
    fun `the crop is a real PNG`() {
        val png = renderer.crop(pdf, """{"page":1,"bbox":[40,700,400,740]}""")

        assertThat(png).isNotNull
        // PNG magic, so the endpoint's declared content type is not a lie.
        assertThat(png!!.take(4)).containsExactly(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    }

    @Test
    fun `an enormous page is drawn at a size that fits in memory`() {
        val pdf = org.apache.pdfbox.pdmodel.PDDocument().use { document ->
            document.addPage(org.apache.pdfbox.pdmodel.PDPage(org.apache.pdfbox.pdmodel.common.PDRectangle(200_000f, 100_000f)))
            java.io.ByteArrayOutputStream().also { document.save(it) }.toByteArray()
        }
        val image = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(SourceCropRenderer().crop(pdf, """{"page":1}""")!!))
        assertThat(maxOf(image.width, image.height)).isLessThanOrEqualTo(3_601)
    }

    @Test
    fun `a page with a picture that claims to be gigantic is not drawn, even inside a form`() {
        fun pdf(nested: Boolean) = org.apache.pdfbox.pdmodel.PDDocument().use { document ->
            val page = org.apache.pdfbox.pdmodel.PDPage().also(document::addPage)
            val small = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(document, java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB))
            small.cosObject.setInt(org.apache.pdfbox.cos.COSName.WIDTH, 60_000)
            small.cosObject.setInt(org.apache.pdfbox.cos.COSName.HEIGHT, 60_000)
            val resources = org.apache.pdfbox.pdmodel.PDResources().also { it.add(small) }
            page.resources = if (!nested) resources else org.apache.pdfbox.pdmodel.PDResources().also {
                it.add(org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject(document).also { form -> form.resources = resources })
            }
            java.io.ByteArrayOutputStream().also { document.save(it) }.toByteArray()
        }
        listOf(false, true).forEach { assertThat(SourceCropRenderer().crop(pdf(it), """{"page":1}""")).describedAs("nested=%s", it).isNull() }
    }
}
