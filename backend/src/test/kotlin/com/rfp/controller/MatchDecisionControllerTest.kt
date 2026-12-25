package com.rfp.controller

import com.ninjasquad.springmockk.MockkBean
import com.rfp.config.SecurityConfig
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.repository.ProductClassRepository
import com.rfp.repository.ProductRepository
import com.rfp.repository.TenderLineRepository
import com.rfp.repository.TenderRepository
import com.rfp.security.JwtUtil
import com.rfp.service.matching.*
import com.rfp.service.tender.ReviewConflictException
import io.mockk.Called
import io.mockk.every
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.util.Optional

@WebMvcTest(MatchDecisionController::class, MatchAliasController::class)
@Import(SecurityConfig::class)
class MatchDecisionControllerTest {
    @Autowired lateinit var mvc: MockMvc
    @MockkBean lateinit var tenderRepo: TenderRepository
    @MockkBean lateinit var lineRepo: TenderLineRepository
    @MockkBean lateinit var finder: ProductFinder
    @MockkBean lateinit var corrections: CorrectionService
    @MockkBean lateinit var aliases: MatchAliasService
    @MockkBean lateinit var productRepo: ProductRepository
    @MockkBean lateinit var classRepo: ProductClassRepository
    @MockkBean lateinit var jwtUtil: JwtUtil

    private val mine = Tender(id = 1L, userId = 1L, filename = "a", fileType = "pdf", status = "done")

    @BeforeEach
    fun setUp() {
        every { tenderRepo.findById(1L) } returns Optional.of(mine)
        every { tenderRepo.findById(2L) } returns Optional.of(mine.copy(id = 2L, userId = 2L))
    }

    private fun decide(tender: Int, body: String = """{"productId":9,"reason":"preference","learnScope":"client"}""") =
        mvc.perform(put("/rfp/$tender/lines/5/decision").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))

    @Test
    @WithMockUser(username = "1")
    fun `the owner decides, as an ordinary user, and is told what was learned`() {
        every { corrections.decide(mine, 5L, any(), 1L, false) } returns DecisionResult("product", 9L, null, Learned("rule", 3L, "no_effect", "why"))
        decide(1).andExpect(status().isOk).andExpect(jsonPath("$.learned.status").value("no_effect"))
        verify { corrections.decide(mine, 5L, DecisionRequest("product", 9L, "preference", "client"), 1L, false) }
    }

    @Test
    @WithMockUser(username = "1")
    fun `nobody decides on someone else's tender, and synonyms are for admins`() {
        decide(2).andExpect(status().isForbidden)
        mvc.perform(delete("/rfp/2/lines/5/decision").with(csrf())).andExpect(status().isForbidden)
        mvc.perform(get("/admin/match-aliases")).andExpect(status().isForbidden)
        mvc.perform(post("/rfp/2/decisions/accept").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"lineIds":[5]}""")).andExpect(status().isForbidden)
        mvc.perform(get("/rfp/2/lines/5/search?q=x")).andExpect(status().isForbidden)
        verify { listOf(corrections, aliases, finder) wasNot Called }
    }

    @Test
    @WithMockUser(username = "1")
    fun `a search is for a line of one's own tender`() {
        val theirs = mine.copy(id = 2L, userId = 2L)
        every { lineRepo.findById(5L) } returns Optional.of(TenderLine(id = 5L, tender = mine, rawText = "x"))
        every { lineRepo.findById(8L) } returns Optional.of(TenderLine(id = 8L, tender = theirs, rawText = "x"))
        every { finder.search(any(), "abb") } returns listOf(SearchResultDto(9, "p", null, 50, Answer.DEVIATION, listOf("poles"), true, null, "JOD", "S"))
        mvc.perform(get("/rfp/1/lines/5/search?q=abb")).andExpect(status().isOk).andExpect(jsonPath("$[0].notConfirmed[0]").value("poles")).andExpect(jsonPath("$[0].ruledOut").value(true))
        mvc.perform(get("/rfp/1/lines/8/search?q=abb")).andExpect(status().isNotFound)
    }

    @Test
    @WithMockUser(username = "1", roles = ["ADMIN"])
    fun `an admin's decision counts as one, and a busy tender is a conflict`() {
        every { corrections.decide(any(), any(), any(), any(), true) } throws ReviewConflictException("busy")
        decide(1).andExpect(status().isConflict).andExpect(jsonPath("$.error").value("busy"))
    }
}
