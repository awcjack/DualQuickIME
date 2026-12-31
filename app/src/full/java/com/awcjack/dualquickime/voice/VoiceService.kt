package com.awcjack.dualquickime.voice

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.os.Debug
import android.util.Log
import com.awcjack.dualquickime.BuildConfig
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bound Service that owns the selected Qwen3-ASR or TinyASR recognizer and runs in
 * its own `:voice` process (declared in the manifest). The IME process binds
 * to this service via [IVoiceRecognizer] AIDL and pipes audio segments
 * across the Binder boundary for transcription.
 *
 * Why a separate process: a loaded Qwen3-ASR-0.6B INT8 recognizer pins
 * ~700 MB of weights plus activation and KV-cache buffers in resident
 * memory; the 1.7B model needs substantially more. Keeping these weights
 * in the IME increases memory pressure and the chance of Android
 * killing it; an IME holding that model could be killed
 * mid-utterance, taking the keyboard with it. With the model in `:voice`,
 * LMK can kill the model process independently while the IME keeps
 * running — the user sees a slow reload, not a vanished keyboard.
 *
 * The service is purely a model host. Segment detection, audio capture, OpenCC and
 * text post-processing all stay in the IME process where they belong.
 */
class VoiceService : Service() {

    companion object {
        private const val TAG = "VoiceService"
    }

    // Single recognizer for the lifetime of one initialize() call.
    // Guarded by [recognizerLock] — initialize/release/transcribe can race.
    private var recognizer: ServiceRecognizer? = null
    private var loadedModelDir: String? = null
    private val recognizerLock = Any()

    private val binder = object : IVoiceRecognizer.Stub() {
        override fun initialize(modelDir: String, numThreads: Int, maxNewTokens: Int): Boolean {
            synchronized(recognizerLock) {
                if (recognizer != null && loadedModelDir == modelDir) {
                    if (BuildConfig.DEBUG) Log.i(TAG, "initialize() called but recognizer already loaded")
                    return true
                }
                // A new manager can bind before the old service is destroyed.
                // Switching models must replace the old weights.
                releaseModel()
                val loadStarted = SystemClock.elapsedRealtime()
                return try {
                    val dir = File(modelDir)
                    recognizer = when (dir.name) {
                        VoiceModelType.TINYASR_YUE.modelDir ->
                            CantoneseRecognizer(dir, tiny = true, threads = numThreads)
                        VoiceModelType.QWEN3_ASR_CANTONESE_HK.modelDir ->
                            CantoneseRecognizer(dir, tiny = false, threads = numThreads)
                        VoiceModelType.QWEN3_ASR.modelDir, VoiceModelType.QWEN3_ASR_1_7B.modelDir ->
                            SherpaQwenRecognizer(modelDir, numThreads, maxNewTokens)
                        else -> return false
                    }
                    loadedModelDir = modelDir
                    if (BuildConfig.DEBUG) {
                        Log.i(TAG, "${dir.name} loaded in ${SystemClock.elapsedRealtime() - loadStarted}ms (numThreads=$numThreads, maxNewTokens=$maxNewTokens, PSS=${Debug.getPss() / 1024}MiB)")
                    }
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize recognizer in :voice process", e)
                    false
                } catch (e: LinkageError) {
                    Log.e(TAG, "Could not load native voice library", e)
                    false
                }
            }
        }

        override fun transcribe(pcm16le: ByteArray): String = synchronized(recognizerLock) {
            // Hold recognizerLock for the ENTIRE decode, not just the field read.
            // createStream/decode/getResult dereference the native recognizer;
            // a concurrent releaseModel() (idle releaser or onDestroy, dispatched
            // on a different Binder thread) that freed it mid-decode would be a
            // native use-after-free (SIGSEGV). With the full body locked,
            // releaseModel() blocks until the in-flight decode completes.
            val rec = recognizer ?: return@synchronized ""
            try {
                // Unpack little-endian int16 bytes back to the float range
                // the recognizer expects. The IME packed these from its existing
                // int16 AudioRecord samples, so the round-trip is lossless.
                val sampleCount = pcm16le.size / 2
                val shortBuf = ByteBuffer.wrap(pcm16le)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                val floats = FloatArray(sampleCount) { shortBuf.get(it) / 32768.0f }
                rec.transcribe(floats)
            } catch (e: Exception) {
                Log.e(TAG, "transcribe() failed", e)
                ""
            }
        }

        override fun releaseModel() {
            synchronized(recognizerLock) {
                try {
                    recognizer?.close()
                } catch (e: Exception) {
                    if (BuildConfig.DEBUG) Log.w(TAG, "recognizer.close() threw: ${e.message}")
                }
                recognizer = null
                loadedModelDir = null
                if (BuildConfig.DEBUG) Log.i(TAG, "Recognizer released; :voice process can now drop back to a few MB")
            }
        }

        override fun isLoaded(): Boolean {
            return synchronized(recognizerLock) { recognizer != null }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        // Belt-and-braces: if the process is killed (LMK or otherwise), the
        // OS reclaims memory anyway. This is for the clean-shutdown path.
        binder.releaseModel()
        super.onDestroy()
    }
}

internal interface ServiceRecognizer : AutoCloseable {
    fun transcribe(samples: FloatArray): String
}

private class SherpaQwenRecognizer(modelDir: String, threads: Int, maxNewTokens: Int) : ServiceRecognizer {
    // File paths avoid full-file copies. Keep startup free of dummy decodes.
    private val recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
            qwen3Asr = OfflineQwen3AsrModelConfig(
                convFrontend = "$modelDir/conv_frontend.onnx",
                encoder = "$modelDir/encoder.int8.onnx",
                decoder = "$modelDir/decoder.int8.onnx",
                tokenizer = "$modelDir/tokenizer",
                maxNewTokens = maxNewTokens
            ),
            tokens = "",
            numThreads = threads,
            debug = false
        ),
        decodingMethod = "greedy_search"
    ))

    override fun transcribe(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}
