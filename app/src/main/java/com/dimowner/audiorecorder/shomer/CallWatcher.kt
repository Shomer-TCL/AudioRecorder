/*
 * Shomer Recorder: pauses a running recording when a phone call starts.
 * Part of the key-driven UI built on Dimowner's Audio Recorder (Apache-2.0).
 */
package com.dimowner.audiorecorder.shomer

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import timber.log.Timber

/**
 * Watches for a phone call (ringing or in call) and calls [onCall] once per call.
 * Android 12+ uses the audio mode listener (no permission needed); older versions use
 * PhoneStateListener, which needs no permission for the call state on Android 11 and below.
 */
class CallWatcher(private val context: Context, private val onCall: () -> Unit) {

    private var phoneListener: Any? = null
    private var modeListener: Any? = null
    private val interruption = CallInterruptionGate()

    internal fun shouldPause(isRecording: Boolean, isPaused: Boolean): Boolean =
        interruption.shouldPause(isRecording, isPaused)

    fun start() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val l = AudioManager.OnModeChangedListener { mode -> onMode(mode) }
                am.addOnModeChangedListener(context.mainExecutor, l)
                modeListener = l
                onMode(am.mode)
            } else {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        onState(state != TelephonyManager.CALL_STATE_IDLE)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
                phoneListener = l
            }
        } catch (e: Exception) {
            Timber.e(e, "CallWatcher start failed")
        }
    }

    private fun onMode(mode: Int) {
        onState(
            mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        )
    }

    private fun onState(callNow: Boolean) {
        if (interruption.update(callNow)) onCall()
    }

    fun stop() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (modeListener as? AudioManager.OnModeChangedListener)?.let {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.removeOnModeChangedListener(it)
                }
            } else {
                (phoneListener as? PhoneStateListener)?.let {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                    @Suppress("DEPRECATION")
                    tm.listen(it, PhoneStateListener.LISTEN_NONE)
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "CallWatcher stop failed")
        }
        modeListener = null
        phoneListener = null
        interruption.update(false)
    }
}
