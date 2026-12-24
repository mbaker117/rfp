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

    override fun verify(system: String, user: String): LlmResponse =
        cached(sha256("$VERIFICATION_PROMPT_VERSION|${llmService.verificationModels()}|$system|$user"), { LineVerifier.parse(it) != null }) {
            llmService.verifyTenderFields(system, user)
        }

    override fun read(system: String, user: String): LlmResponse {
        val key = sha256("$TENDER_PROMPT_VERSION|${llmService.tenderModels()}|$system|$user")
        return cached(key, { WindowAnswerParser.parse(it).let { a -> a.lines.isNotEmpty() || a.skips.isNotEmpty() } }) {
            llmService.readTenderWindow(system, user)
        }
    }

    /** The stored answer for [key], or a new one, stored when it was complete and [usable]. */
    fun cached(key: String, usable: (String) -> Boolean, ask: () -> LlmResponse): LlmResponse {
        cache.findByCacheKey(key)?.let { return LlmResponse(it.answer, truncated = false) }
        val response = ask()
        // An answer nothing could be read from is worth asking for again, and so is one that was cut off.
        if (!response.truncated && usable(response.text)) {
            // Two uploads of one file can race to the same key. Losing that race must not lose the answer.
            runCatching { cache.save(TenderWindowCache(cacheKey = key, answer = response.text)) }
                .onFailure { log.warn("Could not cache a tender window: {}", it.message) }
        }
        return response
    }

    fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
