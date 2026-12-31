package com.awcjack.dualquickime.voice

import android.icu.text.BreakIterator
import com.awcjack.dualquickime.util.CjkText

/** One recording's transcript, owned by the IME thread. Only completed segments can auto-insert. */
internal class VoiceTranscript(autoCommit: Boolean) {
    var autoCommit = autoCommit
        private set
    private var pending = ""
    private var preview = ""
    private var previousEnd: Char? = null

    val text: String get() = join(pending, preview)
    val hasPreview: Boolean get() = preview.isNotEmpty()

    fun result(segment: String, isFinal: Boolean, insert: (String) -> Boolean) {
        if (!isFinal) {
            preview = segment
            return
        }
        preview = ""
        // Raw speech is trimmed before conversion. A space or newline here is a command.
        if (segment.isEmpty()) return
        if (autoCommit) {
            // Keep English words separate without adding spaces between Cantonese phrases.
            val last = previousEnd
            val space = last != null && !CjkText.isCjk(last) && !last.isWhitespace() &&
                segment.first().isLetterOrDigit() && !CjkText.isCjk(segment.first())
            if (insert(if (space) " $segment" else segment)) {
                previousEnd = segment.last()
                return
            }
            // Keep the text for manual review if the editor rejects an insertion.
            autoCommit = false
        }
        pending = join(pending, segment)
    }

    /** Edit the review buffer first. In auto mode the editor owns all finalized text. */
    fun backspace(deleteInEditor: () -> Unit) {
        if (autoCommit || text.isEmpty()) {
            previousEnd = null
            deleteInEditor()
        } else {
            val displayed = text
            pending = displayed.take(lastGraphemeStart(displayed))
            preview = ""
        }
    }

    fun clear() {
        pending = ""
        preview = ""
        previousEnd = null
    }

    private fun join(left: String, right: String): String = when {
        left.isEmpty() -> right
        right.isEmpty() -> left
        left.last().isWhitespace() || right.first().isWhitespace() -> left + right
        right.first() in "。，？！；：.,?!;:" || left.last() in "。，？！；：" -> left + right
        else -> "$left $right"
    }
}

internal fun lastGraphemeStart(text: String): Int {
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    iterator.last()
    return iterator.previous().coerceAtLeast(0)
}
