package com.rfp.service.tender

import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import com.rfp.service.*
import com.rfp.service.llm.BudgetExceededException
import com.rfp.service.llm.ModelRouter
import com.rfp.service.llm.NoVisionModelException
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import javax.imageio.ImageIO

class PageTranscriberTest {

    private val llm = mockk<LlmService> { every { transcriptionModels() } returns "m" }
    private val transcriber = PageTranscriber(llm, CachedWindowReader(llm, mockk {
        every { findByCacheKey(any()) } returns null
        every { save(any()) } answers { firstArg() }
    }))
    private val scan = FixtureDocuments.bytesFor(FixtureLoader().load().single { it.slug == "rotated-scan" }.fixture).first
    private val page = """{"rows":[["SECTION 11"],["Item","Description","Qty","Unit"],["11.1","Oxygen outlet","64","No."],["11.4","Outlet [illegible]","12","No."]]}"""

    private fun parse() = TenderStructureParser().parse(scan, "pdf", transcriber)

    @Test
    fun `a scanned page becomes rows in page order, under its own headings, and is marked as read from a picture`() {
        every { llm.transcribeTenderPage(any(), any(), any()) } returns LlmResponse(page, false)

        val structure = parse()

        assertThat(structure.unreadPages).isEmpty()
        val first = structure.open.single { it.itemNo == "11.1" }
        assertThat(first.value(ColumnRole.QTY)).isEqualTo("64")
        assertThat(first.fromImage).isTrue()
        assertThat(first.anchor.toMap()).isEqualTo(mapOf("page" to 1))
        // Page 2 has text, and continues the table that began in the picture.
        val later = structure.open.single { it.itemNo == "11.6" }
        assertThat(later.id).isGreaterThan(first.id)
        assertThat(later.fromImage).isFalse()
        assertThat(later.value(ColumnRole.QTY)).isEqualTo("4")
    }

    @Test
    fun `lines from a picture always go to a person, and illegible text says so`() {
        every { llm.transcribeTenderPage(any(), any(), any()) } returns LlmResponse(page, false)
        val lines = TenderInterpreter(emptyList()).interpret(parse()) { _, _ -> LlmResponse("{}", false) }.lines

        assertThat(lines.single { it.lineNo == "11.1" }.reasons).contains(ReviewReason.READ_FROM_IMAGE)
        assertThat(lines.single { it.lineNo == "11.4" }.reasons).contains(ReviewReason.GARBLED_TEXT)
    }

    @Test
    fun `a page that cannot be read is reported with the reason, and the other pages still are read`() {
        fun reason(answer: () -> LlmResponse): String? {
            every { llm.transcribeTenderPage(any(), any(), any()) } answers { answer() }
            return parse().also { assertThat(it.unreadPages).containsExactly(1); assertThat(it.open).isNotEmpty() }.unreadReason
        }
        assertThat(reason { LlmResponse("I cannot help with that", false) }).contains("could not be used")
        assertThat(reason { LlmResponse(page, true) }).contains("too dense")
        assertThat(reason { throw NoVisionModelException("t") }).contains("cannot read pictures")
        assertThat(reason { throw BudgetExceededException(BigDecimal.TEN, BigDecimal.ONE, "tender 1") }).contains("budget")
    }

    @Test
    fun `a refused call is not mistaken for an unreadable page`() {
        every { llm.transcribeTenderPage(any(), any(), any()) } throws LlmException("LLM API error 401: bad key")
        assertThatThrownBy { parse() }.hasMessageContaining("401")
    }

    @Test
    fun `a very large sheet is rendered at a size a model accepts`() {
        PDDocument().use { document ->
            document.addPage(PDPage(PDRectangle(5000f, 3000f)))
            val image = ImageIO.read(ByteArrayInputStream(PageTranscriber.render(document, 1).bytes))
            assertThat(maxOf(image.width, image.height)).isLessThanOrEqualTo(2201)
        }
        Loader.loadPDF(scan).use { assertThat(PageTranscriber.render(it, 1).mediaType).isEqualTo("image/png") }
    }

    @Test
    fun `each provider gets the picture in its own shape`() {
        MockWebServer().use { server ->
            val image = LlmImage(byteArrayOf(1, 2, 3), "image/png")
            server.enqueue(MockResponse().setBody("""{"content":[{"type":"text","text":"a"}]}"""))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"b"}}]}"""))
            val base = server.url("/v1/").toString()

            AnthropicLlmClient("k", "", "claude-haiku-5-5", base).callWithImage("s", "u", image)
            OpenAiLlmClient("k", "", "gpt-5-mini", base).callWithImage("s", "u", image)

            val content = List(2) { ObjectMapper().readTree(server.takeRequest().body.readUtf8())["messages"].last()["content"] }
            assertThat(content[0][0]["source"]["data"].asText()).isEqualTo("AQID")
            assertThat(content[0][1]["text"].asText()).isEqualTo("u")
            assertThat(content[1][0]["image_url"]["url"].asText()).isEqualTo("data:image/png;base64,AQID")
        }
    }

    @Test
    fun `a model that cannot see is never sent a picture`() {
        val blind = DeepSeekLlmClient("k", "", "", "http://127.0.0.1:1/")
        assertThatThrownBy { ModelRouter().call("t", blind, "s", "u", image = LlmImage(byteArrayOf(1), "image/png")) }
            .isInstanceOf(NoVisionModelException::class.java)
    }
}
