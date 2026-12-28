package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import com.rfp.service.CatalogBatchResult
import com.rfp.service.CatalogChunker
import com.rfp.service.LlmException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ChunkReaderTest {

    private data class Asked(val text: String, val already: List<String>, val only: List<String>)
    private val asked = mutableListOf<Asked>()

    private fun code(n: Int) = "1SDA${100000 + n}R1"
    private fun breaker(n: Int, amps: Any = n) = ParsedProduct("Breaker", "Breaker $n", code(n), null, null, mapOf("item_no" to code(n), "rated_current_a" to amps))
    private fun page(range: IntRange) = "In (A) Ordering code\n" + range.joinToString("\n") { "$it ${code(it)}" }
    private fun chunk(vararg pages: IntRange) = CatalogChunker.chunkWithPages(pages.joinToString("\u000C") { page(it) }, 100_000).single()

    private fun reader(fatal: Boolean = false, answer: (Asked) -> CatalogBatchResult) =
        ChunkReader({ fatal }) { text, already, only -> Asked(text, already, only).let { asked += it; answer(it) } }
    private fun answer(products: List<ParsedProduct>, truncated: Boolean = false) = CatalogBatchResult(products, truncated)
    private fun numbers(codes: List<String>) = codes.map { it.substring(4, 10).toInt() - 100000 }

    @Test
    fun `no products about pages full of codes is asked again, page by page`() {
        val read = reader { a -> if (a.only.isEmpty()) answer(emptyList()) else answer(numbers(a.only).map { breaker(it) }) }.read(chunk(1..60, 61..120), null, ReadCodes())

        assertThat(read.products.map { it.mpn }).containsExactlyElementsOf((1..120).map(::code))
        assertThat(asked.drop(1).map { it.text }).containsExactly(page(1..60), page(61..120))
        assertThat(read.cutOff).isFalse()
    }

    @Test
    fun `after a cut-off answer only the missing codes are asked for, and repeats with a neighbour's figure are not taken`() {
        val read = reader { a -> if (a.only.isEmpty()) answer((1..30).map { breaker(it) }, truncated = true) else answer((1..40).map { breaker(it, amps = it + 1) }) }.read(chunk(1..40), null, ReadCodes())

        assertThat(asked[1].only).containsExactlyElementsOf((31..40).map(::code))
        assertThat(asked[1].already).isEmpty()
        assertThat(read.products).hasSize(40)
        assertThat(read.products.take(30).map { it.attributes["rated_current_a"] }).containsExactlyElementsOf((1..30).toList())
        assertThat(read.cutOff).isFalse()
    }

    @Test
    fun `a model that keeps finding nothing is asked twice and not for ever`() {
        val read = reader { answer(emptyList()) }.read(chunk(1..60, 61..120, 121..180), null, ReadCodes())

        assertThat(read.products).isEmpty()
        assertThat(asked).hasSize(3)
    }

    @Test
    fun `an index of products read elsewhere is not asked about again`() {
        reader { answer(emptyList()) }.read(chunk(1..60), null, ReadCodes().with((1..60).map { breaker(it) }))

        assertThat(asked).hasSize(1)
    }

    @Test
    fun `rows an earlier import lost are read, and nothing else of that chunk`() {
        val read = reader { a -> answer(numbers(a.only).map { breaker(it) }) }.read(chunk(1..40), (1..20).map { breaker(it) }, ReadCodes())

        assertThat(asked.single().only).containsExactlyElementsOf((21..40).map(::code))
        assertThat(read.products).hasSize(40)
    }

    @Test
    fun `an earlier import that read everything costs no call`() {
        assertThat(reader { answer(emptyList()) }.read(chunk(1..40), (1..40).map { breaker(it) }, ReadCodes()).calls).isZero()
    }

    @Test
    fun `an error on the way keeps what was read and says that it is not all`() {
        val read = reader { a -> if (a.only.isEmpty()) answer((1..30).map { breaker(it) }, truncated = true) else throw LlmException("timeout") }.read(chunk(1..40), null, ReadCodes())

        assertThat(read.products).hasSize(30)
        assertThat(read.cutOff).isTrue()
        assertThatThrownBy { reader(fatal = true) { a -> if (a.only.isEmpty()) answer(emptyList()) else throw LlmException("LLM API error 401") }.read(chunk(1..40), null, ReadCodes()) }.isInstanceOf(LlmException::class.java)
    }

    private fun motor(type: String, kw: Double) = ParsedProduct("Motor", type, type, null, null, mapOf("power_kw" to kw))

    @Test
    fun `where nothing looks like an order code, a type gets as many ratings as the page prints it`() {
        val text = "K21R 90 S4 1.1\nK21R 90 S4 1.5\nK21R 90 L4 2.2"
        val answers = ArrayDeque(listOf(answer(listOf(motor("K21R 90 S4", 1.1)), true), answer(listOf(motor("K21R 90 S4", 1.5), motor("K21R 90 L4", 2.2)), true), answer(listOf(motor("K21R 90 S4", 2.2), motor("K21R 90 L4", 1.5)), true)))
        val read = reader { answers.removeFirst() }.read(CatalogChunker.chunkWithPages(text, 1000).single(), null, ReadCodes())

        assertThat(read.products.map { it.name to it.attributes["power_kw"] }).containsExactly("K21R 90 S4" to 1.1, "K21R 90 S4" to 1.5, "K21R 90 L4" to 2.2)
        assertThat(read.cutOff).isTrue()
    }

    @Test
    fun `one code printed once and read with two figures keeps neither`() {
        val (kept, disputed) = Disputed.settle(listOf(breaker(1, 160).copy(price = 5.toBigDecimal(), currency = "INR"), breaker(1, 320).let { it.copy(attributes = it.attributes + ("poles" to 3)) }, breaker(2, 200)), page(1..2))

        assertThat(kept.map { it.attributes }).containsExactly(mapOf("item_no" to code(1), "poles" to 3), breaker(2, 200).attributes)
        assertThat(kept[0].price).isEqualByComparingTo("5")
        assertThat(disputed.single().values).isEqualTo(mapOf("rated_current_a" to (160 to 320)))
    }

    @Test
    fun `two prices for one row leave it without a price, and a type printed twice keeps both ratings`() {
        val (kept, disputed) = Disputed.settle(listOf(breaker(1).copy(price = 5.toBigDecimal()), breaker(1).copy(price = 6.toBigDecimal())), page(1..1))
        assertThat(kept.single().price).isNull()
        assertThat(disputed.single().price).isTrue()

        val motors = listOf(motor("K21R 90 S4", 1.1), motor("K21R 90 S4", 1.5))
        assertThat(Disputed.settle(motors, "K21R 90 S4 1.1\nK21R 90 S4 1.5")).isEqualTo(motors to emptyList<Disputed>())
    }
}
