package com.awcjack.dualquickime

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.awcjack.dualquickime.convert.ChineseConverter
import com.awcjack.dualquickime.data.AssociatedPhrasesParser
import com.awcjack.dualquickime.data.AssociatedPhrasesTable
import com.awcjack.dualquickime.data.CinParser
import com.awcjack.dualquickime.data.ClipboardHistoryManager
import com.awcjack.dualquickime.data.CompositionState
import com.awcjack.dualquickime.data.RecentCandidateManager
import com.awcjack.dualquickime.data.SimplexTable
import com.awcjack.dualquickime.data.PronunciationMode
import com.awcjack.dualquickime.data.KeyboardDataWorker
import com.awcjack.dualquickime.theme.ThemeManager
import com.awcjack.dualquickime.ui.KeyboardView
import com.awcjack.dualquickime.ui.CandidatePronunciation
import com.awcjack.dualquickime.ui.VoiceInputView
import com.awcjack.dualquickime.voice.ModelDownloadManager
import com.awcjack.dualquickime.voice.VoiceInputManager
import com.awcjack.dualquickime.voice.VoiceSessionWorker
import com.awcjack.dualquickime.voice.VoiceTranscript
import com.awcjack.dualquickime.voice.lastGraphemeStart
import com.awcjack.dualquickime.voice.VoiceModelType
import kotlin.concurrent.thread
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException

/**
 * Quick (速成) Input Method Service for Android.
 *
 * Supports dual-mode Chinese/English input:
 * - TAP on candidate pill to commit Chinese character
 * - SPACE to navigate candidate pages
 * - Type 3rd letter key to commit previous as English and start new composition
 * - ENTER to commit composition as English
 * - Numbers commit composition as English first, then the number
 *
 * Uses embedded Gboard-style candidate bar (not system candidates view).
 */
class DualQuickInputMethodService : InputMethodService() {

    private var simplexTable = SimplexTable(emptyList())
    private var associatedPhrasesTable = AssociatedPhrasesTable.EMPTY
    private var associatedPhrasesLoad: CompletableFuture<AssociatedPhrasesTable>? = null
    private var pendingAssociatedCharacter: String? = null
    @Volatile private var optionalGeneration = 0
    @Volatile private var memoryConstrained = false
    @Volatile private var allocationFailed = false
    @Volatile private var destroyed = false
    private var composition = CompositionState.EMPTY

    private var keyboardView: KeyboardView? = null

    // Associated phrases mode: when true, candidate bar shows associated phrases
    private var isAssociatedPhrasesMode = false
    private var associatedPhrases = listOf<String>()
    private var associatedPhrasesPage = 0
    private var associatedPhrasesOffset = 0  // Actual start index for dynamic pagination
    private var associatedPhrasesDisplayedCount = 0  // How many were displayed on current page
    private var lastCommittedChar = ""

    // Track current keyboard mode
    private var isSymbolMode = false

    // Track original case of letters for English output
    // Maps index position to whether it was uppercase
    private var letterCases = mutableListOf<Boolean>()

    // Email domain suggestion mode: triggered when @ is typed
    private var isEmailSuggestionsMode = false
    private var emailTypedSoFar = ""

    // Whether the currently focused field is a password field
    private var isPasswordField = false
    // Whether password masking is active (user can toggle with the eye button)
    private var isPasswordMaskEnabled = true

    // Track which character set is currently loaded
    private var currentCharsetExtended: Boolean? = null
    private var usingFallbackCharset = false

    // System clipboard manager and listener
    private var clipboardManager: ClipboardManager? = null

    // Voice input components
    private var voiceInputManager: VoiceInputManager? = null
    private var voiceInputView: VoiceInputView? = null
    private var voiceTranscript: VoiceTranscript? = null
    private var rootContainer: FrameLayout? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pronunciationMode = PronunciationMode.NONE
    private var pronunciationPreload: CompletableFuture<*>? = null
    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        handleSystemClipboardChange()
    }

    override fun onCreate() {
        super.onCreate()
        memoryConstrained = isSystemMemoryLow()
        // Load simplex data based on user setting (extended by default)
        loadSimplexTable()

        // Register clipboard listener to capture system clipboard changes
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipboardListener)
    }

    /**
     * Load the simplex table based on user's character set preference.
     */
    private fun loadSimplexTable() {
        currentCharsetExtended = ThemeManager.getUseExtendedCharset(this)
        val filename = if (memoryConstrained) "simplex.cin" else ThemeManager.getSimplexFilename(this)
        usingFallbackCharset = memoryConstrained && currentCharsetExtended == true
        // Do not retain the previous large table while allocating its replacement.
        simplexTable = SimplexTable(emptyList())
        try {
            simplexTable = CinParser().parse(assets.open(filename))
        } catch (e: OutOfMemoryError) {
            usingFallbackCharset = true
            allocationFailed = true
            releaseOptionalMemory()
            if (filename != "simplex.cin") {
                try {
                    simplexTable = CinParser().parse(assets.open("simplex.cin"))
                } catch (_: OutOfMemoryError) {
                    // English keys remain usable even if the basic table cannot fit.
                } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            // Fallback to empty table if loading fails
            simplexTable = SimplexTable(emptyList())
        }
    }

    /**
     * Reload the simplex table (call when character set setting changes).
     */
    fun reloadSimplexTable() {
        loadSimplexTable()
        // Clear current composition since character mappings may have changed
        clearComposition()
    }

    /**
     * Load the associated phrases table from assets.
     */
    private fun loadAssociatedPhrasesTable() {
        if (memoryConstrained || destroyed || associatedPhrasesLoad != null) return
        val token = optionalGeneration
        val future = CompletableFuture<AssociatedPhrasesTable>()
        associatedPhrasesLoad = future
        try {
            KeyboardDataWorker.executor.execute {
                try {
                    val active = { !destroyed && !memoryConstrained && optionalGeneration == token }
                    if (!active()) return@execute
                    val table = AssociatedPhrasesParser().parse(assets.open("associated-phrases.cin"), active)
                    if (active()) future.complete(table)
                } catch (_: CancellationException) {
                    future.cancel(false)
                } catch (e: OutOfMemoryError) {
                    // Stop pronunciation work queued behind this allocation failure.
                    memoryConstrained = true
                    allocationFailed = true
                    CandidatePronunciation.releaseMemory()
                    future.completeExceptionally(e)
                } catch (e: Exception) {
                    future.completeExceptionally(e)
                }
            }
        } catch (e: OutOfMemoryError) {
            memoryConstrained = true
            allocationFailed = true
            CandidatePronunciation.releaseMemory()
            future.completeExceptionally(e)
        } catch (e: Exception) {
            future.completeExceptionally(e)
        }
        future.whenCompleteAsync({ table, error ->
            if (destroyed || optionalGeneration != token) return@whenCompleteAsync
            if (memoryConstrained) {
                releaseOptionalMemory()
            } else if (error == null) {
                associatedPhrasesTable = table
                pendingAssociatedCharacter?.let { character ->
                    pendingAssociatedCharacter = null
                    showAssociatedPhrases(character)
                }
            } else {
                associatedPhrasesLoad = null
            }
        }, { task -> mainHandler.post(task) })
    }

    private fun isSystemMemoryLow(): Boolean {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }.lowMemory
    }

    private fun releaseOptionalMemory(rebuildKeyboard: Boolean = true) {
        memoryConstrained = true
        optionalGeneration++
        associatedPhrasesLoad?.cancel(false)
        associatedPhrasesLoad = null
        associatedPhrasesTable = AssociatedPhrasesTable.EMPTY
        pendingAssociatedCharacter = null
        pronunciationPreload?.cancel(false)
        pronunciationPreload = null
        CandidatePronunciation.releaseMemory()
        keyboardView?.setMemoryConstrained(true, rebuild = rebuildKeyboard)
        clearAssociatedPhrases()
        if (!rebuildKeyboard) return
        when {
            isEmailSuggestionsMode -> updateEmailSuggestionsView()
            composition.hasCandidates -> updateCandidateView()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            releaseOptionalMemory(rebuildKeyboard = level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        releaseOptionalMemory(rebuildKeyboard = isInputViewShown)
    }

    /**
     * Handle system clipboard changes (text copied from other apps).
     */
    private fun handleSystemClipboardChange() {
        if (!ClipboardHistoryManager.isEnabled(this)) return

        val clip = clipboardManager?.primaryClip ?: return
        if (clip.itemCount == 0) return

        val item = clip.getItemAt(0)
        val text = item.coerceToText(this)?.toString()

        if (!text.isNullOrBlank()) {
            ClipboardHistoryManager.addItem(this, text)
        }
    }

    override fun onCreateInputView(): View {
        if (voiceInputView?.visibility == View.VISIBLE) closeVoiceInput()
        // Create root container to hold keyboard and voice input overlay
        rootContainer = FrameLayout(this)

        keyboardView = KeyboardView(this, initiallyMemoryConstrained = memoryConstrained).apply {
            setOnKeyPressListener { event ->
                handleKeyEvent(event)
            }
            setOnModeChangeListener { symbolMode ->
                isSymbolMode = symbolMode
            }
            setOnCandidateSelectedListener { candidate ->
                if (isEmailSuggestionsMode) {
                    handleEmailSuggestionSelected(candidate)
                } else if (isAssociatedPhrasesMode) {
                    // User TAPPED an associated phrase - commit it
                    handleAssociatedPhraseSelected(candidate)
                } else {
                    // User TAPPED a Chinese candidate pill - commit Chinese character
                    // Consume only the active segment (first 1-2 chars) from the buffer
                    val consumed = composition.activeKeyLength
                    val remaining = composition.rawKeys.drop(consumed)
                    val remainingCases = letterCases.drop(consumed).toMutableList()

                    // Record recent candidate usage before composition state changes
                    val lookupCode = composition.rawKeys.take(consumed)
                    if (ThemeManager.getRecentCandidatesEnabled(this@DualQuickInputMethodService) && lookupCode.isNotEmpty()) {
                        RecentCandidateManager.recordUsage(this@DualQuickInputMethodService, lookupCode, candidate)
                    }

                    if (remaining.isNotEmpty()) {
                        // Commit character and continue with remaining buffer
                        commitText(candidate)
                        letterCases = remainingCases
                        // Close candidate grid if open so it doesn't show stale candidates
                        keyboardView?.closeCandidateGrid()
                        updateComposition(remaining)
                    } else {
                        // Buffer fully consumed - commit and show associated phrases
                        clearComposition()
                        commitChinese(candidate)
                    }
                }
            }
            setOnEnglishSelectedListener { _ ->
                // User TAPPED the English pill - commit as English with preserved case
                commitEnglishPreservingCase(composition.rawKeys, letterCases)
                clearComposition()
            }
            setOnPageIndicatorClickedListener {
                handlePageIndicatorClicked()
            }
            setOnCandidateRefreshRequestedListener {
                // Refresh candidate view when returning from symbol/emoji/clipboard/grid mode
                updateCandidateView()
            }
            setOnMaskToggleListener {
                isPasswordMaskEnabled = !isPasswordMaskEnabled
                updateCandidateView()
            }
        }
        honorViewMemoryFallback()
        rootContainer?.addView(keyboardView)

        // Create voice input overlay (initially hidden)
        voiceInputView = VoiceInputView(this).apply {
            setOnCancelListener {
                // Cancel: close voice input without committing
                closeVoiceInput()
            }
            setOnResetListener {
                // Reset: clear the pending text but keep listening
                clearVoiceTranscript()
            }
            setOnBackspaceListener {
                val transcript = voiceTranscript ?: return@setOnBackspaceListener
                // An edited preview becomes review text. Discard its audio so a
                // later final result cannot restore the character just removed.
                if (!transcript.autoCommit && transcript.hasPreview) {
                    voiceInputManager?.discardPendingAudio()
                }
                transcript.backspace { deleteOneGrapheme() }
                setTranscript(transcript.text, !transcript.hasPreview)
            }
            setOnFinishListener {
                finishVoiceInput()
            }
            setOnCommitListener { text ->
                // Commit: commit the text and close voice input
                commitVoiceText(text)
            }
        }
        rootContainer?.addView(voiceInputView)

        return rootContainer!!
    }

    /**
     * Never use fullscreen mode so keyboard is always visible properly.
     */
    override fun onEvaluateFullscreenMode(): Boolean = false

    // The framework default hides the soft keyboard when it thinks a hardware
    // keyboard is attached (docks, Bluetooth keyboards, some OEMs that report one
    // spuriously). Always show our IME — if the user invoked us they want to type.
    override fun onEvaluateInputViewShown(): Boolean = true

    override fun onFinishInputView(finishingInput: Boolean) {
        // Never let an outstanding download, decode or Stop callback type into
        // another editor or reopen the microphone after the keyboard disappears.
        if (!destroyed && voiceInputView?.visibility == View.VISIBLE) closeVoiceInput()
        super.onFinishInputView(finishingInput)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        if (!restarting && voiceInputView?.visibility == View.VISIBLE) closeVoiceInput()
        super.onStartInputView(info, restarting)
        // Invalidate caches to pick up any settings changes
        ThemeManager.invalidateCache()
        ClipboardHistoryManager.invalidateCache()
        RecentCandidateManager.invalidateCache()
        memoryConstrained = isSystemMemoryLow() || allocationFailed
        allocationFailed = false
        if (memoryConstrained) releaseOptionalMemory(rebuildKeyboard = false)
        else CandidatePronunciation.resumeLoading()
        keyboardView?.setMemoryConstrained(memoryConstrained, rebuild = false)

        // Pre-bind the :voice process for models hosted there.
        // Saves the 500 ms – 2 s bindService cold start off the mic-tap path,
        // while still leaving the 700 MB model load lazy.
        if (!memoryConstrained) maybePreBindVoiceService()

        // Check if character set setting changed - reload if needed
        val useExtended = ThemeManager.getUseExtendedCharset(this)
        if (currentCharsetExtended != useExtended || (usingFallbackCharset && !memoryConstrained)) {
            loadSimplexTable()
        }

        isPasswordField = isPasswordInputField(info)
        isPasswordMaskEnabled = true
        // Refresh theme in case it changed in settings
        keyboardView?.refreshTheme()
        honorViewMemoryFallback()
        // Clear composition when starting new input
        clearComposition()
        // Clear associated phrases mode
        clearAssociatedPhrases()
        clearEmailSuggestions()
        // Caps lock from a previous field shouldn't leak into this one — the
        // shift indicator was already redrawn by buildKeyboard via refreshTheme,
        // but the underlying state needs to be cleared explicitly.
        keyboardView?.resetShiftState()
        // Pick the layout that matches the field type. Numeric / phone / datetime
        // fields land on the digit page; everything else gets the QWERTY layout.
        if (isNumericField(info)) {
            isSymbolMode = true
            keyboardView?.setSymbolMode()
        } else {
            isSymbolMode = false
            keyboardView?.setLetterMode()
        }
        // Create the typing view before starting optional asset parsing. A
        // shared serial worker avoids simultaneous dictionary allocations.
        val token = optionalGeneration
        keyboardView?.postOnAnimation {
            if (!destroyed && !memoryConstrained && token == optionalGeneration) {
                loadAssociatedPhrasesTable()
                preloadPronunciations()
            }
        }
    }

    private fun preloadPronunciations() {
        if (memoryConstrained || destroyed) return
        val mode = ThemeManager.getPronunciationMode(this)
        if (mode == pronunciationMode && pronunciationPreload?.isCompletedExceptionally == false) return
        // Cancel this service's notification, not the shared dictionary load.
        pronunciationPreload?.cancel(false)
        pronunciationMode = mode
        pronunciationPreload = null
        if (mode == PronunciationMode.NONE) return
        val token = optionalGeneration
        pronunciationPreload = CandidatePronunciation.preload(this, mode).handleAsync({ _, error ->
            if (destroyed || token != optionalGeneration) return@handleAsync null
            if (generateSequence(error) { it.cause }.any { it is OutOfMemoryError }) {
                allocationFailed = true
                releaseOptionalMemory()
                return@handleAsync null
            }
            if (error != null) throw CompletionException(error)
            if (memoryConstrained || ThemeManager.getPronunciationMode(this) != mode) return@handleAsync null
            if (keyboardView?.refreshCandidateGridPronunciations() == true) return@handleAsync null
            when {
                isAssociatedPhrasesMode -> updateAssociatedPhrasesView()
                composition.hasCandidates -> updateCandidateView()
            }
            null
        }, { task -> mainHandler.post(task) })
    }

    private fun honorViewMemoryFallback() {
        if (!memoryConstrained && keyboardView?.isUsingMemoryFallback() == true) {
            allocationFailed = true
            releaseOptionalMemory()
        }
    }

    /**
     * True when the focused field only accepts digits (number / phone / datetime
     * input classes). Variations like signed/decimal still count — the digit row
     * already includes the relevant symbols on adjacent symbol pages.
     */
    private fun isNumericField(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_DATETIME -> true
            else -> false
        }
    }

    private fun isPasswordInputField(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private fun handleKeyEvent(event: KeyboardView.KeyEvent) {
        pendingAssociatedCharacter = null
        when (event) {
            is KeyboardView.KeyEvent.Letter -> handleLetter(event.char)
            is KeyboardView.KeyEvent.Number -> handleNumber(event.digit)
            is KeyboardView.KeyEvent.Symbol -> handleSymbol(event.char)
            is KeyboardView.KeyEvent.Emoji -> handleEmoji(event.emoji)
            is KeyboardView.KeyEvent.ClipboardPaste -> handleClipboardPaste(event.text)
            KeyboardView.KeyEvent.Space -> handleSpace()
            KeyboardView.KeyEvent.Backspace -> handleBackspace()
            KeyboardView.KeyEvent.Enter -> handleEnter()
            KeyboardView.KeyEvent.VoiceInput -> handleVoiceInput()
            is KeyboardView.KeyEvent.ConvertChinese -> handleConvertChinese(event.direction)
        }
    }

    /**
     * Convert Chinese text between Simplified and Traditional using OpenCC.
     *
     * If the user has a selection, convert the selection. Otherwise fall
     * back to the last sentence before the cursor so the user doesn't have
     * to select first — handy for fixing a sentence they just typed.
     */
    private fun handleConvertChinese(direction: KeyboardView.KeyEvent.ConvertDirection) {
        if (!ChineseConverter.isAvailable()) return

        // Commit any pending composition first so it isn't lost.
        if (composition.rawKeys.isNotEmpty()) {
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        if (isAssociatedPhrasesMode) clearAssociatedPhrases()
        if (isEmailSuggestionsMode) clearEmailSuggestions()

        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString()
        if (!selected.isNullOrEmpty()) {
            val converted = convertWithDirection(selected, direction)
            if (converted != selected) ic.commitText(converted, 1)
            return
        }

        // No selection — grab the last sentence before the cursor.
        // 1024 chars covers the vast majority of short-form writing without
        // pulling unreasonable amounts of surrounding text.
        val before = ic.getTextBeforeCursor(1024, 0)?.toString() ?: return
        val sentence = extractLastSentence(before)
        if (sentence.isEmpty()) return

        val converted = convertWithDirection(sentence, direction)
        if (converted == sentence) return

        ic.beginBatchEdit()
        ic.deleteSurroundingText(sentence.length, 0)
        ic.commitText(converted, 1)
        ic.endBatchEdit()
    }

    private fun convertWithDirection(
        text: String,
        direction: KeyboardView.KeyEvent.ConvertDirection
    ): String = when (direction) {
        KeyboardView.KeyEvent.ConvertDirection.TO_SIMPLIFIED -> ChineseConverter.toSimplified(text)
        KeyboardView.KeyEvent.ConvertDirection.TO_TRADITIONAL -> ChineseConverter.toTraditional(text)
        KeyboardView.KeyEvent.ConvertDirection.AUTO -> ChineseConverter.convertAuto(text)
    }

    /**
     * Return the last sentence in [text] — everything after the last
     * sentence-ending delimiter, trimmed of any trailing delimiters /
     * whitespace so that a final "。" doesn't collapse the result to empty.
     * Falls back to the full string when no delimiter is present.
     */
    private fun extractLastSentence(text: String): String {
        val delimiters = setOf('.', '。', '!', '！', '?', '？', '\n', ';', '；', '…')
        var end = text.length
        while (end > 0 && (text[end - 1] in delimiters || text[end - 1].isWhitespace())) {
            end--
        }
        if (end == 0) return ""
        var start = end - 1
        while (start >= 0 && text[start] !in delimiters) {
            start--
        }
        return text.substring(start + 1)
    }

    private fun handleLetter(char: Char) {
        if (isEmailSuggestionsMode) {
            val lowerChar = char.lowercaseChar()
            commitText(lowerChar.toString())
            emailTypedSoFar += lowerChar
            updateEmailSuggestionsView()
            return
        }
        // Exit associated phrases mode when typing
        if (isAssociatedPhrasesMode) {
            clearAssociatedPhrases()
        }

        val isUpperCase = char.isUpperCase()
        val lowerChar = char.lowercaseChar()
        val newRawKeys = composition.rawKeys + lowerChar

        // Accumulate all letters in the buffer without auto-committing.
        // Candidates are shown for the first 1-2 chars of the buffer.
        letterCases.add(isUpperCase)
        updateComposition(newRawKeys)
    }

    private fun handleNumber(digit: Int) {
        if (isEmailSuggestionsMode) {
            val digitStr = digit.toString()
            commitText(digitStr)
            emailTypedSoFar += digitStr
            updateEmailSuggestionsView()
            return
        }
        // Numbers are regular input - commit any composition as English first
        if (composition.rawKeys.isNotEmpty()) {
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        // Then commit the number
        commitText(digit.toString())
    }

    private fun handleSymbol(char: Char) {
        if (isEmailSuggestionsMode) {
            clearEmailSuggestions()
        }
        // Symbols commit composition as English first
        if (composition.rawKeys.isNotEmpty()) {
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        // Then commit the symbol
        commitText(char.toString())
        if (char == '@' && !isPasswordField) {
            enterEmailSuggestionsMode()
        }
    }

    private fun handleEmoji(emoji: String) {
        if (isEmailSuggestionsMode) clearEmailSuggestions()
        // Emoji commits composition as English first
        if (composition.rawKeys.isNotEmpty()) {
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        // Then commit the emoji
        commitText(emoji)
    }

    private fun handleClipboardPaste(text: String) {
        if (isEmailSuggestionsMode) clearEmailSuggestions()
        // Clipboard paste commits composition as English first
        if (composition.rawKeys.isNotEmpty()) {
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        // Commit the clipboard text
        commitText(text)
    }

    private fun handleSpace() {
        if (isEmailSuggestionsMode) {
            clearEmailSuggestions()
        }
        if (isAssociatedPhrasesMode) {
            // Navigate to next page of associated phrases
            nextAssociatedPhrasesPage()
        } else if (composition.hasCandidates) {
            // NEXT PAGE - do NOT commit
            composition = composition.nextPage()
            updateCandidateView()
        } else if (composition.rawKeys.isNotEmpty()) {
            // No candidates exist - commit as English + space
            commitEnglish(composition.rawKeys + " ")
            clearComposition()
        } else {
            // Just a space (IDLE state)
            commitText(" ")
        }
    }

    private fun handleBackspace() {
        if (isEmailSuggestionsMode) {
            if (emailTypedSoFar.isNotEmpty()) {
                emailTypedSoFar = emailTypedSoFar.dropLast(1)
                deleteOneGrapheme()
                updateEmailSuggestionsView()
            } else {
                clearEmailSuggestions()
                deleteOneGrapheme()
            }
            return
        }
        // Exit associated phrases mode on backspace
        if (isAssociatedPhrasesMode) {
            clearAssociatedPhrases()
            // Also delete the character in text field (grapheme-aware)
            deleteOneGrapheme()
            return
        }

        if (composition.rawKeys.isNotEmpty()) {
            val newKeys = composition.rawKeys.dropLast(1)
            // Also remove the case tracking for the deleted letter
            if (letterCases.isNotEmpty()) {
                letterCases.removeAt(letterCases.lastIndex)
            }
            if (newKeys.isEmpty()) {
                clearComposition()
            } else {
                updateComposition(newKeys)
            }
        } else {
            // Delete character in text field (grapheme-aware for emojis)
            deleteOneGrapheme()
        }
    }

    /**
     * Delete one grapheme cluster (visual character) before the cursor.
     * This handles emojis with skin tones, ZWJ sequences, and other multi-codepoint characters.
     *
     * If the user has a non-empty selection, the entire selection is deleted in
     * one shot (matches the platform expectation that backspace replaces a selection).
     */
    private fun deleteOneGrapheme() {
        val ic = currentInputConnection ?: return

        // If there's a selection, delete the whole selection instead of one char.
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
            return
        }

        // Get text before cursor (enough to cover longest emoji sequences)
        val textBefore = ic.getTextBeforeCursor(32, 0)?.toString() ?: return
        if (textBefore.isEmpty()) return

        val charsToDelete = textBefore.length - lastGraphemeStart(textBefore)
        if (charsToDelete > 0) {
            ic.deleteSurroundingText(charsToDelete, 0)
        }
    }

    private fun handleEnter() {
        if (isEmailSuggestionsMode) {
            clearEmailSuggestions()
        }
        // Exit associated phrases mode on enter
        if (isAssociatedPhrasesMode) {
            clearAssociatedPhrases()
        }

        if (composition.rawKeys.isNotEmpty()) {
            // Commit composition as English
            commitEnglish(composition.rawKeys)
            clearComposition()
        }
        // Send enter key event
        sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_ENTER)
    }

    private fun commitChinese(text: String) {
        // Record usage for recent candidates feature
        if (ThemeManager.getRecentCandidatesEnabled(this) && composition.rawKeys.isNotEmpty()) {
            RecentCandidateManager.recordUsage(this, composition.rawKeys, text)
        }
        commitText(text)
        // Trigger associated phrases lookup based on the last character committed
        showAssociatedPhrases(text.lastOrNull()?.toString() ?: "")
    }

    private fun commitEnglish(text: String) {
        commitEnglishPreservingCase(text, letterCases)
        letterCases.clear()
    }

    private fun commitEnglishPreservingCase(text: String, cases: List<Boolean>) {
        val result = StringBuilder()
        for (i in text.indices) {
            val char = text[i]
            // Use stored case if available, otherwise keep original
            val shouldBeUpper = cases.getOrNull(i) ?: false
            result.append(if (shouldBeUpper) char.uppercaseChar() else char.lowercaseChar())
        }
        commitText(result.toString())
    }

    private fun commitText(text: String) {
        currentInputConnection?.commitText(text, 1)
    }

    // ==================== ASSOCIATED PHRASES ====================

    /**
     * Show associated phrases for the given character.
     * This is called after committing a Chinese character.
     */
    private fun showAssociatedPhrases(character: String) {
        if (character.isEmpty()) {
            clearAssociatedPhrases()
            return
        }

        if (associatedPhrasesTable === AssociatedPhrasesTable.EMPTY && !memoryConstrained) {
            pendingAssociatedCharacter = character
            return
        }

        val phrases = associatedPhrasesTable.lookup(character)
        if (phrases.isEmpty()) {
            clearAssociatedPhrases()
            return
        }

        // Enter associated phrases mode
        isAssociatedPhrasesMode = true
        associatedPhrases = phrases
        associatedPhrasesPage = 0
        associatedPhrasesOffset = 0
        associatedPhrasesDisplayedCount = 0
        lastCommittedChar = character

        updateAssociatedPhrasesView()
    }

    /**
     * Clear associated phrases mode and return to normal input.
     */
    private fun clearAssociatedPhrases() {
        pendingAssociatedCharacter = null
        isAssociatedPhrasesMode = false
        associatedPhrases = emptyList()
        associatedPhrasesPage = 0
        associatedPhrasesOffset = 0
        associatedPhrasesDisplayedCount = 0
        lastCommittedChar = ""
        keyboardView?.clearCandidates()
    }

    /**
     * Update the candidate bar to show associated phrases.
     * Uses dynamic pagination based on what fits on screen.
     */
    private fun updateAssociatedPhrasesView() {
        val pageSize = ThemeManager.getCandidatesPerPage(this)
        val totalPages = (associatedPhrases.size + pageSize - 1) / pageSize
        // Use dynamic offset instead of fixed page calculation
        val startIndex = associatedPhrasesOffset
        val endIndex = minOf(startIndex + pageSize, associatedPhrases.size)
        val currentPagePhrases = if (startIndex < associatedPhrases.size) {
            associatedPhrases.subList(startIndex, endIndex)
        } else {
            emptyList()
        }

        keyboardView?.let { view ->
            // Clear composition display since we're showing associated phrases
            view.setComposition("", "")

            // Show associated phrases in candidate bar
            val displayedCount = view.setCandidates(
                candidates = currentPagePhrases,
                currentPage = associatedPhrasesPage + 1,
                totalCandidates = associatedPhrases.size,
                startOffset = startIndex,
                pronunciationContext = lastCommittedChar
            )
            // Track how many were actually displayed for dynamic pagination
            associatedPhrasesDisplayedCount = displayedCount
        }
    }

    /**
     * Handle associated phrase selection.
     */
    private fun handleAssociatedPhraseSelected(phrase: String) {
        commitText(phrase)
        // Show associated phrases for the last character of the selected phrase
        val lastChar = if (phrase.isEmpty()) "" else phrase.substring(phrase.offsetByCodePoints(phrase.length, -1))
        showAssociatedPhrases(lastChar)
    }

    /**
     * Navigate to the next page of associated phrases.
     * Uses dynamic offset based on how many were actually displayed.
     */
    private fun nextAssociatedPhrasesPage() {
        // Move offset by the number of phrases that were actually displayed
        val nextOffset = associatedPhrasesOffset + associatedPhrasesDisplayedCount.coerceAtLeast(1)
        if (nextOffset >= associatedPhrases.size) {
            // Wrap to beginning
            associatedPhrasesPage = 0
            associatedPhrasesOffset = 0
        } else {
            associatedPhrasesPage++
            associatedPhrasesOffset = nextOffset
        }
        updateAssociatedPhrasesView()
    }

    // ==================== EMAIL DOMAIN SUGGESTIONS ====================

    private fun enterEmailSuggestionsMode() {
        isEmailSuggestionsMode = true
        emailTypedSoFar = ""
        // @ is on the symbol keyboard; return to letter mode so the candidate bar is visible
        if (isSymbolMode) {
            isSymbolMode = false
            keyboardView?.setLetterMode()
        }
        updateEmailSuggestionsView()
    }

    private fun clearEmailSuggestions() {
        isEmailSuggestionsMode = false
        emailTypedSoFar = ""
        keyboardView?.clearCandidates()
    }

    private fun updateEmailSuggestionsView() {
        val filtered = EMAIL_DOMAINS.filter { it.startsWith(emailTypedSoFar) }
        if (filtered.isEmpty()) {
            clearEmailSuggestions()
            return
        }
        keyboardView?.let { view ->
            view.setComposition("", "")
            view.setCandidates(
                candidates = filtered,
                currentPage = 1,
                totalCandidates = filtered.size,
                startOffset = 0
            )
        }
    }

    private fun handleEmailSuggestionSelected(domain: String) {
        val remaining = domain.drop(emailTypedSoFar.length)
        if (remaining.isNotEmpty()) {
            commitText(remaining)
        }
        clearEmailSuggestions()
    }

    private fun updateComposition(rawKeys: String) {
        val pageSize = ThemeManager.getCandidatesPerPage(this)

        // Look up candidates for the first 1-2 chars of the buffer.
        // Try 2-char code first, fall back to 1-char if no match.
        var lookupKeys = rawKeys.take(2)
        var candidates = simplexTable.lookup(lookupKeys)

        if (candidates.isEmpty() && lookupKeys.length == 2) {
            lookupKeys = rawKeys.take(1)
            candidates = simplexTable.lookup(lookupKeys)
        }

        // Reorder candidates based on recent usage if enabled
        if (ThemeManager.getRecentCandidatesEnabled(this)) {
            candidates = RecentCandidateManager.reorderCandidates(this, lookupKeys, candidates)
        }

        composition = CompositionState(
            rawKeys = rawKeys,
            candidates = candidates,
            currentPage = 0,
            pageSize = pageSize,
            activeKeyLength = if (candidates.isNotEmpty()) lookupKeys.length else minOf(rawKeys.length, 2)
        )
        updateUI()
    }

    private fun clearComposition() {
        pendingAssociatedCharacter = null
        composition = CompositionState.EMPTY
        letterCases.clear()
        keyboardView?.clearCandidates()
    }

    /**
     * Get the raw keys with proper case applied for display purposes.
     */
    private fun getDisplayKeys(): String {
        val result = StringBuilder()
        for (i in composition.rawKeys.indices) {
            val char = composition.rawKeys[i]
            val shouldBeUpper = letterCases.getOrNull(i) ?: false
            result.append(if (shouldBeUpper) char.uppercaseChar() else char.lowercaseChar())
        }
        return result.toString()
    }

    private fun updateUI() {
        updateCandidateView()
    }

    private fun updateCandidateView() {
        keyboardView?.let { view ->
            val isMasked = isPasswordField && isPasswordMaskEnabled
            val radicals = if (isMasked) "" else composition.radicalDisplay
            val keys = if (isMasked) "*".repeat(composition.rawKeys.length) else getDisplayKeys()
            view.setComposition(radicals, keys)
            view.setMaskToggle(
                show = isPasswordField && composition.rawKeys.isNotEmpty(),
                isMasked = isPasswordMaskEnabled
            )

            if (composition.hasCandidates) {
                val displayedCount = view.setCandidates(
                    candidates = composition.currentPageCandidates,
                    currentPage = composition.currentPage + 1, // 1-based for display
                    totalCandidates = composition.candidates.size,
                    startOffset = composition.displayOffset
                )
                // Track how many candidates were actually displayed for dynamic pagination
                composition = composition.withDisplayedCount(displayedCount)
            } else if (composition.rawKeys.isNotEmpty()) {
                if (isPasswordField) {
                    // No Chinese match — keep displaying the masked/unmasked English pill only
                    view.clearCandidateSlotsOnly()
                } else {
                    view.showNoMatch()
                }
            } else {
                view.clearCandidates()
            }
        }
    }

    // ==================== VIEW ALL CANDIDATES ====================

    /**
     * Handle clicking the page indicator to show all candidates in a full grid view.
     */
    private fun handlePageIndicatorClicked() {
        val allCandidates = if (isAssociatedPhrasesMode) {
            associatedPhrases
        } else {
            composition.candidates
        }

        if (allCandidates.isEmpty()) return

        keyboardView?.showCandidateGrid(allCandidates)
    }

    // ==================== VOICE INPUT ====================

    private fun handleVoiceInput() {
        // Check if voice input is enabled in settings
        if (!ThemeManager.getVoiceInputEnabled(this)) {
            return
        }

        // Get the user's selected model type
        val selectedModelType = VoiceModelType.fromId(ThemeManager.getVoiceModelType(this))

        // Check if the selected model is downloaded
        if (!ModelDownloadManager.isModelDownloaded(this, selectedModelType)) {
            // Start model download for the selected model
            startModelDownload(selectedModelType)
            return
        }

        // Check audio permission
        if (!hasAudioPermission()) {
            // Open settings to request permission (IME can't directly request permissions)
            requestAudioPermission()
            return
        }

        // Start voice recognition
        startVoiceRecognition()
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAudioPermission() {
        // IME services cannot directly request runtime permissions
        // Open the app settings activity which can request the permission
        try {
            val intent = Intent(this, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("request_audio_permission", true)
            }
            startActivity(intent)
        } catch (e: Exception) {
            voiceInputView?.setState(VoiceInputView.State.ERROR)
            voiceInputView?.setErrorMessage(getString(R.string.voice_permission_required))
        }
    }

    private fun startModelDownload(modelType: VoiceModelType) {
        val isCurrent = voiceSessionWorker.currentSession()
        voiceInputView?.setState(VoiceInputView.State.DOWNLOADING)
        voiceInputView?.setDownloadProgress(0, getString(R.string.voice_download_starting))

        ModelDownloadManager.downloadModel(this, modelType, object : ModelDownloadManager.DownloadCallback {
            override fun onProgress(bytesDownloaded: Long, totalBytes: Long, currentFile: String) {
                val progress = ((bytesDownloaded.toFloat() / totalBytes) * 100).toInt()
                val mbDownloaded = bytesDownloaded / 1_000_000
                val mbTotal = totalBytes / 1_000_000
                val message = "$mbDownloaded / $mbTotal MB"

                mainHandler.post {
                    if (!isCurrent()) return@post
                    voiceInputView?.setDownloadProgress(progress, message)
                }
            }

            override fun onComplete() {
                mainHandler.post {
                    if (!isCurrent()) return@post
                    voiceInputView?.setState(VoiceInputView.State.HIDDEN)
                    // After download complete, check permission and start
                    if (hasAudioPermission()) {
                        startVoiceRecognition()
                    } else {
                        requestAudioPermission()
                    }
                }
            }

            override fun onError(message: String) {
                mainHandler.post {
                    if (!isCurrent()) return@post
                    voiceInputView?.setState(VoiceInputView.State.ERROR)
                    voiceInputView?.setErrorMessage(message)
                }
            }
        })
    }

    // Guards against tapping the mic twice while the previous start is still
    // initializing — Qwen3-ASR's bind and model load otherwise let
    // a second tap queue another full init in parallel.
    @Volatile
    private var voiceStartInProgress = false
    private val voiceSessionWorker = VoiceSessionWorker()

    // One-shot per IME-process lifetime. Once we've kicked off a voice
    // service pre-bind we don't repeat it on every onStartInputView. Reset
    // implicitly when the IME service is destroyed and recreated.
    @Volatile
    private var voiceServicePreBindAttempted = false

    /**
     * Speculatively bind the :voice process while the user is still typing,
     * so that when they eventually tap the mic the bindService cold start
     * (typically 0.5 – 2 s on the user-visible path) is already paid. Cheap
     * — the bind brings up the process but doesn't load the model weights.
     *
     * Triggered from [onStartInputView] the first time it runs in a given
     * IME lifecycle. No-op if voice is disabled, the selected model isn't
     * hosted by VoiceService, or the model files haven't been downloaded yet (no point
     * spinning up a process that would have nothing to load).
     */
    private fun maybePreBindVoiceService() {
        if (voiceServicePreBindAttempted) return
        if (!ThemeManager.getVoiceInputEnabled(this)) return

        val selectedModel = VoiceModelType.fromId(ThemeManager.getVoiceModelType(this))
        if (!selectedModel.usesVoiceService) return
        if (!ModelDownloadManager.isModelDownloaded(this, selectedModel)) return

        voiceServicePreBindAttempted = true

        if (voiceInputManager == null) {
            voiceInputManager = VoiceInputManager(this)
        }
        voiceInputManager?.prepareForModel(selectedModel)
    }

    private fun startVoiceRecognition() {
        // Debounce: if a start is already in flight, ignore. The Cancel button
        // on the voice overlay is the way out, not a second mic tap.
        if (destroyed || voiceStartInProgress) return
        voiceStartInProgress = true
        val continuous = ThemeManager.getVoiceAutoCommit(this)
        val transcript = VoiceTranscript(continuous)
        voiceTranscript = transcript
        voiceInputView?.setAutoCommit(continuous)

        // Show LOADING immediately so the user knows the keyboard responded.
        // The previous flow left the overlay HIDDEN until init finished, which
        // made the first tap look dead during the 2–5 s Qwen3-ASR cold start.
        voiceInputView?.setState(VoiceInputView.State.LOADING)

        // Get the user's selected model type
        val selectedModelType = VoiceModelType.fromId(ThemeManager.getVoiceModelType(this))

        // Initialize voice input manager if needed
        if (voiceInputManager == null) {
            voiceInputManager = VoiceInputManager(this)
        }

        val manager = voiceInputManager ?: run {
            voiceStartInProgress = false
            return
        }

        // Both initialize() and startRecording() can load the native model:
        // the latter reloads weights after the idle memory release.
        voiceSessionWorker.start { isCurrent ->
            try {
                manager.setModelType(selectedModelType)
                val initialized = manager.initialize()
                if (!isCurrent()) return@start
                if (initialized) {
                    manager.setOnResultListener { text, isFinal, revision ->
                        mainHandler.post {
                            if (!isCurrent() || !manager.isCurrentAudio(revision)) return@post
                            val wasAuto = transcript.autoCommit
                            transcript.result(text, isFinal) { currentInputConnection?.commitText(it, 1) == true }
                            if (wasAuto && !transcript.autoCommit) voiceInputView?.setAutoCommit(false)
                            voiceInputView?.setTranscript(transcript.text, isFinal)
                        }
                    }
                    manager.setOnErrorListener { error ->
                        mainHandler.post {
                            if (isCurrent()) {
                                closeVoiceInput()
                                voiceInputView?.setState(VoiceInputView.State.ERROR)
                                voiceInputView?.setErrorMessage(error)
                            }
                        }
                    }
                    manager.setOnProcessingStateListener { processing ->
                        mainHandler.post {
                            if (isCurrent()) voiceInputView?.setListeningStatus(processing)
                        }
                    }
                }
                val started = initialized && manager.startRecording(continuous, isCurrent)
                // Cancel may arrive during a blocking native reload. Cleanup is
                // serialized before any subsequent session starts.
                if (!isCurrent()) {
                    if (started) manager.stopRecording()
                    return@start
                }
                mainHandler.post {
                    if (!isCurrent()) return@post
                    voiceStartInProgress = false
                    if (started) {
                        voiceInputView?.setState(VoiceInputView.State.LISTENING)
                    } else {
                        voiceInputView?.setState(VoiceInputView.State.ERROR)
                        voiceInputView?.setErrorMessage(getString(
                            if (initialized) R.string.voice_start_failed else R.string.voice_init_failed
                        ))
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (!isCurrent()) return@post
                    voiceStartInProgress = false
                    voiceInputView?.setState(VoiceInputView.State.ERROR)
                    voiceInputView?.setErrorMessage(getString(R.string.voice_init_failed))
                }
            }
        }
    }

    /** Close voice input without committing any pending text. */
    private fun closeVoiceInput() {
        val manager = voiceInputManager
        voiceSessionWorker.cancel { manager?.stopRecording() }
        voiceTranscript = null
        voiceInputView?.setState(VoiceInputView.State.HIDDEN)
        voiceStartInProgress = false
    }

    /** Stop flushes the last phrase through the same result listener, exactly once. */
    private fun finishVoiceInput() {
        val manager = voiceInputManager ?: return closeVoiceInput()
        val transcript = voiceTranscript ?: return closeVoiceInput()
        voiceInputView?.setState(VoiceInputView.State.PROCESSING)
        voiceSessionWorker.finish { isCurrent ->
            manager.stopRecording()
            // The capture thread posted every final result before stopRecording returned.
            mainHandler.post {
                if (!isCurrent()) return@post
                if (transcript.autoCommit) {
                    closeVoiceInput()
                } else {
                    voiceInputView?.setState(VoiceInputView.State.STOPPED)
                    voiceInputView?.setTranscript(transcript.text)
                }
            }
        }
    }

    /**
     * Clear the pending transcript but keep listening.
     */
    private fun clearVoiceTranscript() {
        voiceInputView?.clearTranscript()
        voiceTranscript?.clear()
        voiceInputManager?.discardPendingAudio()
    }

    /**
     * Commit the recognized voice text and close voice input.
     */
    private fun commitVoiceText(text: String) {
        if (text.isNotEmpty()) {
            commitText(text)
        }
        closeVoiceInput()
    }

    override fun onDestroy() {
        destroyed = true
        optionalGeneration++
        associatedPhrasesLoad?.cancel(false)
        associatedPhrasesLoad = null
        pronunciationPreload?.cancel(false)
        pronunciationPreload = null
        super.onDestroy()
        // Release voice input resources off the main thread: release() makes a
        // synchronous cross-process releaseModel() Binder call that can block on
        // the :voice recognizerLock for the length of an in-flight decode
        // (several seconds for Qwen3-ASR). Doing it on the UI thread here would
        // be an ANR-class teardown stall. The :voice process memory is reclaimed
        // by the OS regardless.
        val manager = voiceInputManager
        voiceSessionWorker.close { manager?.release() }
        voiceInputManager = null
        // Unregister clipboard listener to avoid memory leaks
        clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
    }

    companion object {
        private val EMAIL_DOMAINS = listOf(
            "gmail.com", "protonmail.com", "yahoo.com", "outlook.com", "hotmail.com",
            "icloud.com", "me.com", "live.com", "msn.com"
        )
    }
}
