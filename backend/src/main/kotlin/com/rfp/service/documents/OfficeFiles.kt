package com.rfp.service.documents

import org.apache.poi.ooxml.POIXMLDocument
import org.apache.poi.openxml4j.opc.PackageProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Optional
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** What Word and Excel files share: where they came from, and being the same bytes every time (§7). */
internal object OfficeFiles {

    fun metadata(dossier: Dossier, issue: Issue): Map<String, String> = linkedMapOf(
        "Specta-Input-Hash" to issue.inputHash,
        "Specta-Tender-File-Hash" to dossier.tenderFile.fileHash.orEmpty(),
        "Specta-Revision" to issue.revision.toString(),
        "Specta-Draft" to issue.draft.toString(),
        "Specta-Engine" to dossier.engineVersion,
        "Specta-Prompt" to dossier.promptVersion,
        "Specta-Documents" to dossier.documentsVersion,
    )

    fun finish(file: POIXMLDocument, title: String, dossier: Dossier, issue: Issue): ByteArray {
        val day = Date.from(issue.date.atStartOfDay().toInstant(ZoneOffset.UTC))
        val core: PackageProperties = file.properties.coreProperties.underlyingProperties
        core.setCreatorProperty("Specta")
        core.setLastModifiedByProperty("Specta")
        core.setTitleProperty(title)
        core.setCreatedProperty(Optional.of(day))
        core.setModifiedProperty(Optional.of(day))
        val custom = file.properties.customProperties
        metadata(dossier, issue).forEach { (name, value) ->
            // A template saved from one of our own documents already has them.
            custom.underlyingProperties.propertyList.firstOrNull { it.name == name }?.let { it.lpwstr = value } ?: custom.addProperty(name, value)
        }
        return stable(ByteArrayOutputStream().also(file::write).toByteArray())
    }

    /** The same archive without the clock: a zip records when each entry was written. */
    private fun stable(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            ZipInputStream(ByteArrayInputStream(bytes)).use { source ->
                generateSequence { source.nextEntry }.forEach { entry ->
                    zip.putNextEntry(ZipEntry(entry.name).apply { timeLocal = EPOCH })
                    source.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private val EPOCH = LocalDateTime.of(1980, 1, 1, 0, 0)
}

/** A run of text in one direction. */
internal data class Segment(val text: String, val arabic: Boolean)

/** Keeps what is around it from changing the order inside; it is not printed. */
internal const val LRM = '\u200E'

/**
 * Splits text into Arabic and other runs, because Word has to be told which is which. Spaces and punctuation between
 * two runs go with the paragraph's own direction ([rtl]), or the space ends up on the wrong side of a number. A sign
 * such as ≥ belongs to its value: Word mirrors it in an Arabic run, and a requirement would read the other way round.
 */
internal fun segments(text: String, rtl: Boolean): List<Segment> {
    if (text.none(Char::isArabicLetter)) return listOf(Segment(text.replace(LRM.toString(), ""), false))
    val out = mutableListOf<Segment>()
    val run = StringBuilder()
    val between = StringBuilder()
    var arabic: Boolean? = null
    for (c in text) {
        val strong = when {
            c == LRM -> continue
            c.isArabicLetter() -> true
            c in SIGNS || (c.isLetterOrDigit() && c !in '٠'..'٩') -> false
            else -> null
        }
        when {
            strong == null -> between.append(c)
            arabic == null || arabic == strong -> { run.append(between).append(c); between.clear(); arabic = strong }
            else -> {
                if (arabic == rtl) run.append(between)
                out += Segment(run.toString(), arabic)
                run.clear()
                if (arabic != rtl) run.append(between)
                run.append(c); between.clear(); arabic = strong
            }
        }
    }
    if (arabic != null && arabic != rtl && between.isNotEmpty()) {
        out += Segment(run.toString(), arabic)
        out += Segment(between.toString(), rtl)
    } else out += Segment(run.append(between).toString(), arabic ?: rtl)
    return out
}

private const val SIGNS = "≥≤<>±"

internal fun Char.isArabicLetter(): Boolean = this in '\u0600'..'\u06FF' && this !in '٠'..'٩' && isLetter() || this in '\u0750'..'\u077F' || this in '\uFB50'..'\uFDFF' || this in '\uFE70'..'\uFEFE'
