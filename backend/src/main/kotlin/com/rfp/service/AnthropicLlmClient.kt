package com.rfp.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import okhttp3.RequestBody.Companion.toRequestBody
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

@Service
@ConditionalOnProperty(name = ["rfp.llm.provider"], havingValue = "anthropic", matchIfMissing = true)
class AnthropicLlmClient(
    @Value("\${rfp.llm.anthropic.api-key:}") anthropicKey: String,
    @Value("\${rfp.llm.api-key:}") sharedKey: String,
    @Value("\${rfp.llm.model:}") model: String,
    @Value("\${rfp.llm.base-url:https://api.anthropic.com/v1/}") val baseUrl: String = "https://api.anthropic.com/v1/",
    @Value("\${rfp.llm.max-tokens:16000}") val maxTokens: Int = 16000
) : LlmClient, PromptCaching, Batching {

    // Non-streaming: nothing arrives until the whole answer is generated, so the read timeout
    // must cover a full max-tokens response.
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private val mapper = ObjectMapper()
    private val log = LoggerFactory.getLogger(javaClass)

    /** Its own key when set, else the shared one; likewise the model, so only the provider line has to change. */
    val apiKey = anthropicKey.ifBlank { sharedKey }
    val model = model.ifBlank { DEFAULT_MODEL }
    override fun modelId() = model

    private val effectiveBaseUrl = baseUrl.ifBlank { "https://api.anthropic.com/v1/" }

    /**
     * What a request may contain differs by model, and each rejection says which it is:
     * - [CLASSIC]: temperature 0.
     * - [NO_THINKING]: a model that rejects sampling parameters thinks by default, and thinking would spend the whole
     *   output budget before any of the answer is written.
     * - [LOW_EFFORT]: the newest models refuse to have thinking switched off; effort is what keeps it short.
     */
    private enum class Shape { CLASSIC, NO_THINKING, LOW_EFFORT }

    /** Learned from the first rejection and kept for the client's life, so a new model needs no code change here. */
    @Volatile
    private var shape = Shape.CLASSIC

    override fun call(systemPrompt: String, userMessage: String): String = callDetailed(systemPrompt, userMessage).text

    override val readsImages get() = true

    override fun callDetailed(systemPrompt: String, userMessage: String): LlmResponse = ask(systemPrompt, userMessage)

    override fun callWithImage(systemPrompt: String, userMessage: String, image: LlmImage): LlmResponse = ask(systemPrompt, content(userMessage, image))

    override fun callCaching(systemPrompt: String, userMessage: String, image: LlmImage?): LlmResponse =
        ask(kept(systemPrompt), if (image == null) userMessage else content(userMessage, image))

    private fun kept(systemPrompt: String) = listOf(mapOf("type" to "text", "text" to systemPrompt, "cache_control" to mapOf("type" to "ephemeral")))

    private fun content(text: String, image: LlmImage) = listOf(
        mapOf("type" to "image", "source" to mapOf("type" to "base64", "media_type" to image.mediaType, "data" to image.base64())),
        mapOf("type" to "text", "text" to text),
    )

    private fun ask(system: Any, content: Any): LlmResponse {
        while (true) {
            val tried = shape
            try {
                return post(system, content, tried)
            } catch (e: LlmException) {
                shape = after(tried, e.message.orEmpty()) ?: throw e
                log.info("Model '{}' rejects the request's shape; switching to {}", model, shape)
            }
        }
    }

    private fun after(tried: Shape, error: String): Shape? = when {
        !error.startsWith("LLM API error 400") -> null
        tried == Shape.CLASSIC && "`temperature`" in error -> Shape.NO_THINKING
        tried == Shape.NO_THINKING && "thinking" in error -> Shape.LOW_EFFORT
        else -> null
    }

    private fun post(system: Any, content: Any, shape: Shape): LlmResponse {
        return answer(mapper.readTree(send("messages", params(system, content, shape))))
    }

    /** Nothing here can learn the model's shape, because a batch is refused request by request: make a direct call first. */
    override fun submitBatch(requests: List<BatchRequest>): String = mapper.readTree(send("messages/batches", mapOf(
        "requests" to requests.map { mapOf("custom_id" to it.id, "params" to params(kept(it.systemPrompt), it.userMessage, shape)) },
    )))["id"].asText()

    override fun batchEnded(batchId: String): Boolean = mapper.readTree(send("messages/batches/$batchId"))["processing_status"]?.asText() == "ended"

    override fun batchAnswers(batchId: String): Map<String, LlmResponse?> =
        send("messages/batches/$batchId/results").lineSequence().filter { it.isNotBlank() }.map(mapper::readTree).associate { line ->
            val result = line["result"]
            if (result["type"].asText() != "succeeded") log.warn("Request {} of batch {} {}: {}", line["custom_id"].asText(), batchId, result["type"].asText(), result["error"])
            line["custom_id"].asText() to result["message"]?.let { runCatching { answer(it) }.getOrNull() }
        }

    private fun send(path: String, body: Any? = null): String {
        val request = Request.Builder().url(effectiveBaseUrl + path)
            .apply { if (body != null) post(mapper.writeValueAsString(body).toRequestBody("application/json".toMediaType())) }
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw llmHttpError(response.code, response.body?.string(), mapper)
            response.body!!.string()
        }
    }

    private fun params(system: Any, content: Any, shape: Shape): Map<String, Any> = buildMap {
        put("model", model)
        put("max_tokens", maxTokens)
        when (shape) {
            Shape.CLASSIC -> put("temperature", 0)
            Shape.NO_THINKING -> put("thinking", mapOf("type" to "disabled"))
            Shape.LOW_EFFORT -> put("output_config", mapOf("effort" to "low"))
        }
        put("system", system)
        put("messages", listOf(mapOf("role" to "user", "content" to content)))
    }

    private fun answer(message: JsonNode): LlmResponse {
        // The text block is not always first: a thinking block can precede it.
        val text = message["content"]?.firstOrNull { it["type"]?.asText() == "text" }?.get("text")?.asText()
            ?: throw LlmException("Empty LLM response")
        val usage = message["usage"]
        return LlmResponse(
            text,
            truncated = message["stop_reason"]?.asText() == "max_tokens",
            inputTokens = usage?.get("input_tokens")?.asInt(),
            outputTokens = usage?.get("output_tokens")?.asInt(),
            cachedTokens = usage?.get("cache_read_input_tokens")?.asInt(),
            cacheWriteTokens = usage?.get("cache_creation_input_tokens")?.asInt(),
        )
    }

    private companion object {
        const val DEFAULT_MODEL = "claude-sonnet-4-6"
    }
}
