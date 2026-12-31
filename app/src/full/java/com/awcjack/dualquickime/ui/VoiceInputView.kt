package com.awcjack.dualquickime.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.awcjack.dualquickime.R
import com.awcjack.dualquickime.theme.KeyboardColors
import com.awcjack.dualquickime.theme.ThemeManager

/** Voice overlay for manual review or continuous insertion after each pause. */
class VoiceInputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    enum class State {
        HIDDEN,
        DOWNLOADING,
        LOADING,
        LISTENING,
        PROCESSING,
        STOPPED,
        ERROR
    }

    private var currentState = State.HIDDEN
    private lateinit var colors: KeyboardColors

    // UI components
    private var contentContainer: LinearLayout? = null
    private var statusIcon: TextView? = null
    private var statusText: TextView? = null
    private var transcriptText: TextView? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null
    private var buttonContainer: LinearLayout? = null
    private var resetCancelButton: TextView? = null
    private var stopSendButton: TextView? = null
    private var autoCommit = false
    private var backspaceButton: TextView? = null
    private var commitButton: TextView? = null

    private var pulseAnimator: ObjectAnimator? = null

    // Current transcript text
    private var currentTranscript: String = ""

    // Callbacks
    private var onBackspaceCallback: (() -> Unit)? = null
    private var onCancelCallback: (() -> Unit)? = null
    private var onResetCallback: (() -> Unit)? = null
    private var onFinishCallback: (() -> Unit)? = null
    private var onCommitCallback: ((String) -> Unit)? = null

    private val backspaceHandler = Handler(Looper.getMainLooper())
    private val repeatBackspace = object : Runnable {
        override fun run() {
            if (backspaceButton?.isPressed != true) return
            backspaceHandler.postDelayed(this, KeyboardView.BACKSPACE_REPEAT_INTERVAL)
            onBackspaceCallback?.invoke()
        }
    }

    init {
        loadTheme()
        buildView()
        visibility = View.GONE
    }

    private fun loadTheme() {
        colors = ThemeManager.getKeyboardColors(context)
    }

    private fun buildView() {
        // Consume touches in gaps between controls instead of typing through the overlay.
        isClickable = true
        setBackgroundColor(colors.keyboardBackground)

        contentContainer = LinearLayout(context).apply {
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT
            )
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
        }

        // Status icon (mic or spinner emoji)
        statusIcon = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            textSize = 34f
            text = "🎤"
            gravity = Gravity.CENTER
        }
        contentContainer?.addView(statusIcon)

        // Status text
        statusText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(6)
            }
            textSize = 16f
            setTextColor(colors.keyTextPrimary)
            gravity = Gravity.CENTER
            text = context.getString(R.string.voice_listening)
        }
        contentContainer?.addView(statusText)

        // Progress bar (for download)
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(8)
            ).apply {
                topMargin = dpToPx(16)
                marginStart = dpToPx(32)
                marginEnd = dpToPx(32)
            }
            max = 100
            progress = 0
            visibility = View.GONE
        }
        contentContainer?.addView(progressBar)

        // Progress text
        progressText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(8)
            }
            textSize = 14f
            setTextColor(colors.keyTextSecondary)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        contentContainer?.addView(progressText)

        // Reserve room for controls even when a long transcript fills the overlay.
        transcriptText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            textSize = 20f
            setTextColor(colors.keyTextPrimary)
            gravity = Gravity.CENTER
            movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
            visibility = View.GONE
        }
        contentContainer?.addView(transcriptText)

        buttonContainer = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpToPx(8) }
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        resetCancelButton = addButton(context.getString(R.string.voice_cancel)) {
            if (!autoCommit && currentTranscript.isNotEmpty() &&
                (currentState == State.LISTENING || currentState == State.STOPPED)) {
                onResetCallback?.invoke()
            } else {
                onCancelCallback?.invoke()
            }
        }
        backspaceButton = addButton("⌫") { onBackspaceCallback?.invoke() }.apply {
            contentDescription = context.getString(R.string.voice_backspace)
            textSize = 23f
            setOnTouchListener { key, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        stopBackspaceRepeat()
                        key.isPressed = true
                        // The first deletion may empty the transcript and cancel this repeat.
                        backspaceHandler.postDelayed(repeatBackspace, KeyboardView.BACKSPACE_INITIAL_DELAY)
                        key.performClick()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.x < 0 || event.x >= key.width || event.y < 0 || event.y >= key.height) {
                            stopBackspaceRepeat()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN ->
                        stopBackspaceRepeat()
                }
                true
            }
        }
        stopSendButton = addButton(context.getString(R.string.voice_stop_send)) {
            onFinishCallback?.invoke()
        }
        commitButton = addButton(context.getString(R.string.voice_commit)) {
            if (currentTranscript.isNotEmpty()) onCommitCallback?.invoke(currentTranscript)
        }.apply {
            setTextColor(colors.accentColor)
            background = createAccentButtonBackground()
        }

        contentContainer?.addView(buttonContainer)
        addView(contentContainer)

        // Initial button state
        updateButtonStates()
    }

    private fun addButton(label: String, action: () -> Unit): TextView {
        val button = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(48), 1f).apply {
                marginStart = dpToPx(3)
                marginEnd = dpToPx(3)
            }
            gravity = Gravity.CENTER
            textSize = 15f
            text = label
            setTextColor(colors.keyTextPrimary)
            background = createButtonBackground()
            setOnClickListener { action() }
        }
        buttonContainer?.addView(button)
        return button
    }

    private fun createButtonBackground(): GradientDrawable {
        val bgColor = colors.keyBackground
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(22).toFloat()
            setColor(bgColor)
        }
    }

    private fun createAccentButtonBackground(): GradientDrawable {
        val bgColor = colors.keyBackground
        val strokeColor = colors.accentColor
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(22).toFloat()
            setColor(bgColor)
            setStroke(dpToPx(2), strokeColor)
        }
    }

    private fun updateButtonStates() {
        val listening = currentState == State.LISTENING
        val reviewing = listening || currentState == State.STOPPED
        val pending = reviewing && !autoCommit && currentTranscript.isNotEmpty()
        resetCancelButton?.setText(if (pending) R.string.voice_reset else R.string.voice_cancel)
        stopSendButton?.visibility = if (listening) View.VISIBLE else View.GONE
        backspaceButton?.visibility = if (reviewing) View.VISIBLE else View.GONE
        commitButton?.visibility = if (reviewing && !autoCommit) View.VISIBLE else View.GONE
        commitButton?.isEnabled = pending
        commitButton?.alpha = if (pending) 1f else 0.5f
    }

    fun setAutoCommit(enabled: Boolean) {
        if (autoCommit != enabled) stopBackspaceRepeat()
        autoCommit = enabled
        updateButtonStates()
        setListeningStatus(false)
    }

    fun setOnBackspaceListener(callback: () -> Unit) {
        onBackspaceCallback = callback
    }

    fun setOnCancelListener(callback: () -> Unit) {
        onCancelCallback = callback
    }

    fun setOnResetListener(callback: () -> Unit) {
        onResetCallback = callback
    }

    fun setOnFinishListener(callback: () -> Unit) {
        onFinishCallback = callback
    }

    fun setOnCommitListener(callback: (String) -> Unit) {
        onCommitCallback = callback
    }

    fun setState(state: State) {
        if (state != currentState) stopBackspaceRepeat()
        currentState = state
        visibility = if (state == State.HIDDEN) View.GONE else View.VISIBLE
        val download = state == State.DOWNLOADING
        progressBar?.visibility = if (download) View.VISIBLE else View.GONE
        progressText?.visibility = if (download) View.VISIBLE else View.GONE
        transcriptText?.visibility = when (state) {
            State.LISTENING, State.STOPPED, State.PROCESSING -> View.VISIBLE
            else -> View.GONE
        }
        if (state != State.LISTENING) stopPulseAnimation()
        when (state) {
            State.HIDDEN -> clearTranscript()
            State.DOWNLOADING -> {
                statusIcon?.text = "⬇️"
                statusText?.setText(R.string.voice_downloading_model)
            }
            State.LOADING -> {
                statusIcon?.text = "⏳"
                statusText?.setText(R.string.voice_loading_model)
            }
            State.LISTENING -> {
                statusIcon?.text = "🎤"
                setListeningStatus(false)
                startPulseAnimation()
            }
            State.PROCESSING -> {
                statusIcon?.text = "⏳"
                statusText?.setText(R.string.voice_processing)
            }
            State.STOPPED -> {
                statusIcon?.text = "✓"
                statusText?.setText(R.string.voice_stopped)
            }
            State.ERROR -> statusIcon?.text = "❌"
        }
        updateButtonStates()
    }

    fun setTranscript(text: String) = setTranscript(text, true)

    /**
     * Show the live transcript. Provisional (interim) text from pseudo-streaming
     * is dimmed to signal it isn't finalized yet; committed text is fully opaque.
     */
    fun setTranscript(text: String, isFinal: Boolean) {
        // Ignore provisional (interim) updates once we've left LISTENING — e.g. a
        // late interim worker landing during PROCESSING/STOPPED must not overwrite
        // the committed review transcript. Final updates always apply.
        if (!isFinal && currentState != State.LISTENING) return
        // A single hold must never cross between the review buffer and the editor.
        if (!autoCommit && currentTranscript.isEmpty() != text.isEmpty()) stopBackspaceRepeat()
        currentTranscript = text
        transcriptText?.text = text
        transcriptText?.alpha = if (isFinal) 1.0f else 0.6f
        transcriptText?.apply {
            scrollTo(0, 0)
            if (text.isNotEmpty()) post {
                val bottom = (layout?.height ?: 0) + paddingTop + paddingBottom - height
                scrollTo(0, bottom.coerceAtLeast(0))
            }
        }
        updateButtonStates()
    }

    fun getTranscript(): String = currentTranscript

    fun clearTranscript() = setTranscript("")

    fun setDownloadProgress(progress: Int, statusMessage: String) {
        progressBar?.progress = progress
        progressText?.text = statusMessage
    }

    fun setErrorMessage(message: String) {
        statusText?.text = message
    }

    /**
     * Update only the status line while LISTENING (without touching buttons,
     * the mic pulse or visibility) to flag that a captured segment is being
     * transcribed. No-op in any other state, so it can't disturb the
     * download / error / stopped UI.
     */
    fun setListeningStatus(processing: Boolean) {
        if (currentState != State.LISTENING) return
        statusText?.text = context.getString(
            when {
                processing -> R.string.voice_processing
                autoCommit -> R.string.voice_listening_auto
                else -> R.string.voice_listening
            }
        )
    }

    private fun startPulseAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = ObjectAnimator.ofFloat(statusIcon, "alpha", 1f, 0.4f, 1f).apply {
            duration = 1500
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimator?.cancel()
        statusIcon?.alpha = 1f
    }

    private fun stopBackspaceRepeat() {
        backspaceHandler.removeCallbacks(repeatBackspace)
        backspaceButton?.isPressed = false
    }

    override fun onDetachedFromWindow() {
        stopBackspaceRepeat()
        super.onDetachedFromWindow()
    }

    fun refreshTheme() {
        stopBackspaceRepeat()
        loadTheme()
        removeAllViews()
        buildView()
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * context.resources.displayMetrics.density).toInt()
    }
}
