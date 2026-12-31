package com.awcjack.dualquickime.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SpeechOnsetBufferTest {
    private fun samples(range: IntRange) = range.map { it.toFloat() }.toFloatArray()

    @Test fun recoversClippedSyllableAcrossMicrophoneChunksAfterALongPhrase() {
        val buffer = SpeechOnsetBuffer(16000)
        // Simulate Silero starting 點解 at 解, 160 ms into the first word.
        for (i in 0 until 80) buffer.accept(samples(i * 512 until (i + 1) * 512), i >= 10)
        val speech = samples(2560 until 38000)
        assertArrayEquals(samples(0 until 38000), buffer.restore(2560, speech, 480000), 0f)
    }

    @Test fun limitsPrefixToTwoHundredMillisecondsAndNeverReplaysAPreviousPhrase() {
        val buffer = SpeechOnsetBuffer(100)
        for (i in 0 until 30) buffer.accept(samples(i * 7 until (i + 1) * 7), i == 29)
        assertArrayEquals(samples(178..209), buffer.restore(198, samples(198..209), 3000), 0f)
        buffer.accept(samples(210..249), true)
        assertArrayEquals(samples(210..249), buffer.restore(215, samples(215..249), 3000), 0f)
    }

    @Test fun resetDropsOldAudioAndRestoredAudioFitsDecoderLimit() {
        val buffer = SpeechOnsetBuffer(100)
        buffer.accept(samples(100..160), true)
        buffer.reset()
        buffer.accept(samples(0..19), true)
        assertArrayEquals(samples(7..19), buffer.restore(10, samples(10..19), 13), 0f)
        val speech = samples(20..30)
        assertSame(speech, buffer.restore(20, speech, speech.size))
    }
}
