package com.rfp.service.tender

import com.rfp.domain.TenderWindowCache
import com.rfp.repository.TenderWindowCacheRepository
import com.rfp.service.LlmResponse
import com.rfp.service.LlmService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.security.MessageDigest

/** Reads tender windows through the model, keeping each answer so that it is paid for once (§5.3). */
@Service
class CachedWindowReader(private val llmService: LlmService, private val cache: TenderWindowCacheRepository) : WindowReader {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun read(system: String, user: String): LlmResponse {
        val key = sha256("$TENDER_PROMPT_VERSION|${llmService.tenderModels()}|$system|$user")
        cache.findByCacheKey(key)?.let { return LlmResponse(it.answer, truncated = false) }

        val response = llmService.readTenderWindow(system, user)
        // An answer nothing could be read from is worth asking for again, and so is one that was cut off.
        val usable = !response.truncated && WindowAnswerParser.parse(response.text).let { it.lines.isNotEmpty() || it.skips.isNotEmpty() }
        if (usable) {
            // Two uploads of one file can race to the same key. Losing that race must not lose the answer.
            runCatching { cache.save(TenderWindowCache(cacheKey = key, answer = response.text)) }
                .onFailure { log.warn("Could not cache a tender window: {}", it.message) }
        }
        return response
    }

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
