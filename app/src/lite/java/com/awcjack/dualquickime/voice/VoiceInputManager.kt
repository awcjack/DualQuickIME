package com.awcjack.dualquickime.voice

import android.content.Context

/**
 * Stub VoiceInputManager for lite flavor (no voice input support).
 */
class VoiceInputManager(private val context: Context) {

    companion object {
        const val MODEL_DIR = ""
    }

    fun isModelAvailable(): Boolean = false
    fun hasAudioPermission(): Boolean = false
    fun setModelType(modelType: VoiceModelType) {}
    fun prepareForModel(modelType: VoiceModelType) {}
    fun initialize(): Boolean = false
    fun setOnResultListener(callback: (String, Boolean, Int) -> Unit) {}
    fun setOnErrorListener(callback: (String) -> Unit) {}
    fun setOnProcessingStateListener(callback: (Boolean) -> Unit) {}
    fun startRecording(continuous: Boolean = false, shouldStart: () -> Boolean = { true }): Boolean = false
    fun stopRecording() {}
    fun isRecording(): Boolean = false
    fun release() {}
    fun discardPendingAudio() {}
    fun isCurrentAudio(revision: Int): Boolean = false
}
