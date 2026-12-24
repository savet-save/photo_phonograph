package com.photophonograph.rbt3

import android.content.Context
import java.io.File

class Rbt3Model private constructor(modelFile: File, private val vocabulary: Map<String, Int>) : AutoCloseable {
    private val start = vocabulary.getValue("[CLS]")
    private val end = vocabulary.getValue("[SEP]")
    private val unknown = vocabulary.getValue("[UNK]")
    private val mask = vocabulary.getValue("[MASK]")
    private var handle = openSession(modelFile.absolutePath)

    fun margin(preferred: String, alternative: String, checkCancelled: () -> Unit): Double {
        check(handle != 0L)
        val preferredTokens = tokenize(preferred)
        val alternativeTokens = tokenize(alternative)
        check(preferredTokens.size == alternativeTokens.size)

        // Mask each known token in turn and compare the mean log-probability of the two sentences.
        var margin = 0.0
        var positions = 0
        for (position in 1 until preferredTokens.lastIndex) {
            if (preferredTokens[position] == unknown || alternativeTokens[position] == unknown) continue
            checkCancelled()
            margin += compareMaskedPosition(handle, preferredTokens, alternativeTokens, position, mask)
            positions++
        }
        return if (positions == 0) 0.0 else margin / positions
    }

    private fun tokenize(text: String): IntArray {
        val characters = text.filterNot(Char::isWhitespace)
        return IntArray(characters.length + 2).apply {
            this[0] = start
            for ((index, character) in characters.withIndex()) {
                this[index + 1] = vocabulary[character.lowercaseChar().toString()] ?: unknown
            }
            this[lastIndex] = end
        }
    }

    override fun close() {
        if (handle == 0L) return
        closeSession(handle)
        handle = 0L
    }

    private external fun openSession(path: String): Long
    private external fun compareMaskedPosition(
        handle: Long,
        preferred: IntArray,
        alternative: IntArray,
        position: Int,
        mask: Int,
    ): Double
    private external fun closeSession(handle: Long)

    companion object {
        init {
            System.loadLibrary("caption-rbt3")
        }

        fun <T> withModel(context: Context, checkCancelled: () -> Unit, block: (Rbt3Model) -> T): T {
            checkCancelled()
            val modelFile = File.createTempFile("rbt3-", ".onnx", context.cacheDir)
            try {
                context.assets.open("rbt3/model.int8.onnx").use { input ->
                    modelFile.outputStream().use { input.copyTo(it) }
                }
                checkCancelled()
                val vocabulary = context.assets.open("rbt3/vocab.txt").bufferedReader().useLines { lines ->
                    lines.withIndex().associate { (index, token) -> token to index }
                }
                return Rbt3Model(modelFile, vocabulary).use(block)
            } finally {
                modelFile.delete()
            }
        }
    }
}
