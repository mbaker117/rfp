package com.rfp.controller

import com.ninjasquad.springmockk.MockkBean
import com.rfp.domain.ProductClass
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.*
import com.rfp.security.JwtUtil
import com.rfp.service.catalog.DocumentStore
import com.rfp.service.catalog.SourceCropRenderer
import com.rfp.service.tender.ReviewConflictException
import com.rfp.service.tender.TenderReviewService
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.util.Optional

@WebMvcTest(TenderReviewController::class)
class TenderReviewControllerTest {

    @Autowired lateinit var mvc: MockMvc
    @MockkBean lateinit var tenderRepo: TenderRepository
    @MockkBean lateinit var lineRepo: TenderLineRepository
    @MockkBean lateinit var classRepo: ProductClassRepository
    @MockkBean lateinit var proposalRepo: ProposalRepository
    @MockkBean lateinit var reviewService: TenderReviewService
    @MockkBean lateinit var documentStore: DocumentStore
    @MockkBean lateinit var cropRenderer: SourceCropRenderer
    @MockkBean lateinit var jwtUtil: JwtUtil

    private val tender = Tender(id = 1L, userId = 1L, filename = "boq.pdf", fileType = "pdf", status = "done", documentId = 9L)
    private val line = TenderLine(id = 7L, tender = tender, lineNo = "1.1", rawText = "1.1 | MCCB", needsReview = true, reviewReasons = arrayOf("qty_missing"),
        sourceAnchor = """{"page":2,"bbox":[50,100,90,104]}""", extracted = """{"attributes":[{"name":"poles","value":4,"confidence":0.9,"source_span":"4P"}],"brand_mentions":[],"parts":[]}""")

    @BeforeEach
    fun setUp() {
        every { tenderRepo.findById(1L) } returns Optional.of(tender)
        every { lineRepo.findById(7L) } returns Optional.of(line)
        every { lineRepo.findByTenderId(1L) } returns listOf(line)
        every { classRepo.findAll() } returns listOf(ProductClass(name = "MCCB"))
        every { proposalRepo.findByTenderId(1L) } returns emptyList()
    }

    @Test
    @WithMockUser(username = "1")
    fun `the owner sees the lines with their reasons and evidence`() {
        mvc.perform(get("/rfp/1/review")).andExpect(status().isOk)
            .andExpect(jsonPath("$.lines[0].reasons[0]").value("qty_missing"))
            .andExpect(jsonPath("$.lines[0].hasCrop").value(true))
            .andExpect(jsonPath("$.lines[0].attributes[0].value").value("4"))
            .andExpect(jsonPath("$.classes[0]").value("MCCB"))
    }

    @Test
    @WithMockUser(username = "2")
    fun `nobody else can see, change or download anything of it`() {
        mvc.perform(get("/rfp/1/review")).andExpect(status().isForbidden)
        mvc.perform(get("/rfp/1/review/7/crop")).andExpect(status().isForbidden)
        mvc.perform(delete("/rfp/1/review/7").with(csrf())).andExpect(status().isForbidden)
        mvc.perform(post("/rfp/1/review/7/split").with(csrf())).andExpect(status().isForbidden)
        mvc.perform(patch("/rfp/1/review/7").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden)
        mvc.perform(post("/rfp/1/review/accept").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"lineIds":[7]}""")).andExpect(status().isForbidden)
        verify(exactly = 0) { reviewService.accept(any(), any(), any()); documentStore.bytesOf(any<Long>()) }
    }

    @Test
    @WithMockUser(username = "1")
    fun `the crop is the anchored row at full width with its neighbours, and 404 when there is none`() {
        every { documentStore.bytesOf(9L) } returns byteArrayOf(1)
        every { cropRenderer.crop(any(), """{"page":2,"bbox":[0.0,58.0,20000.0,146.0]}""") } returns byteArrayOf(5, 6)
        mvc.perform(get("/rfp/1/review/7/crop")).andExpect(status().isOk).andExpect(content().bytes(byteArrayOf(5, 6)))

        every { lineRepo.findById(7L) } returns Optional.of(line.copy(sourceAnchor = """{"sheet":"S","cell":"A2"}"""))
        mvc.perform(get("/rfp/1/review/7/crop")).andExpect(status().isNotFound)
    }

    @Test
    @WithMockUser(username = "1")
    fun `mistakes and conflicts come back with their reason`() {
        every { reviewService.edit(any(), 7L, any(), 1L) } throws IllegalArgumentException("'x' is not a quantity")
        mvc.perform(patch("/rfp/1/review/7").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"qty":"x"}"""))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("'x' is not a quantity"))
        every { reviewService.split(any(), 7L, 1L) } throws ReviewConflictException("busy")
        mvc.perform(post("/rfp/1/review/7/split").with(csrf())).andExpect(status().isConflict)
    }
}
