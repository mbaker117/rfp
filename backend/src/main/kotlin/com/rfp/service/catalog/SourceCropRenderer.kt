package com.rfp.service.catalog

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.PDFRenderer
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Renders the piece of a page a value was read from (spec §4.2 A7: *"Reviewer sees record + rendered source crop
 * (from anchor)"*).
 *
 * This is what makes a review a check rather than a vote. Shown a value and nothing else, a reviewer can only
 * judge whether it looks plausible; shown the crop of the table cell it came from, they can see whether it is
 * right. Rule 4's anchors exist for this moment.
 */
@Service
class SourceCropRenderer {

    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper()

    /**
     * A PNG of the anchored region, or null when the anchor cannot be resolved to one.
     *
     * Null rather than a blank image: a blank crop reads as "the page is empty there", which is a claim about
     * the document. Null lets the caller say "no crop available", which is a claim about us.
     */
    fun crop(pdfBytes: ByteArray, sourceAnchor: String?, dpi: Float = 150f): ByteArray? {
        val anchor = parse(sourceAnchor) ?: return null
        return try {
            Loader.loadPDF(pdfBytes).use { document ->
                val index = anchor.page - 1
                if (index !in 0 until document.numberOfPages) {
                    log.warn("Anchor names page {} of a {}-page document", anchor.page, document.numberOfPages)
                    return null
                }
                // An uploaded file chooses its own page size; an enormous one would otherwise exhaust the heap here.
                val box = document.getPage(index).cropBox
                val safeDpi = minOf(dpi, MAX_SIDE_PIXELS * 72f / maxOf(box.width, box.height, 1f))
                val rendered = PDFRenderer(document).renderImageWithDPI(index, safeDpi)
                val image = anchor.bbox?.let { crop(rendered, it, safeDpi, document.getPage(index).mediaBox.height) }
                    ?: rendered
                ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
            }
        } catch (e: Exception) {
            log.warn("Could not render a crop for anchor {}: {}", sourceAnchor, e.message)
            null
        }
    }

    /**
     * Cuts [bbox] out of a rendered page, with a margin.
     *
     * PDF coordinates start at the bottom-left and image coordinates at the top-left, so the y axis is flipped —
     * get that wrong and the crop shows a region the same distance from the wrong edge, which looks like a
     * plausible crop of the wrong row.
     */
    private fun crop(page: BufferedImage, bbox: List<Double>, dpi: Float, pageHeight: Float): BufferedImage {
        val scale = dpi / 72f
        val margin = (MARGIN_POINTS * scale).toInt()

        val x0 = ((bbox[0] * scale).toInt() - margin).coerceIn(0, page.width - 1)
        val x1 = ((bbox[2] * scale).toInt() + margin).coerceIn(x0 + 1, page.width)
        // Flip: the PDF's y1 (upper edge) is the image's top.
        val top = (((pageHeight - bbox[3]) * scale).toInt() - margin).coerceIn(0, page.height - 1)
        val bottom = (((pageHeight - bbox[1]) * scale).toInt() + margin).coerceIn(top + 1, page.height)

        return page.getSubimage(x0, top, x1 - x0, bottom - top)
    }

    private fun parse(json: String?): Anchor? {
        if (json.isNullOrBlank()) return null
        return try {
            val node = mapper.readTree(json)
            val page = node.path("page").takeIf { it.isInt }?.asInt() ?: return null
            val bbox = node.path("bbox").takeIf { it.isArray && it.size() == 4 }
                ?.map { it.asDouble() }
                ?.takeIf { box -> box[2] > box[0] && box[3] > box[1] }
            Anchor(page, bbox)
        } catch (e: Exception) {
            log.warn("Unreadable source anchor '{}': {}", json, e.message)
            null
        }
    }

    private data class Anchor(val page: Int, val bbox: List<Double>?)

    private companion object {
        /** Context around the cell. A crop cut exactly to the value is hard to place on the page. */
        const val MARGIN_POINTS = 8.0
        /** An A2 sheet at the default resolution. */
        const val MAX_SIDE_PIXELS = 3_600f
    }
}
