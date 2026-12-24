package com.photophonograph.app.integration

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.photophonograph.app.audio.CaptionNumberStyle
import com.photophonograph.app.audio.Rbt3CaptionCorrector
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptionCorrectionTest {
    private val corrector = Rbt3CaptionCorrector(InstrumentationRegistry.getInstrumentation().targetContext)

    @Test
    fun correctsSeventyInDimensionSentences() {
        val samples = listOf(
            "这块木板长期时厘米，宽四十厘米。" to "这块木板长70厘米，宽四十厘米。",
            "这块木板长期时厘米宽四十厘米" to "这块木板长70厘米宽四十厘米",
            "这块板长期时，宽三十。" to "这块板长70，宽三十。",
            "这块板长期时宽三十" to "这块板长70宽三十",
            "这条路长七十米。" to "这条路长70米。",
        )
        for ((raw, expected) in samples) {
            assertEquals(expected, corrector.correct(raw, CaptionNumberStyle.ARABIC))
        }
    }

    @Test
    fun usesChineseDigitsForRecognizedAndCorrectedDimensions() {
        val chinese = CaptionNumberStyle.CHINESE
        assertEquals("这块板长七十宽三十", corrector.correct("这块板长期时宽三十", chinese))
        assertEquals("这条路长七十米。", corrector.correct("这条路长70米。", chinese))
        assertEquals("木板长 七十厘米。", corrector.correct("木板长 ７０厘米。", chinese))
        assertEquals("这条路长700米。", corrector.correct("这条路长700米。", chinese))
    }

    @Test
    fun preservesLongTermPhrasesAndAmbiguousCaptions() {
        val captions = listOf(
            "这台设备适合长期使用。",
            "信号长期时断时续。",
            "长期时",
            "长七十",
            "这块板长期时",
            "这块板长70",
            "长期时。宽四十。",
            "长期时\n宽四十。",
        )
        for (caption in captions) {
            for (style in CaptionNumberStyle.entries) {
                assertEquals(caption, corrector.correct(caption, style))
            }
        }
    }
}
