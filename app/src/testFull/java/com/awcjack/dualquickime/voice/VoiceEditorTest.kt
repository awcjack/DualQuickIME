package com.awcjack.dualquickime.voice

import android.Manifest
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import com.awcjack.dualquickime.DualQuickInputMethodService
import com.awcjack.dualquickime.theme.ThemeManager
import com.awcjack.dualquickime.ui.VoiceInputView
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real capture, callback and IME paths with deterministic endpoints and speech. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [VoiceEditorTest.TestVad::class],
    instrumentedPackages = ["com.k2fsa.sherpa.onnx"])
class VoiceEditorTest {
    @Implements(Vad::class, isInAndroidSdk = false)
    class TestVad {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }
        private var index = 0
        private var ready = false
        @Implementation fun reset() { index = -1 }
        @Implementation fun acceptWaveform(samples: FloatArray) {
            if (++index == 0) {
                check(samples.size == 512 && samples.all { it == 0f })
            }
            ready = index in 1..2
        }
        @Implementation fun isSpeechDetected() = ready
        @Implementation fun empty() = !ready
        @Implementation fun front() = SpeechSegment(index * 512, floatArrayOf(0.1f))
        @Implementation fun pop() { ready = false }
        @Implementation fun flush() { ready = index == 3 }
        @Implementation fun release() = Unit
    }

    @Test fun simplifiedAndTraditionalResultsKeepDimInTheEditor() {
        withDictation(phrases = listOf("点解", "點")) { _, editor, overlay, unblock ->
            unblock.countDown()
            awaitUi { editor.editable.toString() == "點解點" }
            ReflectionHelpers.getField<View>(overlay, "resetCancelButton").performClick()
        }
    }

    @Test fun holdingBackspaceWhileListeningRepeatsUntilRelease() {
        withDictation { _, editor, overlay, unblock ->
            unblock.countDown()
            awaitUi { editor.editable.toString() == "你好你好" }
            val key = ReflectionHelpers.getField<View>(overlay, "backspaceButton")
            val main = shadowOf(Looper.getMainLooper())
            key.touch(MotionEvent.ACTION_DOWN)
            assertEquals("你好你", editor.editable.toString())
            main.idleFor(399, TimeUnit.MILLISECONDS)
            assertEquals("你好你", editor.editable.toString())
            main.idleFor(1, TimeUnit.MILLISECONDS)
            assertEquals("你好", editor.editable.toString())
            main.idleFor(50, TimeUnit.MILLISECONDS)
            assertEquals("你", editor.editable.toString())
            key.touch(MotionEvent.ACTION_UP)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals("你", editor.editable.toString())
        }
    }

    @Test fun reviewHoldStopsAtEmptyTranscriptAndNextTapDeletesFromEditor() {
        withDictation(continuous = false) { _, editor, overlay, _ ->
            editor.commitText("原文", 1)
            awaitUi { overlay.getTranscript() == "你好 你好" }
            ReflectionHelpers.getField<View>(overlay, "stopSendButton").performClick()
            val key = ReflectionHelpers.getField<View>(overlay, "backspaceButton")
            awaitUi { key.visibility == View.VISIBLE && overlay.getTranscript() == "你好 你好 再見" }
            key.touch(MotionEvent.ACTION_DOWN)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals("", overlay.getTranscript())
            assertEquals("原文", editor.editable.toString())
            key.touch(MotionEvent.ACTION_UP)
            key.touch(MotionEvent.ACTION_DOWN)
            key.touch(MotionEvent.ACTION_UP)
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals("原", editor.editable.toString())
        }
    }

    @Test fun cancelledTouchSlideOffAndClosingVoiceInputStopDeletion() {
        withDictation { service, editor, overlay, unblock ->
            unblock.countDown()
            awaitUi { editor.editable.toString() == "你好你好" }
            val key = ReflectionHelpers.getField<View>(overlay, "backspaceButton")
            val main = shadowOf(Looper.getMainLooper())
            key.touch(MotionEvent.ACTION_DOWN)
            key.touch(MotionEvent.ACTION_CANCEL)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals("你好你", editor.editable.toString())
            key.touch(MotionEvent.ACTION_DOWN)
            key.touch(MotionEvent.ACTION_MOVE, x = -1f)
            key.touch(MotionEvent.ACTION_UP)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals("你好", editor.editable.toString())
            key.touch(MotionEvent.ACTION_DOWN)
            service.onFinishInputView(true)
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertFalse(key.isPressed)
            assertEquals("你", editor.editable.toString())
        }
    }

    private fun View.touch(action: Int, x: Float = 1f) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, 1f, 0)
        try {
            assertTrue(dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }

    @Test fun slowDecodeKeepsCapturingAndStopInsertsOnlyTheTrailingPhrase() {
        withDictation { _, editor, overlay, unblock ->
            unblock.countDown()
            awaitUi { editor.editable.toString() == "你好你好" }
            assertEquals(View.VISIBLE, overlay.visibility)
            val backspace = ReflectionHelpers.getField<View>(overlay, "backspaceButton")
            backspace.performClick()
            assertEquals("你好你", editor.editable.toString())
            ReflectionHelpers.getField<View>(overlay, "stopSendButton").performClick()
            awaitUi { overlay.visibility == View.GONE }
            assertEquals("你好你再見", editor.editable.toString())
        }
    }

    @Test fun manualDictationWaitsForCommitAndPreservesEditsThroughStop() {
        withDictation(continuous = false) { _, editor, overlay, _ ->
            awaitUi { overlay.getTranscript() == "你好 你好" }
            assertEquals("", editor.editable.toString())
            ReflectionHelpers.getField<View>(overlay, "backspaceButton").performClick()
            ReflectionHelpers.getField<View>(overlay, "stopSendButton").performClick()
            awaitUi { overlay.getTranscript() == "你好 你 再見" }
            assertEquals("", editor.editable.toString())
            ReflectionHelpers.getField<View>(overlay, "commitButton").performClick()
            assertEquals("你好 你 再見", editor.editable.toString())
            assertEquals(View.GONE, overlay.visibility)
        }
    }

    @Test fun cancelKeepsInsertedTextAndDropsTrailingAudio() {
        withDictation { service, editor, overlay, unblock ->
            unblock.countDown()
            awaitUi { editor.editable.toString() == "你好你好" }
            ReflectionHelpers.getField<View>(overlay, "resetCancelButton").performClick()
            awaitCleanup(service)
            assertEquals(View.GONE, overlay.visibility)
            assertEquals("你好你好", editor.editable.toString())
        }
    }

    @Test fun changingEditorsDiscardsInFlightRecognition() {
        withDictation { service, editor, overlay, unblock ->
            service.onFinishInputView(true)
            val next = BaseInputConnection(overlay, true)
            ReflectionHelpers.setField(service, "mStartedInputConnection", next)
            unblock.countDown()
            awaitCleanup(service)
            assertEquals(View.GONE, overlay.visibility)
            assertEquals("", editor.editable.toString())
            assertEquals("", next.editable.toString())
        }
    }

    private fun awaitCleanup(service: DualQuickInputMethodService) {
        val worker = ReflectionHelpers.getField<VoiceSessionWorker>(service, "voiceSessionWorker")
        val stopped = CountDownLatch(1)
        worker.finish { stopped.countDown() }
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun withDictation(
        continuous: Boolean = true,
        phrases: List<String> = listOf("你好", "你好", "再見"),
        test: (DualQuickInputMethodService, BaseInputConnection, VoiceInputView, CountDownLatch) -> Unit
    ) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ThemeManager.setVoiceAutoCommit(context, continuous)
        ThemeManager.setVoiceNoiseSuppressionEnabled(context, false)
        ThemeManager.setVoiceModelType(context, VoiceModelType.TINYASR_YUE.id)
        val controller = Robolectric.buildService(DualQuickInputMethodService::class.java).create()
        val service = controller.get()
        val unblock = CountDownLatch(1)
        val captured = CountDownLatch(1)
        try {
            service.onCreateInputView()
            val overlay = ReflectionHelpers.getField<VoiceInputView>(service, "voiceInputView")
            val editor = BaseInputConnection(overlay, true)
            ReflectionHelpers.setField(service, "mStartedInputConnection", editor)
            val manager = VoiceInputManager(service)
            manager.setModelType(VoiceModelType.TINYASR_YUE)
            ReflectionHelpers.setField(manager, "isInitialized", true)
            ReflectionHelpers.setField(manager, "vad", Shadow.newInstanceOf(Vad::class.java))
            ReflectionHelpers.setField(manager, "voiceServiceBinder", object : IVoiceRecognizer.Stub() {
                private var index = 0
                override fun initialize(modelDir: String, numThreads: Int, maxNewTokens: Int) = true
                override fun isLoaded() = true
                override fun releaseModel() = Unit
                override fun transcribe(pcm16le: ByteArray): String {
                    check(unblock.await(10, TimeUnit.SECONDS))
                    return phrases[index++]
                }
            })
            ReflectionHelpers.setField(service, "voiceInputManager", manager)
            ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
                private var reads = 0
                override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                    if (++reads <= 3) return size
                    captured.countDown()
                    Thread.sleep(5)
                    return 0
                }
            })
            if (!continuous) unblock.countDown()
            ReflectionHelpers.callInstanceMethod<Unit>(service, "startVoiceRecognition")
            assertTrue("Capture stalled during decode", captured.await(5, TimeUnit.SECONDS))
            test(service, editor, overlay, unblock)
        } finally {
            unblock.countDown()
            controller.destroy()
            ShadowAudioRecord.clearSource()
            ThemeManager.setVoiceAutoCommit(context, false)
            ThemeManager.setVoiceNoiseSuppressionEnabled(context, true)
            ThemeManager.setVoiceModelType(context, VoiceModelType.DEFAULT.id)
        }
    }

    private fun awaitUi(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(condition())
    }
}
