package com.rfp.service.catalog

import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDResources
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.image.BufferedImage
import java.util.concurrent.Semaphore

/**
 * Draws a page of an uploaded PDF within bounds the file does not choose. Two things in a small file can ask for
 * gigabytes: the page's own size, and a picture on it that declares an enormous width and height.
 */
object PageRenderer {
    class TooLargeException(message: String) : IllegalArgumentException(message)

    /** The resolution at which [page] (1-based) has no side longer than [maxSide] pixels. */
    fun dpiFor(document: PDDocument, page: Int, dpi: Float, maxSide: Float): Float {
        val box = document.getPage(page - 1).cropBox
        return minOf(dpi, maxSide * 72f / maxOf(box.width, box.height, 1f))
    }

    fun render(document: PDDocument, page: Int, dpi: Float, type: ImageType = ImageType.RGB): BufferedImage {
        requireDrawable(document.getPage(page - 1).resources, mutableSetOf(), 0)
        SLOTS.acquire()
        try {
            return PDFRenderer(document).apply { isSubsamplingAllowed = true }.renderImageWithDPI(page - 1, dpi, type)
        } finally {
            SLOTS.release()
        }
    }

    /** Reads only the declared sizes; decoding a picture to find out how large it is would be the problem itself. */
    private fun requireDrawable(resources: PDResources?, seen: MutableSet<COSBase>, depth: Int) {
        if (resources == null || !seen.add(resources.cosObject)) return
        if (depth > MAX_DEPTH) throw TooLargeException("Page content is nested too deeply to draw")
        resources.xObjectNames.forEach { name ->
            if (resources.isImageXObject(name)) {
                val image = resources.cosObject.getCOSDictionary(COSName.XOBJECT)?.getCOSStream(name) ?: return@forEach
                val pixels = image.getLong(COSName.WIDTH).coerceAtLeast(0).toDouble() * image.getLong(COSName.HEIGHT).coerceAtLeast(0)
                if (pixels > MAX_IMAGE_PIXELS) throw TooLargeException("A picture on the page is too large to draw")
            } else {
                (resources.getXObject(name) as? PDFormXObject)?.let { requireDrawable(it.resources, seen, depth + 1) }
            }
        }
    }

    /** An A3 page scanned at 600 dpi has 70 million pixels. */
    private const val MAX_IMAGE_PIXELS = 100_000_000.0
    private const val MAX_DEPTH = 20
    private val SLOTS = Semaphore(2)
}
