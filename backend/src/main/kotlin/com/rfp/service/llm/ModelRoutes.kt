package com.rfp.service.llm

import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * The routing table (spec §8.1), read from `rfp.llm.routes` as `task: primary | fallback | escalation`:
 *
 * ```yaml
 * rfp:
 *   llm:
 *     routes:
 *       parse_catalog_chunk: "deepseek:deepseek-flash | openai:gpt-5-mini | anthropic:claude-sonnet-5"
 *       find_value_synonyms: "anthropic:claude-sonnet-5"
 * ```
 *
 * A task with no entry is not an error: it runs on the single configured client, which is how the system worked
 * before routing existed. That is deliberate — adding a route is opt-in per task, so a config mistake narrows to
 * one task instead of stopping every call.
 *
 * Task names are the `llm_call.task` values, so a route can be read straight off the telemetry that measured it.
 * Keys are normalised (lower case, `-` and `.` as `_`) because YAML map keys arrive however they were written.
 */
@Component
@ConfigurationProperties(prefix = "rfp.llm")
class ModelRoutes {

    /** Raw `task -> "primary | fallback | escalation"`, bound from configuration. */
    var routes: Map<String, String> = emptyMap()

    private val log = LoggerFactory.getLogger(javaClass)
    private val parsed: Map<String, ModelRoute> by lazy { parseAll() }

    /** The route for [task], or null when the task has none and should use the configured client. */
    fun routeFor(task: String): ModelRoute? = parsed[normalize(task)]

    /** Every configured route, for the startup log and for tests that assert the table. */
    fun all(): Map<String, ModelRoute> = parsed

    private fun parseAll(): Map<String, ModelRoute> = routes.entries.mapNotNull { (task, spec) ->
        val key = normalize(task)
        try {
            key to ModelRoute.parse(key, spec)
        } catch (e: IllegalArgumentException) {
            // One bad entry must not take the others down: the task falls back to the configured client, loudly.
            log.error("Ignoring malformed route for task '{}' ('{}'): {}", task, spec, e.message)
            null
        }
    }.toMap()

    private fun normalize(task: String) = task.trim().lowercase().replace('-', '_').replace('.', '_')
}
