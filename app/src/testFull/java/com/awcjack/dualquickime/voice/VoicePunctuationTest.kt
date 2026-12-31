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
        assertEquals("hello , world", manager.convertPunctuation("hello comma world"))
        assertEquals("command dashboard", manager.convertPunctuation("command dashboard"))
    }

    @Test fun ambiguousCommandsStayLiteralInsidePhrases() {
        for (phrase in listOf(
            "呢句點讀", "这句点什么", "新行業", "更換行李", "轉換行業", "清空格式",
            "我想問號碼", "部分號碼", "索引號碼", "新行政安排", "trial period",
            "please send a quote", "dot com", "plus one", "a new line of products", "我想試 trial period"
        )) {
            assertEquals(phrase, manager.convertPunctuation(phrase))
        }
    }

    @Test fun onlyFinalStandaloneCommandsConvert() {
        for ((command, symbol) in mapOf(
            "句點" to "。", "问号" to "？", "分號" to "；", "空格" to " ",
            "換行" to "\n", "新行" to "\n", "new line" to "\n", "Period" to ".", "dot" to "。"
        )) {
            assertEquals(command, manager.convertPunctuation(command, isFinal = false))
            assertEquals(symbol, manager.convertPunctuation(command))
            assertEquals(symbol, manager.convertPunctuation(" $command。 "))
        }
    }

    @Test fun separateCommandsReachAutomaticAndManualDictation() {
        for (automatic in listOf(false, true)) {
            val transcript = VoiceTranscript(automatic)
            val editor = StringBuilder()
            for (phrase in listOf("幾點", "問號", "換行", "三點", "空格", "出發", "句點")) {
                transcript.result(manager.convertPunctuation(phrase), true) {
                    editor.append(it)
                    true
                }
            }
            assertEquals("幾點？\n三點 出發。", if (automatic) editor.toString() else transcript.text)
        }
    }
}
