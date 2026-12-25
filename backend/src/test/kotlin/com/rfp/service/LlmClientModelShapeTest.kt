package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Claude 5 models take a different request shape than Sonnet 4.6 and earlier; the client adapts to it. */
class LlmClientModelShapeTest {

    private lateinit var server: MockWebServer
    private val mapper = ObjectMapper()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() = server.shutdown()

    private fun baseUrl() = server.url("/v1/").toString()

    private fun temperatureRejected() = MockResponse().setResponseCode(400).setBody(
        """{"type":"error","error":{"type":"invalid_request_error","message":"`temperature` is deprecated for this model."}}"""
    )

    private fun reply(vararg blocks: Map<String, String>) = MockResponse().setBody(
        mapper.writeValueAsString(mapOf("content" to blocks.toList(), "stop_reason" to "end_turn"))
    )

    private fun textBlock(text: String) = mapOf("type" to "text", "text" to text)

    @Test
    fun `a model that rejects temperature is retried without it and with thinking off`() {
        server.enqueue(temperatureRejected())
        server.enqueue(reply(textBlock("""{"products":[]}""")))

        val client = AnthropicLlmClient("key", "", "claude-sonnet-5", baseUrl())
        assertThat(client.call("sys", "user")).isEqualTo("""{"products":[]}""")

        val first = mapper.readTree(server.takeRequest().body.readUtf8())
        assertThat(first["temperature"]).isNotNull
        assertThat(first["thinking"]).isNull()
        val second = mapper.readTree(server.takeRequest().body.readUtf8())
        assertThat(second["temperature"]).isNull()
        assertThat(second["thinking"]["type"].asText()).isEqualTo("disabled")
    }

    @Test
    fun `a model that also refuses to stop thinking is asked for little effort instead`() {
        server.enqueue(temperatureRejected())
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"thinking.type: disabled is not supported on this model"}}"""))
        repeat(2) { server.enqueue(reply(textBlock("ok"))) }

        val client = AnthropicLlmClient("key", "", "claude-opus-5-6", baseUrl())
        repeat(2) { assertThat(client.call("sys", "user")).isEqualTo("ok") }

        val sent = (1..4).map { mapper.readTree(server.takeRequest().body.readUtf8()) }
        assertThat(sent.drop(2)).allSatisfy {
            assertThat(it["thinking"]).isNull()
            assertThat(it["temperature"]).isNull()
            assertThat(it["output_config"]["effort"].asText()).isEqualTo("low")
        }
        assertThat(server.requestCount).describedAs("learned once").isEqualTo(4)
    }

    @Test
    fun `instructions are kept for the next call only when that is asked for`() {
        server.enqueue(MockResponse().setBody("""{"content":[{"type":"text","text":"ok"}],"usage":{"input_tokens":50,"cache_read_input_tokens":4000,"cache_creation_input_tokens":100,"output_tokens":7}}"""))
        server.enqueue(reply(textBlock("ok")))
        val client = AnthropicLlmClient("key", "", "claude-sonnet-4-6", baseUrl())

        val answer = client.callCaching("the instructions", "user")
        client.callDetailed("the instructions", "user")

        assertThat(listOf(answer.inputTokens, answer.cachedTokens, answer.cacheWriteTokens, answer.outputTokens)).containsExactly(50, 4000, 100, 7)
        val (kept, plain) = (1..2).map { mapper.readTree(server.takeRequest().body.readUtf8())["system"] }
        assertThat(kept[0]["text"].asText()).isEqualTo("the instructions")
        assertThat(kept[0]["cache_control"]["type"].asText()).isEqualTo("ephemeral")
        assertThat(plain.isTextual).isTrue()
    }

    @Test
    fun `a batch carries the learned shape, and an answer that failed is null`() {
        server.enqueue(temperatureRejected()); server.enqueue(reply(textBlock("direct")))
        server.enqueue(MockResponse().setBody("""{"id":"msgbatch_1","processing_status":"in_progress"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"msgbatch_1","processing_status":"in_progress"}"""))
        server.enqueue(MockResponse().setBody("""{"id":"msgbatch_1","processing_status":"ended"}"""))
        server.enqueue(MockResponse().setBody("""{"custom_id":"b","result":{"type":"errored","error":{"type":"error","error":{"type":"invalid_request_error","message":"no"}}}}
{"custom_id":"a","result":{"type":"succeeded","message":{"content":[{"type":"text","text":"answer a"}],"stop_reason":"max_tokens","usage":{"input_tokens":3,"output_tokens":4}}}}
{"custom_id":"c","result":{"type":"expired"}}
"""))
        val client = AnthropicLlmClient("key", "", "claude-sonnet-5", baseUrl())
        client.call("sys", "user")

        val id = client.submitBatch(listOf(BatchRequest("a", "sys", "one"), BatchRequest("b", "sys", "two")))
        assertThat(listOf(client.batchEnded(id), client.batchEnded(id))).containsExactly(false, true)
        val answers = client.batchAnswers(id)

        assertThat(answers.keys).containsExactlyInAnyOrder("a", "b", "c")
        assertThat(answers["a"]).isEqualTo(LlmResponse("answer a", truncated = true, inputTokens = 3, outputTokens = 4))
        assertThat(listOf(answers["b"], answers["c"])).containsOnlyNulls()
        repeat(2) { server.takeRequest() }
        val sent = server.takeRequest()
        assertThat(sent.path).isEqualTo("/v1/messages/batches")
        val requests = mapper.readTree(sent.body.readUtf8())["requests"]
        assertThat(requests.map { it["custom_id"].asText() }).containsExactly("a", "b")
        assertThat(requests[0]["params"]["thinking"]["type"].asText()).isEqualTo("disabled")
        assertThat(requests[1]["params"]["messages"][0]["content"].asText()).isEqualTo("two")
        assertThat(server.takeRequest().let { it.method to it.path }).isEqualTo("GET" to "/v1/messages/batches/msgbatch_1")
        server.takeRequest()
        assertThat(server.takeRequest().path).isEqualTo("/v1/messages/batches/msgbatch_1/results")
    }

    @Test
    fun `cached tokens are not counted twice when the provider includes them in the prompt`() {
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":1000,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":800}}}"""))
        assertThat(OpenAiLlmClient("key", "", "gpt-5-mini", baseUrl()).callDetailed("s", "u").let { it.inputTokens to it.cachedTokens }).isEqualTo(200 to 800)
    }

    @Test
    fun `the new shape is remembered, so later calls skip the rejected request`() {
        server.enqueue(temperatureRejected())
        server.enqueue(reply(textBlock("one")))
        server.enqueue(reply(textBlock("two")))

        val client = AnthropicLlmClient("key", "", "claude-sonnet-5", baseUrl())
        client.call("sys", "user")
        assertThat(client.call("sys", "user again")).isEqualTo("two")

        assertThat(server.requestCount).isEqualTo(3)
        repeat(2) { server.takeRequest() }
        assertThat(mapper.readTree(server.takeRequest().body.readUtf8())["temperature"]).isNull()
    }

    @Test
    fun `the answer is read from the text block even when a thinking block comes first`() {
        server.enqueue(reply(mapOf("type" to "thinking", "thinking" to "considering"), textBlock("the answer")))

        assertThat(AnthropicLlmClient("key", "", "model", baseUrl()).call("sys", "user")).isEqualTo("the answer")
    }

    @Test
    fun `a response without a text block is an error, not a silent empty answer`() {
        server.enqueue(reply(mapOf("type" to "thinking", "thinking" to "still considering")))

        assertThatThrownBy { AnthropicLlmClient("key", "", "model", baseUrl()).call("sys", "user") }
            .isInstanceOf(LlmException::class.java)
    }

    private fun openAiReply(content: String?) = MockResponse().setBody(mapper.writeValueAsString(mapOf(
        "choices" to listOf(mapOf("message" to mapOf("content" to content), "finish_reason" to "stop"))
    )))

    @Test
    fun `deepseek is asked not to think, since thinking would eat the answer`() {
        server.enqueue(openAiReply("""{"products":[]}"""))

        DeepSeekLlmClient("key", "", "", baseUrl()).call("sys", "user")

        val body = mapper.readTree(server.takeRequest().body.readUtf8())
        assertThat(body["thinking"]["type"].asText()).isEqualTo("disabled")
        assertThat(body["model"].asText()).isEqualTo("deepseek-flash")   // the provider's default model
    }

    @Test
    fun `each provider takes its own key, falling back to the shared one`() {
        repeat(2) { server.enqueue(openAiReply("ok")) }

        DeepSeekLlmClient("deepseek-key", "shared-key", "", baseUrl()).call("sys", "user")
        DeepSeekLlmClient("", "shared-key", "", baseUrl()).call("sys", "user")

        assertThat(server.takeRequest().getHeader("Authorization")).isEqualTo("Bearer deepseek-key")
        assertThat(server.takeRequest().getHeader("Authorization")).isEqualTo("Bearer shared-key")
    }

    @Test
    fun `an openai model is not sent the thinking field`() {
        server.enqueue(openAiReply("""{"products":[]}"""))

        OpenAiLlmClient("key", "", "gpt-4o", baseUrl()).call("sys", "user")

        assertThat(mapper.readTree(server.takeRequest().body.readUtf8())["thinking"]).isNull()
    }

    @Test
    fun `an empty answer is retried once with thinking off`() {
        server.enqueue(openAiReply(""))
        server.enqueue(openAiReply("the answer"))

        assertThat(OpenAiLlmClient("key", "", "some-other-model", baseUrl()).call("sys", "user")).isEqualTo("the answer")

        assertThat(mapper.readTree(server.takeRequest().body.readUtf8())["thinking"]).isNull()
        assertThat(mapper.readTree(server.takeRequest().body.readUtf8())["thinking"]["type"].asText()).isEqualTo("disabled")
    }

    @Test
    fun `an empty answer with thinking already off is an error`() {
        server.enqueue(openAiReply(""))

        assertThatThrownBy { DeepSeekLlmClient("key", "", "", baseUrl()).call("sys", "user") }
            .isInstanceOf(LlmException::class.java)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `other errors are not retried`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"invalid key"}}"""))

        assertThatThrownBy { AnthropicLlmClient("key", "", "claude-sonnet-5", baseUrl()).call("sys", "user") }
            .isInstanceOf(LlmException::class.java)
        assertThat(server.requestCount).isEqualTo(1)
    }
}
