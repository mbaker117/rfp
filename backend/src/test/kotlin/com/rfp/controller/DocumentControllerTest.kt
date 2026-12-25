package com.rfp.controller

import com.ninjasquad.springmockk.MockkBean
import com.rfp.config.SecurityConfig
import com.rfp.domain.Tender
import com.rfp.repository.TenderRepository
import com.rfp.security.JwtUtil
import com.rfp.service.documents.*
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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*
import java.util.Optional

@WebMvcTest(DocumentController::class)
@Import(SecurityConfig::class)
class DocumentControllerTest {
    @Autowired lateinit var mvc: MockMvc
    @MockkBean lateinit var tenderRepo: TenderRepository
    @MockkBean lateinit var documents: DocumentService
    @MockkBean lateinit var jwtUtil: JwtUtil

    private val mine = Tender(id = 1L, userId = 1L, filename = "a", fileType = "pdf", status = "done")

    @BeforeEach
    fun setUp() {
        every { tenderRepo.findById(1L) } returns Optional.of(mine)
        every { tenderRepo.findById(2L) } returns Optional.of(mine.copy(id = 2L, userId = 2L))
    }

    @Test
    @WithMockUser(username = "1")
    fun `somebody else's documents are out of reach, whatever is asked`() {
        listOf(get("/rfp/2/documents"), put("/rfp/2/documents/setup").contentType(MediaType.APPLICATION_JSON).content("{}"), post("/rfp/2/documents/revisions"), get("/rfp/2/documents/revisions/1/quote"))
            .forEach { mvc.perform(it).andExpect(status().isForbidden) }
        verify { documents wasNot Called }
    }

    @Test
    @WithMockUser(username = "1")
    fun `a file is downloaded under its own name, and an unknown one is not found`() {
        every { documents.file(mine, 3, DocumentKind.MATRIX_DOCX) } returns DocumentFile("m-DRAFT.docx", DocumentKind.MATRIX_DOCX.contentType, byteArrayOf(1, 2))
        mvc.perform(get("/rfp/1/documents/revisions/3/matrix_docx")).andExpect(status().isOk).andExpect(content().bytes(byteArrayOf(1, 2)))
            .andExpect(header().string("Content-Disposition", "attachment; filename=m-DRAFT.docx"))
        mvc.perform(get("/rfp/1/documents/revisions/3/secrets")).andExpect(status().isNotFound)
    }

    @Test
    @WithMockUser(username = "1")
    fun `preparing while the tender is read is a conflict`() {
        every { documents.prepare(mine, 1L) } throws ReviewConflictException("This tender is still being processed")
        mvc.perform(post("/rfp/1/documents/revisions")).andExpect(status().isConflict)
    }
}
