package com.rfp.service.documents

import com.fasterxml.jackson.databind.ObjectMapper
import com.rfp.domain.Tender
import com.rfp.service.LlmException
import com.rfp.service.LlmResponse
import com.rfp.service.LlmService
import com.rfp.service.llm.BudgetExceededException
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class CoverLetterTest {
    private val facts = LetterFacts.of(Dossiers.dossier())
    private val tender = Tender(id = 1, userId = 1, filename = "a", fileType = "pdf")
    private val prompts = mutableListOf<String>()
    private val good = "We submit our technical offer for Hospital extension, reference T-77. Of 4 items we offer 2; 1 item has deviations, listed in the deviation schedule."

    private fun writer(vararg answers: () -> String): LetterWriter {
        val left = answers.toMutableList()
        return LetterWriter(mockk<LlmService> {
            every { withTender(any(), any(), any<() -> Any>()) } answers { thirdArg<() -> Any>()() }
            every { draftCoverLetter(any(), any()) } answers { prompts += firstArg<String>() + secondArg<String>(); LlmResponse(left.removeAt(0)(), false) }
        })
    }

    private fun json(body: String) = ObjectMapper().writeValueAsString(mapOf("body" to body))

    @Test
    fun `the model is told counts and names, and nothing about products or money`() {
        assertThat(facts).isEqualTo(LetterFacts("Hospital extension", "T-77", "Ministry", "Dar", "Acme Trading", "R. Salem", items = 4, offered = 2, compliant = 1, withDeviations = 1, withUnconfirmedPoints = 0, notOffered = 2, makes = listOf("Schneider"), language = "en"))
        assertThat(writer({ json(good) }).draft(tender, facts)).isEqualTo(good to "model")
        assertThat(prompts.single()).contains("Hospital extension").doesNotContain("NSX100").doesNotContain("kA").doesNotContain("\"Acme\"")
    }

    @Test
    fun `an invented number is refused once, then the plain letter stands in`() {
        assertThat(writer({ json("$good Delivery takes 45 days.") }, { json(good) }).draft(tender, facts).second).isEqualTo("model")
        assertThat(prompts[1]).contains("refused: it states 45")
        val (body, source) = writer({ json("$good 45 days") }, { "no json" }).draft(tender, facts)
        assertThat(source).isEqualTo("standard")
        assertThat(LetterWriter.refusal(body, facts)).describedAs("the plain letter passes its own check").isNull()
    }

    @Test
    fun `without a model or without budget there is still a letter`() {
        listOf<() -> String>({ throw LlmException("down") }, { throw BudgetExceededException(BigDecimal.TEN, BigDecimal.ONE, "tender 1") }).forEach { failing ->
            assertThat(writer(failing).draft(tender, facts).second).isEqualTo("standard")
        }
    }

    @Test
    fun `what a model may not write is recognised`() {
        fun refused(body: String, f: LetterFacts = facts) = LetterWriter.refusal(body, f)
        assertThat(refused(good)).isNull()
        assertThat(refused("Too short.")).contains("short")
        assertThat(refused("Dear [Client name], $good")).contains("placeholder")
        assertThat(refused("$good All products are fully compliant.")).contains("full compliance")
        assertThat(refused("$good جميع المنتجات مطابقة")).describedAs("a word in the other language is no other language").isNull()
        assertThat(refused(good, facts.copy(language = "ar"))).contains("wrong language")
        assertThat(refused("$good ٤٥")).describedAs("in any digits").contains("45")
        assertThat(refused("$good All products are fully compliant.", facts.copy(compliant = 4))).isNull()
    }

    @Test
    fun `the plain letter is honest in both languages`() {
        val english = LetterWriter.standard(facts)
        assertThat(english).contains("4 items, of which we offer 2", "Items with deviations: 1", "Items we do not offer: 2").doesNotContain("{").doesNotContain("Every offered")
        val arabic = LetterWriter.standard(facts.copy(language = "ar"))
        assertThat(arabic).contains("انحرافات: 1").doesNotContain("{")
        assertThat(LetterWriter.refusal(arabic, facts.copy(language = "ar"))).isNull()
        assertThat(LetterWriter.standard(facts.copy(project = null, reference = null, items = 0, offered = 0, compliant = 0, withDeviations = 0, notOffered = 0, makes = emptyList()))).doesNotContain("null")
    }

    @Test
    fun `the letter leads the pack and is a Word file of its own`() {
        val d = Dossiers.dossier().copy(letter = DossierLetter("First words.\n\nSecond words.", approved = true, current = true), submission = true)
        assertThat(d.blockers()).isEmpty()
        Loader.loadPDF(SubmittalPack.render(d, Dossiers.issue(d)) { null }.bytes).use { doc ->
            val text = (1..2).map { n -> PDFTextStripper().apply { startPage = n; endPage = n; sortByPosition = true }.getText(doc) }
            assertThat(text[0]).contains("Acme Trading", "Date: 05/01/2027", "To: Ministry", "Attention: Dar", "Subject: Technical submittal - Hospital extension - T-77", "First words.", "Second words.", "Yours faithfully,", "R. Salem")
            assertThat(text[1]).contains("Contents").containsPattern("Cover letter\\s+1").containsPattern("Schedule of offered items\\s+3")
        }
        XWPFDocument(LetterDocument.docx(d, Dossiers.issue(d)).inputStream()).use { doc ->
            assertThat(doc.paragraphs.map { it.text }).containsExactly("Acme Trading", "Date: 05/01/2027", "To: Ministry", "Attention: Dar", "Subject: Technical submittal - Hospital extension - T-77", "First words.", "Second words.", "Yours faithfully,", "R. Salem", "Acme Trading")
        }
        assertThat(LetterDocument.docx(d, Dossiers.issue(d))).isEqualTo(LetterDocument.docx(d, Dossiers.issue(d)))
    }
}
