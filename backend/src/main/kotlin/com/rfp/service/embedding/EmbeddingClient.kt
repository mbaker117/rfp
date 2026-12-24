package com.rfp.service.embedding

import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Client for a **self-hosted** embedding server (Hugging Face text-embeddings-inference; `docker-compose.yml`).
 *
 * Self-hosted for the reason [com.rfp.service.catalog.docling.DoclingClient] is: what gets embedded is catalog
 * content, which must not leave our infrastructure. A blank URL reaches nothing, and the callers fall back.
 */
@Service
open class EmbeddingClient(
    @Value("\${rfp.embedding.base-url:}") private val baseUrl: String = "",
    @Value("\${rfp.embedding.timeout-seconds:120}") timeoutSeconds: Long = 120,
) {
    private val mapper = ObjectMapper()
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .build()

    open val configured: Boolean get() = baseUrl.isNotBlank()

    /**
     * The model the server is actually running, asked of the server rather than read from our configuration. It is
     * stored on every vector, and a setting that had drifted from the server would mix incomparable vectors under
     * one name.
     */
    open fun model(): String =
        mapper.readTree(send(Request.Builder().url(url("/info")).get().build())).path("model_id").asText()
            .ifBlank { throw IOException("the embedding server does not say which model it runs") }

    /** One unit-length vector per text, in order. Throws when the server cannot answer. */
    open fun embed(texts: List<String>): List<FloatArray> = texts.chunked(BATCH).flatMap { batch ->
        val body = mapper.writeValueAsString(mapOf("inputs" to batch, "normalize" to true, "truncate" to true))
        val answer = mapper.readTree(send(Request.Builder().url(url("/embed")).post(body.toRequestBody(JSON)).build()))
        if (!answer.isArray || answer.size() != batch.size) {
            throw IOException("asked for ${batch.size} embeddings and got ${answer.size()}")
        }
        answer.map { vector -> FloatArray(vector.size()) { vector[it].floatValue() } }
    }

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun send(request: Request): String = http.newCall(request).execute().use { response ->
        val text = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw IOException("the embedding server answered HTTP ${response.code}: ${text.take(200)}")
        text
    }

    companion object {
        /** The server's own limit is 32 unless it is told otherwise. */
        private const val BATCH = 32
        private val JSON = "application/json".toMediaType()

        /** The unit-length average, so that a dot product with another unit vector is their cosine similarity. */
        fun mean(vectors: List<FloatArray>): FloatArray {
            require(vectors.isNotEmpty()) { "no vectors to average" }
            val sum = FloatArray(vectors.first().size) { i -> vectors.fold(0f) { total, v -> total + v[i] } }
            val length = sqrt(sum.fold(0f) { total, x -> total + x * x })
            return if (length == 0f) sum else FloatArray(sum.size) { sum[it] / length }
        }
    }
}
