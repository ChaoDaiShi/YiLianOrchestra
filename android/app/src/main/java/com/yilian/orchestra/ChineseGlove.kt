package com.yilian.orchestra

import java.io.Reader
import java.text.Normalizer
import java.util.StringTokenizer
import kotlin.math.sqrt

internal const val PERSONAL_EMBEDDING_VERSION = "EL-CL GloVe zh 300d · 107c7649"

internal class ChineseGlove private constructor(
    val version: String,
    private val width: Int,
    private val vocabulary: Map<Int, FloatArray>,
) {
    fun embed(text: String): FloatArray? {
        val sum = FloatArray(width)
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        normalized.codePoints().forEach { code ->
            val vector = vocabulary[code] ?: return@forEach
            for (coordinate in sum.indices) sum[coordinate] += vector[coordinate]
        }
        return unitVector(sum)
    }

    companion object {
        fun read(reader: Reader, version: String, width: Int): ChineseGlove {
            val vocabulary = HashMap<Int, FloatArray>()
            reader.buffered().forEachLine { line ->
                val tokens = StringTokenizer(line)
                if (!tokens.hasMoreTokens()) return@forEachLine
                val token = tokens.nextToken()
                val code = token.codePointAt(0)
                if (token.codePointCount(0, token.length) != 1 || Character.UnicodeScript.of(code) != Character.UnicodeScript.HAN) {
                    return@forEachLine
                }
                if (tokens.countTokens() != width) return@forEachLine
                val vector = FloatArray(width) { tokens.nextToken().toFloat() }
                unitVector(vector)?.let { vocabulary[code] = it }
            }
            require(vocabulary.isNotEmpty()) { "中文词向量文件没有可用权重。" }
            return ChineseGlove(version, width, vocabulary)
        }
    }
}

private fun unitVector(vector: FloatArray): FloatArray? {
    val length = sqrt(vector.sumOf { it.toDouble() * it })
    if (!length.isFinite() || length == 0.0) return null
    for (coordinate in vector.indices) vector[coordinate] = (vector[coordinate] / length).toFloat()
    return vector
}
