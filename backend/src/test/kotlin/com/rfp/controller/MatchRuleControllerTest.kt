package com.rfp.controller

import com.ninjasquad.springmockk.MockkBean
import com.rfp.config.SecurityConfig
import com.rfp.domain.MatchRule
import com.rfp.repository.AuditEventRepository
import com.rfp.security.JwtUtil
import com.rfp.service.matching.MatchRuleService
import com.rfp.service.matching.RuleDraft
import io.mockk.Called
import io.mockk.every
import io.mockk.verify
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

@WebMvcTest(MatchRuleController::class)
@Import(SecurityConfig::class)
class MatchRuleControllerTest {
    @Autowired lateinit var mvc: MockMvc
    @MockkBean lateinit var rules: MatchRuleService
    @MockkBean lateinit var auditRepo: AuditEventRepository
    @MockkBean lateinit var jwtUtil: JwtUtil

    private val body = """{"scope":"client","scopeRef":"X","type":"exclude","predicate":{"product":{"field":"brand","op":"eq","value":"ABB"}}}"""
    private fun create(json: String) = mvc.perform(post("/admin/match-rules").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json))

    @Test
    @WithMockUser(username = "7", roles = ["ADMIN"])
    fun `an admin writes a rule and switches it off`() {
        val rule = MatchRule(id = 3, scope = "client", scopeRef = "X", type = "exclude", predicate = """{"product":{"field":"brand","op":"eq","value":"ABB"}}""")
        every { rules.create(any(), 7L) } returns rule
        every { rules.setActive(3L, false, 7L) } returns rule.copy(active = false, version = 2)
        create(body).andExpect(status().isOk).andExpect(jsonPath("$.predicate.product.value").value("ABB"))
        verify { rules.create(RuleDraft("client", "X", "exclude", """{"product":{"field":"brand","op":"eq","value":"ABB"}}"""), 7L) }
        mvc.perform(patch("/admin/match-rules/3").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("""{"active":false}"""))
            .andExpect(jsonPath("$.active").value(false)).andExpect(jsonPath("$.version").value(2))
    }

    @Test
    @WithMockUser(username = "7", roles = ["ADMIN"])
    fun `a rule that cannot work comes back with the reason`() {
        every { rules.create(any(), any()) } throws IllegalArgumentException("Say which client this rule is for")
        create(body).andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("Say which client this rule is for"))
    }

    @Test
    @WithMockUser(username = "7")
    fun `an ordinary user can neither read nor write rules`() {
        mvc.perform(get("/admin/match-rules")).andExpect(status().isForbidden)
        create(body).andExpect(status().isForbidden)
        verify { rules wasNot Called }
    }
}
