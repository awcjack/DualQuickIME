package com.awcjack.dualquickime.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VoicePunctuationTest {
    private val manager by lazy { VoiceInputManager(RuntimeEnvironment.getApplication()) }

    @Test fun ordinaryWordsKeepTheirCharacters() {
        for (phrase in listOf("點", "点", "點解", "你點睇", "幾點鐘", "點樣", "几点钟", "一點點")) {
            assertEquals(phrase, manager.convertPunctuation(phrase))
        }
    }

    @Test fun explicitPunctuationCommandsStillWork() {
        assertEquals("你點睇，三點。", manager.convertPunctuation("你點睇逗點三點句號"))
        assertEquals("三点，四点。", manager.convertPunctuation("三点逗点四点句号"))
        assertEquals("。", manager.convertPunctuation("句點"))
        assertEquals("。", manager.convertPunctuation("句点"))
    }
}
