package com.rfp.service.catalog

import com.rfp.domain.ClassAlias
import com.rfp.domain.ClassEmbedding
import com.rfp.domain.ProductClass
import com.rfp.repository.*
import com.rfp.service.LlmService
import com.rfp.service.embedding.EmbeddingClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ClassMatcherTest {

    private val embeddings = mockk<EmbeddingClient>()
    private val embeddingRepo = mockk<ClassEmbeddingRepository>()
    private val aliasRepo = mockk<ClassAliasRepository>()
    private val classRepo = mockk<ProductClassRepository>()
    private val productRepo = mockk<ProductRepository>()
    private val llm = mockk<LlmService>()
    private val matcher = ClassMatcher(embeddings, embeddingRepo, aliasRepo, classRepo, productRepo, llm)

    private val motor = ProductClass(id = 1, name = "AC Motor")
    private val fuse = ProductClass(id = 2, name = "Fuse")
    private val stored = mutableListOf<ClassEmbedding>()
    private val aliases = mutableListOf<ClassAlias>()
    private val embedded = mutableListOf<String>()

    /** Points on a circle, so a test states how alike two texts are by their angle. */
    private val angles = mapOf("AC Motor" to 0.0, "Motor 1 HP" to 0.0, "Fuse" to 1.5, "Motor, AC" to 0.05,
        "Fused motor" to 0.75, "Office chair" to 3.0)

    private fun vector(text: String): FloatArray {
        val a = angles.getValue(text)
        return floatArrayOf(kotlin.math.cos(a).toFloat(), kotlin.math.sin(a).toFloat())
    }

    @BeforeEach
    fun setUp() {
        every { embeddings.configured } returns true
        every { embeddings.model() } returns "model-a"
        every { embeddings.embed(any()) } answers { firstArg<List<String>>().also { embedded += it }.map(::vector) }
        every { classRepo.findAll() } returns listOf(motor, fuse)
        every { productRepo.sampleNamesByClass(any(), any()) } returns listOf(arrayOf<Any>(1L, "Motor 1 HP"))
        every { embeddingRepo.findByModel(any()) } answers { stored.filter { it.model == firstArg() } }
        every { embeddingRepo.saveAll(any<Iterable<ClassEmbedding>>()) } answers {
            firstArg<Iterable<ClassEmbedding>>().toList().also { new -> stored.removeAll { s -> new.any { it.classId == s.classId && it.model == s.model } }; stored += new }
        }
        every { aliasRepo.findAll() } answers { aliases.toList() }
        every { aliasRepo.save(any()) } answers { firstArg<ClassAlias>().also { aliases += it } }
        every { llm.selectClass(any(), any(), any()) } returns null
    }

    @Test
    fun `another spelling of a class is filed under it, and remembered`() {
        val match = matcher.match(5, "Motor, AC", listOf("Motor 1 HP"))!!

        assertThat(match.productClass).isEqualTo(motor)
        assertThat(match.method).isEqualTo(ClassResolver.Method.EMBEDDING)
        assertThat(aliases.single().alias).isEqualTo("motor ac")
        verify(exactly = 0) { llm.selectClass(any(), any(), any()) }

        embedded.clear()
        assertThat(matcher.match(5, "MOTOR - AC", emptyList())!!.method).isEqualTo(ClassResolver.Method.ALIAS)
        assertThat(embedded).isEmpty()
    }

    @Test
    fun `a name between two classes is a model's choice from the list`() {
        every { llm.selectClass(any(), any(), any()) } answers { thirdArg<List<String>>().indexOf("Fuse") }
        val match = matcher.match(5, "Fused motor", emptyList())!!
        assertThat(match.productClass).isEqualTo(fuse)
        assertThat(match.method).isEqualTo(ClassResolver.Method.SELECTED)
        assertThat(aliases.single().source).isEqualTo(ClassAlias.Source.SELECTED)
    }

    @Test
    fun `a class the catalog does not have is not forced into the nearest one`() {
        assertThat(matcher.match(5, "Office chair", emptyList())).isNull()
        assertThat(aliases).isEmpty()
    }

    @Test
    fun `centroids are computed once, and again only for a class that changed or another model`() {
        matcher.match(5, "Office chair", emptyList())
        assertThat(embedded).contains("AC Motor", "Fuse")
        embedded.clear()
        matcher.match(5, "Office chair", emptyList())
        assertThat(embedded).containsExactly("Office chair")

        embedded.clear()
        every { productRepo.sampleNamesByClass(any(), any()) } returns emptyList()
        matcher.match(5, "Office chair", emptyList())
        assertThat(embedded).containsExactly("AC Motor", "Office chair")

        every { embeddings.model() } returns "model-b"
        matcher.match(5, "Office chair", emptyList())
        assertThat(stored.map { it.model to it.classId }).containsExactlyInAnyOrder(
            "model-a" to 1L, "model-a" to 2L, "model-b" to 1L, "model-b" to 2L)
    }

    @Test
    fun `without a server, or with one that fails, the import goes on as before`() {
        every { embeddings.configured } returns false
        assertThat(matcher.match(5, "Motor, AC", emptyList())).isNull()
        every { embeddings.configured } returns true
        every { embeddings.model() } throws java.io.IOException("connection refused")
        assertThat(matcher.match(5, "Motor, AC", emptyList())).isNull()
        verify(exactly = 0) { llm.selectClass(any(), any(), any()) }
    }

    @Test
    fun `a model that cannot answer is an abstention`() {
        every { llm.selectClass(any(), any(), any()) } throws RuntimeException("503")
        assertThat(matcher.match(5, "Fused motor", emptyList())).isNull()
    }

    @Test
    fun `what one supplier's catalog taught does not apply to another's, but a person's decision does`() {
        // A misleading file filed "circuit breaker" under Fuse for supplier 5.
        aliases += ClassAlias(alias = "circuit breaker", classId = 2, supplierId = 5, source = ClassAlias.Source.SELECTED, confidence = 0.75f)
        every { embeddings.configured } returns false

        assertThat(matcher.match(5, "Circuit Breaker", emptyList())!!.productClass).isEqualTo(fuse)
        assertThat(matcher.match(6, "Circuit Breaker", emptyList())).isNull()

        aliases += ClassAlias(alias = "circuit breaker", classId = 1, source = ClassAlias.Source.HUMAN, confidence = 1f)
        assertThat(matcher.match(6, "Circuit Breaker", emptyList())!!.productClass).isEqualTo(motor)
        assertThat(matcher.match(5, "Circuit Breaker", emptyList())!!.productClass).isEqualTo(motor)
    }

    @Test
    fun `a learned alias records whose catalog it came from`() {
        matcher.match(5, "Motor, AC", listOf("Motor 1 HP"))
        assertThat(aliases.single().supplierId).isEqualTo(5)
    }
}
