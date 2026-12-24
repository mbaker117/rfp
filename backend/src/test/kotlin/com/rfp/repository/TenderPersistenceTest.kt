package com.rfp.repository

import com.rfp.domain.AppUser
import com.rfp.domain.Document
import com.rfp.domain.Tender
import com.rfp.domain.TenderLine
import com.rfp.service.catalog.DocumentStore
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** What only a real Postgres can show: the V22 columns, their constraints and the reference count. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class TenderPersistenceTest(
    @Autowired val userRepo: AppUserRepository,
    @Autowired val tenderRepo: TenderRepository,
    @Autowired val lineRepo: TenderLineRepository,
    @Autowired val documentRepo: DocumentRepository,
    @Autowired val em: EntityManager,
) {
    private fun tender(documentId: Long? = null): Tender {
        val user = userRepo.save(AppUser(username = "t-${UUID.randomUUID()}", passwordHash = "x"))
        return tenderRepo.save(Tender(userId = user.id, filename = "boq.pdf", fileType = "pdf", documentId = documentId))
    }

    @Test
    fun `a line keeps its anchor, contract and reasons, and comes back in document order`() {
        val tender = tender()
        fun line(no: String, position: Int) = lineRepo.save(TenderLine(
            tender = tender, lineNo = no, rawText = "x", position = position, needsReview = true, reviewReasons = arrayOf("qty_missing", "hidden_row"),
            sourceAnchor = """{"page":2,"bbox":[1.0,2.0,3.0,4.0]}""", extracted = """{"line_no":"$no"}""",
        ))
        line("1.2", 2)
        line("1.1", 1)
        em.flush(); em.clear()

        val lines = lineRepo.findByTenderId(tender.id)
        assertThat(lines.map { it.lineNo }).containsExactly("1.1", "1.2")
        assertThat(lines[0].reviewReasons).containsExactly("qty_missing", "hidden_row")
        assertThat(lines[0].sourceAnchor).contains("\"bbox\"")
    }

    @Test
    fun `a tender can be queued for matching again`() {
        val tender = tender()
        tenderRepo.saveAndFlush(tender.copy(status = "pending_match"))
        assertThat(tenderRepo.findById(tender.id).orElseThrow().status).isEqualTo("pending_match")
    }

    @Test
    fun `a tender's file goes with its last tender, not before`(@TempDir dir: Path) {
        val store = DocumentStore(documentRepo, dir.toString())
        val (document, _) = store.register("tender ${UUID.randomUUID()}".toByteArray(), "boq.pdf", Document.Kind.TENDER)
        val first = tender(document.id)
        val second = tender(document.id)
        fun files() = Files.walk(dir).use { s -> s.filter(Files::isRegularFile).count() }

        tenderRepo.delete(first); tenderRepo.flush()
        store.removeIfUnused(document.id)
        assertThat(files()).isEqualTo(1)

        tenderRepo.delete(second); tenderRepo.flush()
        store.removeIfUnused(document.id)
        em.flush()
        assertThat(files()).isZero()
        assertThat(documentRepo.findById(document.id)).isEmpty()
    }
}
