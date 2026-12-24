package com.rfp.service

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream

class UnsupportedFileTypeException(type: String) : RuntimeException("Unsupported file type: $type")

@Service
class DocumentParsingService {
    fun extractText(bytes: ByteArray, fileType: String): String = when (fileType.lowercase()) {
        "pdf" -> parsePdf(bytes)
        "docx", "doc" -> parseWord(bytes)
        "xlsx", "xls" -> parseExcel(bytes)
        else -> throw UnsupportedFileTypeException(fileType)
    }

    private fun parsePdf(bytes: ByteArray): String =
        // Form feed after each page lets CatalogChunker keep pages whole.
        Loader.loadPDF(bytes).use { PDFTextStripper().apply { pageEnd = "\u000C" }.getText(it) }

    /**
     * Paragraphs and tables in document order. A BOQ in a Word file is a table, so reading paragraphs alone
     * dropped every line item without a word of warning; each row becomes one tab-separated line, the shape the
     * extraction prompt already reads from spreadsheets.
     */
    private fun parseWord(bytes: ByteArray): String =
        XWPFDocument(ByteArrayInputStream(bytes)).use { doc ->
            buildString {
                doc.bodyElements.forEach { element ->
                    when (element) {
                        is XWPFParagraph -> element.text.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                        is XWPFTable -> element.rows.forEach { row ->
                            appendLine(row.tableCells.joinToString("\t") { it.text.trim() })
                        }
                        else -> Unit
                    }
                }
            }
        }

    private fun parseExcel(bytes: ByteArray): String =
        XSSFWorkbook(ByteArrayInputStream(bytes)).use { wb ->
            buildString {
                wb.forEach { sheet ->
                    sheet.forEach { row ->
                        row.forEach { cell -> append(cell.toString()).append('\t') }
                        append('\n')
                    }
                }
            }
        }
}
