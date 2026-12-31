package com.awcjack.dualquickime.voice

/**
 * Silero can place the start of speech partway through the first syllable.
 * Keep up to a second of recent microphone chunks until detection, then hold
 * that window until Sherpa returns the segment and its exact sample offset.
 * Owned by the capture thread. Only the restored audio goes to the decoder.
 */
internal class SpeechOnsetBuffer(private val sampleRate: Int) {
    private val chunks = ArrayDeque<FloatArray>()
    private var captured = 0
    private var first = 0
    private var frozen = false

    fun accept(samples: FloatArray, speechDetected: Boolean) {
        captured += samples.size
        if (frozen) return
        chunks.addLast(samples)
        while (captured - first > sampleRate) first += chunks.removeFirst().size
        frozen = speechDetected
    }

    fun restore(start: Int, speech: FloatArray, maxSamples: Int): FloatArray {
        // Include at most 200 ms before the onset. Keep the existing IPC payload cap.
        val count = minOf(sampleRate / 5, start - first, maxSamples - speech.size)
        val result = if (count > 0 && start <= first + chunks.sumOf { it.size }) {
            val audio = FloatArray(count + speech.size)
            var position = first
            for (chunk in chunks) {
                val from = maxOf(0, start - count - position)
                val to = minOf(chunk.size, start - position)
                if (from < to) chunk.copyInto(audio, position + from - (start - count), from, to)
                position += chunk.size
                if (position >= start) break
            }
            speech.copyInto(audio, count)
        } else speech
        // Never prepend samples from this phrase to the next one.
        chunks.clear()
        first = captured
        frozen = false
        return result
    }

    fun reset() {
        captured = 0
        first = 0
        chunks.clear()
        frozen = false
    }
}
