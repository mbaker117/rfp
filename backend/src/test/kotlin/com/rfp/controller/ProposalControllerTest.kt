package com.rfp.controller

import com.ninjasquad.springmockk.MockkBean
import com.rfp.domain.Product
import com.rfp.domain.Proposal
import com.rfp.domain.Supplier
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.ProductPriceRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.ProposalRepository
import com.rfp.repository.TenderLineRepository
import com.rfp.repository.TenderRepository
import com.rfp.repository.TenderSupplierRepository
import com.rfp.security.JwtUtil
import com.rfp.service.MatchingEngineService
import com.rfp.service.ProposalDto
import com.rfp.service.ProposalService
import io.mockk.Called
import io.mockk.every
import io.mockk.verify
import io.mockk.just
import io.mockk.Runs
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

@WebMvcTest(ProposalController::class)
class ProposalControllerTest {

    @Autowired lateinit var mvc: MockMvc

    @MockkBean lateinit var proposalService: ProposalService
    @MockkBean lateinit var jwtUtil: JwtUtil
    @MockkBean lateinit var tenderLineRepo: TenderLineRepository
    @MockkBean lateinit var productRepo: ProductRepository
    @MockkBean lateinit var productPriceRepo: ProductPriceRepository
    @MockkBean lateinit var matching: MatchingEngineService
    @MockkBean lateinit var tenderSupplierRepo: TenderSupplierRepository
    @MockkBean lateinit var tenderRepo: TenderRepository
    @MockkBean lateinit var proposalRepo: ProposalRepository
    @MockkBean lateinit var proposalLineRepo: com.rfp.repository.ProposalLineRepository
    @MockkBean lateinit var corrections: com.rfp.service.matching.CorrectionService

    /** Tender 1 belongs to user 1 and holds proposal 1 and line 5; tender 2 is user 2's, with proposal 9 and line 8. */
    @BeforeEach
    fun setUp() {
        val mine = Tender(id = 1L, userId = 1L, filename = "a.pdf", fileType = "pdf")
        val theirs = mine.copy(id = 2L, userId = 2L)
        every { tenderRepo.findById(any()) } returns Optional.empty()
        every { tenderRepo.findById(1L) } returns Optional.of(mine)
        every { tenderRepo.findById(2L) } returns Optional.of(theirs)
        every { proposalRepo.findById(1L) } returns Optional.of(Proposal(id = 1L, tender = mine, variant = "PERFECT"))
        every { proposalRepo.findById(9L) } returns Optional.of(Proposal(id = 9L, tender = theirs, variant = "PERFECT"))
        every { tenderSupplierRepo.findSupplierIdsByTenderId(1L) } returns listOf(3L)
        every { productRepo.findById(any()) } returns Optional.empty()
        every { productRepo.findById(42L) } returns Optional.of(Product(id = 42L, supplier = Supplier(id = 3L, name = "S"), name = "p", source = "upload"))
        every { productRepo.findById(43L) } returns Optional.of(Product(id = 43L, supplier = Supplier(id = 4L, name = "Other"), name = "p", source = "upload"))
        every { tenderLineRepo.findById(5L) } returns Optional.of(TenderLine(id = 5L, tender = mine, rawText = "x"))
        every { tenderLineRepo.findById(8L) } returns Optional.of(TenderLine(id = 8L, tender = theirs, rawText = "x"))
    }

    private fun override(path: String) = patch(path).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"productId": 42}""")

    @Test
    @WithMockUser(username = "1")
    fun `another user's proposals cannot be listed, generated, changed or searched`() {
        mvc.perform(get("/rfp/2/proposals")).andExpect(status().isForbidden)
        mvc.perform(post("/rfp/2/proposals").with(csrf())).andExpect(status().isForbidden)
        mvc.perform(override("/rfp/2/proposals/9/lines/8")).andExpect(status().isForbidden)
        mvc.perform(get("/rfp/2/proposals/9/lines/8/search?q=x")).andExpect(status().isForbidden)
        verify { proposalService wasNot Called }
    }

    @Test
    @WithMockUser(username = "1")
    fun `another user's proposal or line cannot be reached through one's own tender`() {
        mvc.perform(override("/rfp/1/proposals/9/lines/5")).andExpect(status().isNotFound)
        mvc.perform(override("/rfp/1/proposals/1/lines/8")).andExpect(status().isNotFound)
        mvc.perform(get("/rfp/1/proposals/9/lines/8/search?q=x")).andExpect(status().isNotFound)
        verify { proposalService wasNot Called }
    }

    @Test
    @WithMockUser(username = "1")
    fun `a product of a supplier this tender does not use cannot be chosen`() {
        mvc.perform(patch("/rfp/1/proposals/1/lines/5").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"productId": 43}""")).andExpect(status().isNotFound)
        verify { proposalService wasNot Called }
    }

    @Test
    @WithMockUser(username = "1")
    fun `a tender that does not exist is not found`() {
        mvc.perform(get("/rfp/77/proposals")).andExpect(status().isNotFound)
    }

    @Test
    @WithMockUser(username = "1")
    fun `POST proposals triggers generation and returns generating status`() {
        every { proposalService.generateProposals(1L) } just Runs

        mvc.perform(post("/rfp/1/proposals").with(csrf()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("generating"))
    }

    @Test
    @WithMockUser(username = "1")
    fun `GET proposals returns list`() {
        every { proposalService.getProposals(1L) } returns listOf(
            ProposalDto(
                id = 1L, variant = "PERFECT", status = "READY",
                acceptanceRate = java.math.BigDecimal("89.00"),
                matchScore = java.math.BigDecimal("94.00"),
                isComplete = true, lines = emptyList()
            )
        )

        mvc.perform(get("/rfp/1/proposals"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].variant").value("PERFECT"))
            .andExpect(jsonPath("$[0].status").value("READY"))
            .andExpect(jsonPath("$[0].acceptanceRate").value(89.0))
    }

    @Test
    @WithMockUser(username = "1")
    fun `PATCH override returns ok`() {
        every { proposalService.overrideLine(1L, 5L, 42L) } just Runs

        mvc.perform(
            patch("/rfp/1/proposals/1/lines/5")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"productId": 42}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("ok"))
    }

    @Test
    @WithMockUser(username = "1")
    fun `an override with a reason is kept as a correction, one without is not`() {
        every { proposalService.overrideLine(1L, 5L, 42L) } just Runs
        every { proposalLineRepo.findByProposalIdAndLineId(1L, 5L) } returns null
        every { corrections.record(any(), any(), any(), any(), any(), any()) } returns com.rfp.service.matching.Learned("rule", 1L, "applied", "ok")
        mvc.perform(override("/rfp/1/proposals/1/lines/5")).andExpect(status().isOk)
        verify { corrections wasNot Called }
        mvc.perform(patch("/rfp/1/proposals/1/lines/5").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"productId":42,"reason":"preference","learnScope":"client"}"""))
            .andExpect(jsonPath("$.learned.status").value("applied"))
        verify { corrections.record(match { it.id == 5L }, null, match { it!!.id == 42L }, match { it.learnScope == "client" }, 1L, false) }
    }
}
