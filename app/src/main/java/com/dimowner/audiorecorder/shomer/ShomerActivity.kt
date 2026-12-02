/*
 * Shomer Recorder: key-driven UI for a flip phone, built on the engine of
 * Dimowner's Audio Recorder (https://github.com/Dimowner/AudioRecorder, Apache-2.0).
 */
package com.dimowner.audiorecorder.shomer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint

/**
 * The only launcher screen. Every key is read here and turned into a [Key] for the
 * view model; nothing on screen takes focus, so the D-pad never moves a hidden cursor.
 */
@AndroidEntryPoint
class ShomerActivity : ComponentActivity() {

    private val vm: ShomerViewModel by viewModels()

    private var downAt = 0L
    private var longFired = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true || hasMic()) vm.startRecording()
        else vm.showMessage("Microphone permission needed")
    }

    private val folderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> if (uri != null) vm.setSaveFolder(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.request = { req ->
            when (req) {
                UiRequest.NeedRecordPermission -> askAndRecord()
                UiRequest.Finish -> finish()
                UiRequest.MoveToBack -> moveTaskToBack(true)
                UiRequest.PickFolder -> pickFolder()
            }
        }
        vm.activityContext = { this }
        vm.keepScreenOnChanged = { applyKeepScreenOn(it) }
        applyKeepScreenOn(vm.keepScreenOn())
        setContent { ShomerScreen(vm) }
    }

    override fun onStart() {
        super.onStart()
        vm.onStart()
    }

    override fun onDestroy() {
        vm.request = null
        vm.activityContext = null
        vm.keepScreenOnChanged = null
        super.onDestroy()
    }

    private fun applyKeepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun pickFolder() {
        try {
            folderLauncher.launch(null)
        } catch (e: ActivityNotFoundException) {
            vm.showMessage("This phone has no folder picker")
        }
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun askAndRecord() {
        val needed = mutableListOf<String>()
        if (!hasMic()) needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.POST_NOTIFICATIONS
        // No phone-state permission: CallWatcher needs none (audio mode on 12+, call state on 11 and below).
        if (needed.isEmpty()) vm.startRecording() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun keyOf(code: Int): Key? = when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> Key.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.OK
        KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_MENU -> Key.SOFT_LEFT
        KeyEvent.KEYCODE_SOFT_RIGHT -> Key.SOFT_RIGHT
        KeyEvent.KEYCODE_BACK -> Key.BACK
        else -> null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = keyOf(event.keyCode) ?: return super.dispatchKeyEvent(event)
        // While renaming, letters, digits and the cursor go to the text field.
        if (vm.isRenameOpen() && key in setOf(Key.UP, Key.DOWN, Key.LEFT, Key.RIGHT)) {
            return super.dispatchKeyEvent(event)
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    downAt = event.eventTime
                    longFired = false
                    if (key == Key.UP || key == Key.DOWN) vm.onKey(key)
                } else {
                    val held = event.eventTime - downAt
                    when (key) {
                        Key.UP, Key.DOWN -> vm.onKey(key)
                        Key.OK -> if (!longFired && held >= 500) { longFired = true; vm.onLongOk() }
                        Key.LEFT, Key.RIGHT -> if (held >= 500 && vm.wantsHoldSeek()) {
                            longFired = true
                            vm.onHold(key, held)
                        }
                        else -> Unit
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                if (key != Key.UP && key != Key.DOWN && !longFired && !event.isCanceled) vm.onKey(key)
                longFired = false
            }
        }
        return true
    }
}
