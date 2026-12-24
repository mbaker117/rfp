package com.rfp.harness

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * Turns a [FixtureDocument] into the real file the pipeline would receive.
 *
 * Generated rather than committed, so that a fixture's difficulty is reviewable as text and reproducible byte
 * for byte from it. The output is written under the build directory, never into `/fixtures` — a generated
 * artifact in a source tree goes stale silently.
 */
object FixtureDocuments {

    /** Builds [fixture]'s document and returns the bytes, plus the extension the parser dispatches on. */
    fun bytesFor(fixture: Fixture): Pair<ByteArray, String> = when (fixture.document.kind) {
        "xlsx" -> xlsx(fixture.document) to "xlsx"
        "docx" -> docx(fixture.document) to "docx"
        "pdf" -> pdf(fixture.document) to "pdf"
        else -> throw IllegalArgumentException("Fixture ${fixture.slug}: unknown document kind '${fixture.document.kind}'")
    }

    /** Writes the document into [dir] as `source.<ext>` and returns the path. */
    fun materialize(fixture: Fixture, dir: Path): Path {
        val (bytes, ext) = bytesFor(fixture)
        Files.createDirectories(dir)
        val file = dir.resolve("source.$ext")
        Files.write(file, bytes)
        return file
    }

    // ------------------------------------------------------------------ xlsx

    private fun xlsx(doc: FixtureDocument): ByteArray = XSSFWorkbook().use { wb ->
        doc.sheets.forEach { sheetSpec ->
            val sheet = wb.createSheet(sheetSpec.name)
            sheet.isRightToLeft = sheetSpec.rtl
            sheetSpec.rows.forEachIndexed { r, row ->
                val sheetRow = sheet.createRow(r)
                row.forEachIndexed { c, value ->
                    // A null cell is genuinely absent, not an empty string: a merged range reads as absent
                    // below its top-left, and so does a ditto's blank.
                    if (value != null) sheetRow.createCell(c).setCellValue(value)
                }
            }
            sheetSpec.merges.forEach { sheet.addMergedRegion(CellRangeAddress.valueOf(it)) }
        }
        ByteArrayOutputStream().also { wb.write(it) }.toByteArray()
    }

    // ------------------------------------------------------------------ docx

    private fun docx(doc: FixtureDocument): ByteArray = XWPFDocument().use { document ->
        doc.paragraphs.forEach { text ->
            document.createParagraph().createRun().setText(text)
        }
        doc.tables.forEach { tableSpec ->
            if (tableSpec.rows.isEmpty()) return@forEach
            val table = document.createTable(tableSpec.rows.size, tableSpec.rows.first().size)
            tableSpec.rows.forEachIndexed { r, row ->
                row.forEachIndexed { c, value -> table.getRow(r).getCell(c).text = value }
            }
        }
        ByteArrayOutputStream().also { document.write(it) }.toByteArray()
    }

    // ------------------------------------------------------------------- pdf

    private fun pdf(doc: FixtureDocument): ByteArray = PDDocument().use { pdf ->
        doc.pages.forEach { pageSpec ->
            val page = PDPage(PDRectangle.A4)
            page.rotation = pageSpec.rotation
            pdf.addPage(page)
            if (pageSpec.imageOnly) {
                drawAsImage(pdf, page, pageSpec.lines)
            } else {
                PDPageContentStream(pdf, page).use { stream ->
                    pageSpec.watermark?.let { drawWatermark(stream, it) }
                    drawText(stream, pageSpec.lines)
                }
            }
        }
        ByteArrayOutputStream().also { pdf.save(it) }.toByteArray()
    }

    private fun drawText(stream: PDPageContentStream, lines: List<String>) {
        val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
        stream.beginText()
        stream.setFont(font, 10f)
        stream.setLeading(14f)
        stream.newLineAtOffset(40f, PDRectangle.A4.height - 50f)
        lines.forEach { line ->
            // Standard 14 fonts are WinAnsi: a character outside it would throw rather than render, and a
            // fixture that cannot be built is worse than one that renders its non-Latin text as an image.
            stream.showText(line.filter { it.code in 32..255 })
            stream.newLine()
        }
        stream.endText()
    }

    private fun drawWatermark(stream: PDPageContentStream, text: String) {
        val font = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
        stream.setNonStrokingColor(0.78f, 0.78f, 0.78f)
        stream.beginText()
        stream.setFont(font, 48f)
        stream.newLineAtOffset(90f, 380f)
        stream.showText(text.filter { it.code in 32..255 })
        stream.endText()
        stream.setNonStrokingColor(0f, 0f, 0f)
    }

    /**
     * Renders the lines into a bitmap and places that, leaving the page with **no text layer** — which is what a
     * scanned tender actually is. Nothing short of OCR can read it, and saying so is the point of the fixture.
     */
    private fun drawAsImage(pdf: PDDocument, page: PDPage, lines: List<String>) {
        val width = 1240
        val height = 1754
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, width, height)
            color = Color.BLACK
            font = Font("SansSerif", Font.PLAIN, 22)
            lines.forEachIndexed { i, line -> drawString(line, 60, 80 + i * 34) }
            dispose()
        }
        val pdImage = LosslessFactory.createFromImage(pdf, image)
        PDPageContentStream(pdf, page).use { stream ->
            stream.drawImage(pdImage, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
        }
    }
}
