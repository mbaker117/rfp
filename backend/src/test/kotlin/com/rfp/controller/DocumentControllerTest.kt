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

@WebMvcTest(DocumentController::class, DocumentTemplateController::class)
@Import(SecurityConfig::class)
class DocumentControllerTest {
    @Autowired lateinit var mvc: MockMvc
    @MockkBean lateinit var tenderRepo: TenderRepository
    @MockkBean lateinit var documents: DocumentService
    @MockkBean lateinit var datasheets: DatasheetService
    @MockkBean lateinit var templates: TemplateService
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
        listOf(get("/rfp/2/documents"), put("/rfp/2/documents/setup").contentType(MediaType.APPLICATION_JSON).content("{}"), post("/rfp/2/documents/revisions"), post("/rfp/2/documents/letter/draft"), put("/rfp/2/documents/letter").contentType(MediaType.APPLICATION_JSON).content("""{"body":"x"}"""), get("/rfp/2/documents/revisions/1/quote"),
            multipart("/rfp/2/documents/datasheets").file("files", byteArrayOf(1)), multipart("/rfp/2/documents/datasheets/9").file("file", byteArrayOf(1)), delete("/rfp/2/documents/datasheets/9"))
            .forEach { mvc.perform(it).andExpect(status().isForbidden) }
        verify { listOf(documents, datasheets) wasNot Called }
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

    @Test
    @WithMockUser(username = "1")
    fun `a data sheet is attached only to a product the tender offers`() {
        val product = DossierProduct(9, "N", "Breaker", "S", "S", false)
        every { documents.offered(mine) } returns listOf(product)
        every { documents.overview(mine) } returns DocumentsDto(SetupBody(), null, emptyList(), 1, emptyList(), emptyList(), false)
        every { datasheets.attach(mine, product, any(), "2-3", false, 1L, false) } returns com.rfp.domain.ProductDatasheet(productId = 9, documentId = 1, pageFrom = 2, pageTo = 3)
        val file = org.springframework.mock.web.MockMultipartFile("file", "C:\\x\\n.pdf", "application/pdf", byteArrayOf(1))
        mvc.perform(multipart("/rfp/1/documents/datasheets/9").file(file).param("pages", "2-3")).andExpect(status().isOk)
        verify { datasheets.attach(mine, product, match { it.name == "n.pdf" }, "2-3", false, 1L, false) }
        mvc.perform(multipart("/rfp/1/documents/datasheets/8").file(file)).andExpect(status().isNotFound)
    }

    @Test
    @WithMockUser(username = "1")
    fun `a missing source is told, not hidden`() {
        every { documents.prepare(mine, 1L) } throws MissingSourceException("The file a.pdf is missing from the document store")
        mvc.perform(post("/rfp/1/documents/revisions")).andExpect(status().isConflict).andExpect(jsonPath("$.error").value("The file a.pdf is missing from the document store"))
    }

    @Test
    @WithMockUser(username = "1")
    fun `an ordinary user cannot change the templates everybody uses`() {
        listOf(get("/admin/document-templates"), multipart("/admin/document-templates/letter/en").file("file", byteArrayOf(1)), delete("/admin/document-templates/1")).forEach { mvc.perform(it).andExpect(status().isForbidden) }
        verify { templates wasNot Called }
    }

    @Test
    @WithMockUser(username = "1", roles = ["ADMIN"])
    fun `an admin is told everything that is wrong with a template`() {
        every { templates.upload(TemplateContract.QUOTE, "ar", any(), 1L) } throws TemplateException(listOf("One.", "Two."))
        mvc.perform(multipart("/admin/document-templates/quote/ar").file("file", byteArrayOf(1))).andExpect(status().isBadRequest).andExpect(jsonPath("$.problems.length()").value(2)).andExpect(jsonPath("$.error").value("One. Two."))
        mvc.perform(multipart("/admin/document-templates/pack/ar").file("file", byteArrayOf(1))).andExpect(status().isNotFound)
        mvc.perform(get("/admin/document-templates/sample/letter/en")).andExpect(status().isOk).andExpect(header().string("Content-Disposition", "attachment; filename=template-en-cover-letter.docx"))
        mvc.perform(get("/admin/document-templates/sample/letter/fr")).andExpect(status().isBadRequest)
    }
}
