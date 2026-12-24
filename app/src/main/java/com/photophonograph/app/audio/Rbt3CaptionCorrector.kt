package com.photophonograph.app.audio

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import com.photophonograph.app.R
import com.photophonograph.rbt3.Rbt3Model
import kotlinx.coroutines.CancellationException

internal enum class CaptionNumberStyle(@param:StringRes val label: Int, val seventy: String) {
    ARABIC(R.string.caption_number_arabic, "70"),
    CHINESE(R.string.caption_number_chinese, "七十"),
}

internal class Rbt3CaptionCorrector(private val context: Context) {
    fun correct(text: String, numberStyle: CaptionNumberStyle, checkCancelled: () -> Unit = {}): String {
        checkCancelled()
        val matches = dimensionHomophone.findAll(text).toList()
        val corrected = if (matches.isEmpty()) text else correctHomophones(text, matches, checkCancelled)
        return dimensionNumber.replace(corrected) { match ->
            "长${match.groupValues[1]}${numberStyle.seventy}"
        }
    }

    private fun correctHomophones(text: String, matches: List<MatchResult>, checkCancelled: () -> Unit): String {
        return try {
            Rbt3Model.withModel(context, checkCancelled) { model ->
                val corrected = StringBuilder(text)
                for (match in matches.asReversed()) {
                    checkCancelled()
                    val range = match.range
                    val (left, right) = contextBounds(text, range)
                    val prefix = text.substring(left, range.first)
                    val suffix = text.substring(range.last + 1, right)
                    val scoringSuffix = markDimensionBoundary(suffix)
                    val margin = model.margin(
                        prefix + "长七十" + scoringSuffix,
                        prefix + "长期时" + scoringSuffix,
                        checkCancelled,
                    )
                    if (margin >= MINIMUM_MARGIN) corrected.replace(range.first, range.last + 1, "长七十")
                }
                corrected.toString()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("PhotoPhonograph", "Caption correction failed", error)
            text
        } catch (error: LinkageError) {
            Log.w("PhotoPhonograph", "Unable to load caption correction", error)
            text
        }
    }

    private fun contextBounds(text: String, range: IntRange): Pair<Int, Int> {
        var left = range.first
        val earliest = (left - CONTEXT_CHARACTERS).coerceAtLeast(0)
        while (left > earliest && text[left - 1] !in sentenceEndings) left--

        var right = range.last + 1
        val latest = (right + CONTEXT_CHARACTERS).coerceAtMost(text.length)
        while (right < latest && text[right] !in sentenceEndings) right++
        return left to right
    }

    private fun markDimensionBoundary(suffix: String): String {
        // The ASR often runs dimensions together. Separate the clauses only in the model input.
        val boundary = unpunctuatedDimension.find(suffix) ?: return suffix
        return boundary.value.trimEnd() + "，" + suffix.drop(boundary.value.length)
    }

    private companion object {
        const val CONTEXT_CHARACTERS = 30
        const val MINIMUM_MARGIN = 0.5
        const val sentenceEndings = "。！？!?；;\r\n"
        const val lengthUnit = "毫米|厘米|公分|分米|千米|公里|米(?![饭粉线粥粒面])"
        const val followingDimension = "[宽高厚][ \\t　]*[零〇一二两三四五六七八九十百千万0-9０-９]"
        const val dimensionContext = "(?=[ \\t　]*(?:$lengthUnit|[,，、]?[ \\t　]*$followingDimension))"
        val dimensionHomophone = Regex("长期时$dimensionContext")
        val dimensionNumber = Regex("长([ \\t　]*)(?:七十|[7７][0０])$dimensionContext")
        val unpunctuatedDimension = Regex("^[ \\t　]*(?:$lengthUnit)?[ \\t　]*(?=$followingDimension)")
    }
}
