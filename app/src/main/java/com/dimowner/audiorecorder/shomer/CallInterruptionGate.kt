package com.dimowner.audiorecorder.shomer

/** Ringing and connected are one interruption until Android reports idle. */
internal class CallInterruptionGate {
    var isActive: Boolean = false
        private set

    fun update(callNow: Boolean): Boolean {
        val started = callNow && !isActive
        isActive = callNow
        return started
    }

    fun shouldPause(isRecording: Boolean, isPaused: Boolean): Boolean =
        isActive && isRecording && !isPaused
}
