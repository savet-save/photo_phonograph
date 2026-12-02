package com.photophonograph.app.audio

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig
import java.io.File

internal class MandarinRecognizer(private val assets: AssetManager) {
    fun transcribe(file: File, checkCancelled: () -> Unit = {}): String =
        recognize(checkCancelled) { accept -> Audio.decodeMono(file, checkCancelled, accept) }

    internal fun recognize(
        checkCancelled: () -> Unit = {},
        readSamples: ((FloatArray, Int) -> Unit) -> Unit,
    ): String {
        val recognizer = OnlineRecognizer(
            assets,
            OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(
                    zipformer2Ctc = OnlineZipformer2CtcModelConfig(model = "asr/model.int8.onnx"),
                    tokens = "asr/tokens.txt",
                    modelingUnit = "bbpe",
                    bpeVocab = "asr/bbpe.model",
                    numThreads = 2,
                    provider = "cpu",
                ),
                enableEndpoint = false,
            ),
        )
        try {
            val stream = recognizer.createStream()
            try {
                var sampleRate = 0
                fun decodeReady() {
                    while (recognizer.isReady(stream)) {
                        checkCancelled()
                        recognizer.decode(stream)
                    }
                }
                readSamples { samples, rate ->
                    checkCancelled()
                    stream.acceptWaveform(samples, rate)
                    sampleRate = rate
                    decodeReady()
                }
                if (sampleRate == 0) return ""
                stream.acceptWaveform(FloatArray((sampleRate * 0.7).toInt()), sampleRate)
                stream.inputFinished()
                decodeReady()
                return recognizer.getResult(stream).text.trim()
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }
    }
}
