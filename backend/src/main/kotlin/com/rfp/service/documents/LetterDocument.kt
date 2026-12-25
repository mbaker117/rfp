package com.rfp.service.documents

import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import java.math.BigInteger

/** The approved words with everything around them that is not up to anybody's style: sender, date, subject, signature. */
object LetterDocument {
    enum class Part { SENDER, PLAIN, SUBJECT, BODY }

    internal fun parts(d: Dossier, issue: Issue, w: Wording): List<Pair<Part, String>> {
        val p = d.project
        val subject = listOfNotNull(w["submittal"], p.name, p.reference).joinToString(" - ")
        return listOfNotNull(
            p.bidder?.let { Part.SENDER to it },
            Part.PLAIN to "${w["date"]}: ${w.date(issue.date)}",
            p.client?.let { Part.PLAIN to "${w["letter.to"]}: $it" },
            p.consultant?.let { Part.PLAIN to "${w["letter.attention"]}: $it" },
            Part.SUBJECT to "${w["letter.subject"]}: $subject",
        ) + d.letter!!.body.split(Regex("\n{2,}")).filter { it.isNotBlank() }.map { Part.BODY to it.trim() } + listOfNotNull(
            Part.BODY to w["letter.sincerely"], p.signatory?.let { Part.PLAIN to it }, p.bidder?.let { Part.PLAIN to it },
        )
    }

    fun docx(d: Dossier, issue: Issue): ByteArray {
        val w = Wording(d.project.language, d.project.digits)
        XWPFDocument().use { doc ->
            doc.document.body.addNewSectPr().apply {
                addNewPgSz().apply { orient = STPageOrientation.PORTRAIT; this.w = BigInteger.valueOf(11906); h = BigInteger.valueOf(16838) }
                addNewPgMar().apply { listOf<(Any) -> Unit>(::setTop, ::setBottom, ::setLeft, ::setRight).forEach { it(BigInteger.valueOf(1300)) } }
            }
            val word = WordText(w)
            if (issue.draft) word.write(doc.createParagraph(), w["draft"], bold = true, color = "9C1C1C")
            parts(d, issue, w).forEach { (kind, text) ->
                val p = doc.createParagraph()
                word.write(p, text, bold = kind == Part.SENDER || kind == Part.SUBJECT, size = if (kind == Part.SENDER) 15 else 11)
                if (kind != Part.PLAIN) p.spacingAfter = 200
                if (kind == Part.SUBJECT) p.spacingBefore = 160
            }
            return OfficeFiles.finish(doc, w["letter"], d, issue)
        }
    }
}
