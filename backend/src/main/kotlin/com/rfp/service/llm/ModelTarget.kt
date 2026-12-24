package com.rfp.service.llm

/**
 * One routable model: which provider serves it, and which model id to ask for.
 *
 * Model names go stale (spec §0) — the routing *rules* are the durable part, so every model string lives in
 * configuration and is parsed here, never compiled into a call site.
 */
data class ModelTarget(val provider: String, val model: String) {

    override fun toString() = "$provider:$model"

    companion object {
        /**
         * Parses `provider:model`, e.g. `deepseek:deepseek-flash`. A bare `provider` means that provider's own
         * default model. A blank entry is not a target and returns null, so a route may omit a rung.
         */
        fun parse(spec: String): ModelTarget? {
            val text = spec.trim()
            if (text.isEmpty() || text == "-") return null
            val provider = text.substringBefore(':').trim().lowercase()
            val model = text.substringAfter(':', "").trim()
            require(provider in KNOWN_PROVIDERS) {
                "Unknown LLM provider '$provider' in route '$spec'; expected one of $KNOWN_PROVIDERS"
            }
            return ModelTarget(provider, model)
        }

        val KNOWN_PROVIDERS = setOf("anthropic", "openai", "deepseek")
    }
}

/**
 * A task's model ladder (spec §8.1). The router tries [primary], then [fallback] when the primary cannot answer,
 * then [escalation] — a stronger model for the one window that keeps failing, never for the whole document (§5.3).
 *
 * A rung may be absent; the ladder is simply shorter.
 */
data class ModelRoute(
    val task: String,
    val primary: ModelTarget,
    val fallback: ModelTarget? = null,
    val escalation: ModelTarget? = null,
) {
    /** The ladder in the order the router walks it. */
    val ladder: List<ModelTarget> = listOfNotNull(primary, fallback, escalation)

    companion object {
        /**
         * Parses `primary | fallback | escalation`, where the last two are optional:
         * `deepseek:deepseek-flash | openai:gpt-5-mini | anthropic:claude-sonnet-5`.
         */
        fun parse(task: String, spec: String): ModelRoute {
            val rungs = spec.split('|').map { it.trim() }
            val targets = rungs.map { ModelTarget.parse(it) }
            val primary = targets.firstOrNull()
                ?: throw IllegalArgumentException("Route for task '$task' is empty")
            requireNotNull(primary) { "Route for task '$task' has no primary model: '$spec'" }
            return ModelRoute(
                task = task,
                primary = primary,
                fallback = targets.getOrNull(1),
                escalation = targets.getOrNull(2),
            )
        }
    }
}
