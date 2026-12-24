package com.rfp.service.catalog

import com.rfp.domain.Document
import com.rfp.harness.FixtureDocuments
import com.rfp.harness.FixtureLoader
import com.rfp.repository.DocumentRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Stage A1 (§4.2): *"Hash file → dedupe → document row. Same hash = no-op (idempotency)."*
 *
 * Built because A7 needs it: the reviewer's source crop is rendered from the original file, and until now an
 * uploaded catalog was parsed and discarded — so every anchor pointed at a page that no longer existed and
 * rule 4's traceability was a promise the system could not honour.
 */
class DocumentStoreTest {

    private val repo = mockk<DocumentRepository>()
    private val saved = mutableListOf<Document>()

    private fun store(dir: Path): DocumentStore {
        saved.clear()
        every { repo.save(any()) } answers {
            firstArg<Document>().copy(id = saved.size + 1L).also { saved += it }
        }
        return DocumentStore(repo, dir.toString())
    }

    @Test
    fun `a new file is stored and registered`(@TempDir dir: Path) {
        every { repo.findByFileHash(any()) } returns null

        val (document, existed) = store(dir).register("catalog bytes".toByteArray(), "cat.pdf", Document.Kind.CATALOG)

        assertThat(existed).isFalse()
        assertThat(document.filename).isEqualTo("cat.pdf")
        assertThat(document.byteSize).isEqualTo(13)
        assertThat(document.fileHash).hasSize(64)
        assertThat(Files.exists(Path.of(java.net.URI(document.storageUri)))).isTrue()
    }

    @Test
    fun `the same bytes twice is a no-op, which is what makes A1 idempotent`(@TempDir dir: Path) {
        val first = Document(
            id = 1, fileHash = "abc", filename = "cat.pdf", byteSize = 13,
            kind = Document.Kind.CATALOG, storageUri = "file:///x",
        )
        every { repo.findByFileHash(any()) } returns first

        val (document, existed) = store(dir).register("catalog bytes".toByteArray(), "cat.pdf", Document.Kind.CATALOG)

        // A second upload of the same edition must not pay for a second parse.
        assertThat(existed).isTrue()
        assertThat(document.id).isEqualTo(1)
        verify(exactly = 0) { repo.save(any()) }
    }

    @Test
    fun `the hash is the path, so one file is stored once`(@TempDir dir: Path) {
        every { repo.findByFileHash(any()) } returns null
        val s = store(dir)

        val (a, _) = s.register("same".toByteArray(), "a.pdf", Document.Kind.CATALOG)
        val (b, _) = s.register("same".toByteArray(), "b.pdf", Document.Kind.PRICE_LIST)

        // Two rows, because the repository said it had not seen the hash; one file on disk either way.
        assertThat(a.storageUri).isEqualTo(b.storageUri)
        assertThat(Files.walk(dir).filter { Files.isRegularFile(it) }.count()).isEqualTo(1)
    }

    @Test
    fun `an empty file is refused rather than registered`(@TempDir dir: Path) {
        every { repo.findByFileHash(any()) } returns null

        assertThatThrownBy { store(dir).register(ByteArray(0), "nothing.pdf", Document.Kind.CATALOG) }
            .hasMessageContaining("empty file")
    }

    @Test
    fun `stored bytes come back byte for byte`(@TempDir dir: Path) {
        every { repo.findByFileHash(any()) } returns null
        val s = store(dir)
        val pdf = FixtureDocuments.bytesFor(
            FixtureLoader().load().single { it.slug == "page-spanning-table" }.fixture
        ).first

        val (document, _) = s.register(pdf, "boq.pdf", Document.Kind.CATALOG)

        assertThat(s.bytesOf(document)).isEqualTo(pdf)
    }

    @Test
    fun `a registered row whose file is gone returns null rather than empty bytes`(@TempDir dir: Path) {
        val document = Document(
            id = 1, fileHash = "deadbeef", filename = "gone.pdf", byteSize = 10,
            kind = Document.Kind.CATALOG, storageUri = "file:///gone",
        )

        // Silence here would surface later as a blank source crop, which a reviewer reads as "no evidence" —
        // a claim about the document rather than about a missing file.
        assertThat(store(dir).bytesOf(document)).isNull()
    }
}
