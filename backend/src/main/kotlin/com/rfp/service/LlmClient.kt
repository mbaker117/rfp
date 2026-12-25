package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper

/**
 * [truncated]: the provider stopped because it hit the output token limit.
 *
 * The token counts are what the provider reported, or null when it reported nothing — null means "unknown", never
 * zero, so telemetry cannot quietly undercount spend. No token is in two of them: [inputTokens] are those billed at
 * the full rate, [cachedTokens] were read from the provider's prompt cache and [cacheWriteTokens] were put there.
 */
data class LlmResponse(
    val text: String,
    val truncated: Boolean,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedTokens: Int? = null,
    val cacheWriteTokens: Int? = null,
)

interface LlmClient {
    fun call(systemPrompt: String, userMessage: String): String

    /** For telemetry: which model answered, and which provider served it. */
    fun modelId(): String = "unknown"

    fun providerName(): String =
        javaClass.simpleName.removeSuffix("LlmClient").removeSuffix("Compatible").lowercase().ifEmpty { "unknown" }

    fun callDetailed(systemPrompt: String, userMessage: String): LlmResponse =
        LlmResponse(call(systemPrompt, userMessage), truncated = false)

    /** Whether [callWithImage] works. The router skips a model that cannot see when a task has a picture. */
    val readsImages: Boolean get() = false

    fun callWithImage(systemPrompt: String, userMessage: String, image: LlmImage): LlmResponse =
        throw UnsupportedOperationException("${modelId()} cannot read images")
}

/** A provider that keeps the start of a prompt for the next call only when asked to. */
interface PromptCaching {
    /** The same call, keeping [systemPrompt] for the ones that follow. Worth it only when some do: keeping costs a quarter more. */
    fun callCaching(systemPrompt: String, userMessage: String, image: LlmImage? = null): LlmResponse
}

/** [id] comes back with the answer: up to 64 letters, digits, `-` and `_`. */
data class BatchRequest(val id: String, val systemPrompt: String, val userMessage: String)

/** A provider that answers many requests within a day for half the price. */
interface Batching {
    /** @return the batch's id */
    fun submitBatch(requests: List<BatchRequest>): String
    fun batchEnded(batchId: String): Boolean
    /** By request id; one that failed or expired is null. */
    fun batchAnswers(batchId: String): Map<String, LlmResponse?>
}

/** A picture sent with a prompt. */
class LlmImage(val bytes: ByteArray, val mediaType: String) {
    fun base64(): String = java.util.Base64.getEncoder().encodeToString(bytes)
}

private const val MAX_ERROR_DETAIL_CHARS = 300

/**
 * Builds an [LlmException] for a non-2xx provider response, keeping the provider's own
 * explanation (e.g. "credit balance is too low") so it reaches the ingest/tender error message.
 * Anthropic and OpenAI both return `{"error": {"message": "..."}}`.
 */
internal fun llmHttpError(code: Int, body: String?, mapper: ObjectMapper): LlmException {
    val raw = body?.trim().orEmpty()
    val detail = runCatching { mapper.readTree(raw)?.path("error")?.path("message")?.asText() }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: raw
    if (detail.isBlank()) return LlmException("LLM API error $code")
    return LlmException("LLM API error $code: ${detail.take(MAX_ERROR_DETAIL_CHARS)}")
}
