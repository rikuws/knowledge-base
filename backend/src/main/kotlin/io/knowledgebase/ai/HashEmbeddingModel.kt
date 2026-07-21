package io.knowledgebase.ai

import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Local deterministic feature-hash embeddings. They are useful offline and in
 * tests, and provide a zero-secret fallback until a neural provider is wired.
 */
class HashEmbeddingModel(
    override val dimensions: Int = DEFAULT_DIMENSIONS,
) : EmbeddingModel {
    override val name: String = "knowledge-hash-v1-$dimensions"
    override val revision: String = "builtin-v1"
    override val generation: String = "$name@$revision:prose:$dimensions"
    override val documentInputContract: String = "knowledge-hash-document-v1"
    override val queryInputContract: String = "knowledge-hash-query-v1"

    init {
        require(dimensions >= 64) { "Hash embeddings need at least 64 dimensions" }
    }

    override suspend fun embed(inputs: List<String>): List<EmbeddingVector> =
        inputs.map(::embedDeterministically)

    fun embedDeterministically(input: String): EmbeddingVector {
        val values = DoubleArray(dimensions)
        val words = WORD.findAll(input.lowercase(Locale.ROOT)).map(MatchResult::value).toList()
        val frequencies = linkedMapOf<String, Int>()
        words.forEach { frequencies[it] = (frequencies[it] ?: 0) + 1 }

        frequencies.forEach { (word, count) ->
            addFeature(values, "w:$word", 1.0 + ln(count.toDouble()))
            if (word.length >= 4) {
                val padded = "^$word$"
                for (index in 0..padded.length - 3) {
                    addFeature(values, "c:${padded.substring(index, index + 3)}", 0.20)
                }
            }
        }
        words.zipWithNext().forEach { (left, right) ->
            addFeature(values, "b:$left\u0000$right", 0.55)
        }

        val norm = sqrt(values.sumOf { it * it })
        val normalized = if (norm == 0.0) {
            List(dimensions) { 0.0f }
        } else {
            values.map { (it / norm).toFloat() }
        }
        return EmbeddingVector(normalized, name, generation, revision)
    }

    private fun addFeature(values: DoubleArray, feature: String, weight: Double) {
        val hash = fnv1a64(feature)
        val index = ((hash and Long.MAX_VALUE) % dimensions).toInt()
        val sign = if ((hash ushr 63) == 0L) 1.0 else -1.0
        values[index] += sign * weight
    }

    private fun fnv1a64(value: String): Long {
        var hash = FNV_OFFSET_BASIS
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            hash = hash xor (byte.toLong() and 0xffL)
            hash *= FNV_PRIME
        }
        return hash
    }

    companion object {
        const val DEFAULT_DIMENSIONS: Int = 3_072
        private const val FNV_OFFSET_BASIS: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L
        private val WORD = Regex("[\\p{L}\\p{N}_]+")
    }
}
