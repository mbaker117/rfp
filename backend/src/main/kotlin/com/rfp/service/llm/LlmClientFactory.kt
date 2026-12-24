package com.rfp.service.llm

import com.rfp.service.AnthropicLlmClient
import com.rfp.service.DeepSeekLlmClient
import com.rfp.service.LlmClient
import com.rfp.service.OpenAiLlmClient
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds an [LlmClient] for any (provider, model) a route names, so routing is configuration rather than wiring.
 *
 * Clients are cached per target: each one owns an OkHttp connection pool and the per-model quirk flags the
 * clients learn at runtime (Claude 5's request shape, a thinking-by-default model), so rebuilding one per call
 * would throw that away and re-learn it the expensive way.
 *
 * Each provider uses its own key, with `rfp.llm.api-key` as the shared fallback — the same rule as the single
 * configured client, so turning a route on needs no new key when that provider is already in use.
 */
@Component
class LlmClientFactory(
    @Value("\${rfp.llm.anthropic.api-key:}") private val anthropicKey: String = "",
    @Value("\${rfp.llm.openai.api-key:}") private val openAiKey: String = "",
    @Value("\${rfp.llm.deepseek.api-key:}") private val deepSeekKey: String = "",
    @Value("\${rfp.llm.api-key:}") private val sharedKey: String = "",
    @Value("\${rfp.llm.max-tokens:16000}") private val maxTokens: Int = 16_000,
) {
    private val clients = ConcurrentHashMap<ModelTarget, LlmClient>()

    /** The client for [target], created once and reused. Blank model = that provider's own default. */
    fun clientFor(target: ModelTarget): LlmClient = clients.computeIfAbsent(target) { build(it) }

    private fun build(target: ModelTarget): LlmClient = when (target.provider) {
        "anthropic" -> AnthropicLlmClient(anthropicKey, sharedKey, target.model, "", maxTokens)
        "openai" -> OpenAiLlmClient(openAiKey, sharedKey, target.model, "", maxTokens)
        "deepseek" -> DeepSeekLlmClient(deepSeekKey, sharedKey, target.model, "", maxTokens)
        else -> throw IllegalStateException(
            "No client for provider '${target.provider}'; expected one of ${ModelTarget.KNOWN_PROVIDERS}"
        )
    }

    /** True when [target]'s provider has a key, so a route is not configured to call a provider we cannot reach. */
    fun hasKeyFor(target: ModelTarget): Boolean = when (target.provider) {
        "anthropic" -> anthropicKey.isNotBlank() || sharedKey.isNotBlank()
        "openai" -> openAiKey.isNotBlank() || sharedKey.isNotBlank()
        "deepseek" -> deepSeekKey.isNotBlank() || sharedKey.isNotBlank()
        else -> false
    }
}
