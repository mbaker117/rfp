package com.rfp.service.embedding

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class EmbeddingClientTest {

    @Test
    fun `embeds in order, in batches the server accepts, and reports the model it really runs`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"model_id":"BAAI/bge-m3","max_client_batch_size":32}"""))
            server.enqueue(MockResponse().setBody((0 until 32).joinToString(",", "[", "]") { "[$it.0,1.0]" }))
            server.enqueue(MockResponse().setBody("[[32.0,1.0]]"))
            val client = EmbeddingClient(server.url("/").toString())

            assertThat(client.model()).isEqualTo("BAAI/bge-m3")
            val vectors = client.embed((0..32).map { "text $it" })
            assertThat(vectors.map { it[0] }).isEqualTo((0..32).map { it.toFloat() })
            server.takeRequest()
            assertThat(server.takeRequest().body.readUtf8()).contains("\"text 0\"").contains("\"normalize\":true")
        }
    }

    @Test
    fun `an answer that does not match the question is refused`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("[[1.0]]"))
            server.enqueue(MockResponse().setResponseCode(503).setBody("overloaded"))
            val client = EmbeddingClient(server.url("/").toString())
            assertThatThrownBy { client.embed(listOf("a", "b")) }.hasMessageContaining("asked for 2")
            assertThatThrownBy { client.embed(listOf("a")) }.hasMessageContaining("503")
        }
        assertThat(EmbeddingClient("").configured).isFalse()
    }

    @Test
    fun `the mean of unit vectors is a unit vector`() {
        val mean = EmbeddingClient.mean(listOf(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)))
        assertThat(mean[0]).isCloseTo(0.7071f, org.assertj.core.data.Offset.offset(0.001f))
        assertThat(mean[0]).isEqualTo(mean[1])
    }
}
