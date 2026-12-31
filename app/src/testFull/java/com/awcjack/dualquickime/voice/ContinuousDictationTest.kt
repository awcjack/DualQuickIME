package com.awcjack.dualquickime.voice

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.awcjack.dualquickime.R
import com.awcjack.dualquickime.SettingsActivity
import com.awcjack.dualquickime.theme.ThemeManager
import com.awcjack.dualquickime.ui.VoiceInputView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ContinuousDictationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun autoInsertIsOptInAndSurvivesReopeningSettings() {
        context.getSharedPreferences("dualquick_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val first = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val toggle = first.get().findViewById<SwitchCompat>(R.id.switchVoiceAutoCommit)
            assertFalse(toggle.isChecked)
            toggle.performClick()
            assertTrue(ThemeManager.getVoiceAutoCommit(context))
        } finally {
            first.pause().stop().destroy()
        }
        val second = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val toggle = second.get().findViewById<SwitchCompat>(R.id.switchVoiceAutoCommit)
            assertTrue(toggle.isChecked)
            toggle.performClick()
            assertFalse(ThemeManager.getVoiceAutoCommit(context))
        } finally {
            second.pause().stop().destroy()
        }
    }

    @Test fun onlyCompletedPhrasesReachTheEditorAndRepeatsAreAllowed() {
        val transcript = VoiceTranscript(true)
        val commits = mutableListOf<String>()
        transcript.result("你", false, commits::add)
        assertEquals("你", transcript.text)
        assertTrue(commits.isEmpty())
        transcript.result("你好", true, commits::add)
        assertEquals("", transcript.text)
        transcript.result("你好", true, commits::add)
        transcript.result(" ", true, commits::add)
        transcript.result("今天天氣好", true, commits::add)
        assertEquals(listOf("你好", "你好", "今天天氣好"), commits)
        assertTrue(transcript.autoCommit)
    }

    @Test fun backspaceInAutoModeEditsTheEditorEvenDuringAPreview() {
        val transcript = VoiceTranscript(true)
        val editor = StringBuilder()
        val commit = { text: String -> editor.append(text); true }
        transcript.result("hello", true, commit)
        transcript.result("world!", true, commit)
        transcript.result("下", false, commit)
        transcript.backspace { editor.deleteCharAt(editor.lastIndex) }
        assertEquals("hello world", editor.toString())
        assertEquals("下", transcript.text)
        transcript.result("下一句", true, commit)
        assertEquals("hello world下一句", editor.toString())
    }

    @Test fun manualReviewKeepsEditsAndDeletesOneGraphemeAtATime() {
        val transcript = VoiceTranscript(false)
        val insert = { _: String -> error("manual mode must not auto-insert") }
        transcript.result("你好👋🏽", true, insert)
        transcript.backspace { fail("should edit the pending text") }
        assertEquals("你好", transcript.text)
        transcript.result("世", false, insert)
        transcript.result("世界", true, insert)
        assertEquals("你好 世界", transcript.text)
        transcript.backspace { fail("should edit the pending text") }
        assertEquals("你好 世", transcript.text)
        transcript.clear()
        var deletions = 0
        transcript.backspace { deletions++ }
        assertEquals(1, deletions)
    }

    @Test fun rejectedInsertFallsBackToManualReviewWithoutLosingText() {
        val transcript = VoiceTranscript(true)
        transcript.result("第一句", true) { false }
        assertFalse(transcript.autoCommit)
        transcript.result("第二句", true) { error("manual review") }
        assertEquals("第一句 第二句", transcript.text)
    }

    @Test fun listeningAndReviewOfferBackspaceAndAutoModeKeepsCancelDuringPreview() {
        val view = VoiceInputView(context)
        val buttons = textViews(view)
        fun button(id: Int) = buttons.single { it.text == context.getString(id) }
        val backspace = buttons.single { it.contentDescription == context.getString(R.string.voice_backspace) }
        var deletes = 0
        var cancels = 0
        view.setOnBackspaceListener { deletes++ }
        view.setOnCancelListener { cancels++ }
        view.setState(VoiceInputView.State.LOADING)
        assertEquals(View.GONE, backspace.visibility)
        view.setAutoCommit(true)
        view.setState(VoiceInputView.State.LISTENING)
        view.setTranscript("未完成", false)
        assertEquals(View.GONE, button(R.string.voice_commit).visibility)
        button(R.string.voice_cancel).performClick()
        assertEquals(1, cancels)
        assertEquals(View.VISIBLE, backspace.visibility)
        backspace.performClick()
        view.setState(VoiceInputView.State.PROCESSING)
        assertEquals(View.GONE, backspace.visibility)
        view.setAutoCommit(false)
        view.setState(VoiceInputView.State.STOPPED)
        view.setTranscript("文字")
        assertTrue(button(R.string.voice_commit).isEnabled)
        assertEquals(View.VISIBLE, backspace.visibility)
        backspace.performClick()
        assertEquals(2, deletes)
        view.setState(VoiceInputView.State.HIDDEN)
    }

    private fun textViews(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) }
        else -> emptyList()
    }
}
