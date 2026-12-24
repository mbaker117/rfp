package com.rfp.service.tender

import com.rfp.domain.TenderWindowCache
import com.rfp.repository.TenderWindowCacheRepository
import com.rfp.service.LlmResponse
import com.rfp.service.LlmService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class CachedWindowReaderTest {
    private val stored = mutableMapOf<String, TenderWindowCache>()
    private val repo = mockk<TenderWindowCacheRepository> {
        every { findByCacheKey(any()) } answers { stored[firstArg()] }
        every { save(any()) } answers { firstArg<TenderWindowCache>().also { stored[it.cacheKey] = it } }
    }
    private var model = "haiku"
    private val llm = mockk<LlmService> { every { tenderModels() } answers { model } }
    private val reader = CachedWindowReader(llm, repo)
    private val good = """{"skips":[{"rows":[1],"reason":"heading"}]}"""

    @Test
    fun `the same window is paid for once, another window or another model is not served its answer`() {
        every { llm.readTenderWindow(any(), any()) } returns LlmResponse(good, truncated = false)

        assertThat(listOf(reader.read("s", "a"), reader.read("s", "a")).map { it.text }).containsOnly(good)
        verify(exactly = 1) { llm.readTenderWindow(any(), any()) }

        reader.read("s", "b")
        model = "sonnet"
        reader.read("s", "a")
        verify(exactly = 3) { llm.readTenderWindow(any(), any()) }
    }

    @Test
    fun `an answer that was cut off or says nothing is asked for again`() {
        every { llm.readTenderWindow(any(), any()) } returnsMany listOf(LlmResponse(good, truncated = true), LlmResponse("Sorry", false), LlmResponse(good, false))
        repeat(4) { reader.read("s", "a") }
        verify(exactly = 3) { llm.readTenderWindow(any(), any()) }
    }

    @Test
    fun `failing to store an answer does not lose it`() {
        every { llm.readTenderWindow(any(), any()) } returns LlmResponse(good, truncated = false)
        every { repo.save(any()) } throws IllegalStateException("duplicate key")
        assertThat(reader.read("s", "a").text).isEqualTo(good)
    }
}
