package com.awcjack.dualquickime.voice

import org.json.JSONArray
import java.io.File

/** All native calls, including close, are serialized by VoiceService. */
internal class CantoneseRecognizer(dir: File, private val tiny: Boolean, threads: Int) : ServiceRecognizer {
    private var handle: Long

    init {
        System.loadLibrary("cantonese")
        handle = if (tiny) {
            open(File(dir, "yue.tzf").path, File(dir, "silero_vad.onnx").path, threads)
        } else {
            open(File(dir, HK_MODEL).path, null, threads)
        }
        check(handle != 0L)
    }

    override fun transcribe(samples: FloatArray): String {
        check(handle != 0L)
        if (samples.isEmpty()) return ""
        val result = decode(handle, samples).toString(Charsets.UTF_8)
        return if (tiny) tinyTranscript(result) else result.trim()
    }

    override fun close() {
        close(handle)
        handle = 0
    }

    private external fun open(path: String, vad: String?, threads: Int): Long
    private external fun decode(handle: Long, samples: FloatArray): ByteArray
    private external fun close(handle: Long)

    companion object {
        const val HK_MODEL = "Qwen3-ASR-1.7B-Cantonese-HK-transcribe-cpp-Q8_0.gguf"

        fun tinyTranscript(json: String): String = buildString {
            val pieces = JSONArray(json)
            for (i in 0 until pieces.length()) {
                val words = pieces.getJSONArray(i)
                for (j in 0 until words.length()) {
                    val word = words.getJSONObject(j)
                    if (isNotEmpty() && !word.optBoolean("join")) append(' ')
                    append(word.getString("text"))
                }
            }
        }
    }
}
