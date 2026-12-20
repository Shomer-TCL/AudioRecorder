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
import com.dimowner.audiorecorder.dpad.OkHold
import com.dimowner.audiorecorder.dpad.cursorOwns
import com.dimowner.audiorecorder.dpad.isOk
import com.dimowner.audiorecorder.dpad.tabStep
import dagger.hilt.android.AndroidEntryPoint

/**
 * The only launcher screen. Every key is read here and turned into a [Key] for the
 * view model; nothing on screen takes focus, so the D-pad never moves a hidden cursor.
 */
@AndroidEntryPoint
class ShomerActivity : ComponentActivity() {

    private val vm: ShomerViewModel by viewModels()

    private val okHold = OkHold()
    private var sideDownAt = 0L
    private var sideUsed = false // a Left/Right press already switched tabs or seeked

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

    override fun onStop() {
        vm.onStop()
        super.onStop()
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

    private fun keyOf(code: Int): Key? = if (isOk(code)) Key.OK else when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> Key.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT
        KeyEvent.KEYCODE_SOFT_LEFT, KeyEvent.KEYCODE_MENU -> Key.SOFT_LEFT
        KeyEvent.KEYCODE_SOFT_RIGHT -> Key.SOFT_RIGHT
        KeyEvent.KEYCODE_BACK -> Key.BACK
        else -> null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = keyOf(event.keyCode) ?: return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP
        when (key) {
            Key.UP, Key.DOWN -> {
                // While renaming, Up/Down go to the text field as before.
                if (vm.isRenameOpen()) return super.dispatchKeyEvent(event)
                // One step per press or key repeat; the screens keep the row in view.
                if (down) vm.onKey(key)
            }
            Key.LEFT, Key.RIGHT -> {
                val text = vm.renameValue()
                if (text != null) {
                    // Renaming: the cursor takes Left/Right until it reaches that end of the text.
                    return if (cursorOwns(text, event.keyCode)) super.dispatchKeyEvent(event) else true
                }
                if (down && event.repeatCount == 0) {
                    sideDownAt = event.eventTime
                    sideUsed = vm.onTabStep(tabStep(event))
                } else if (down) {
                    // Held during playback: seek, faster the longer it is held.
                    val held = event.eventTime - sideDownAt
                    if (held >= 500 && vm.wantsHoldSeek()) {
                        sideUsed = true
                        vm.onHold(key, held)
                    }
                } else if (up) {
                    if (!sideUsed && !event.isCanceled) vm.onKey(key)
                    sideUsed = false
                }
            }
            Key.OK -> {
                // Press: nothing yet. Held: the screen's second action once. Release: the click,
                // unless a hold already acted.
                if (down) {
                    if (okHold.onDown(event)) vm.onLongOk()
                } else if (up) {
                    if (!okHold.onUp() && !event.isCanceled) vm.onKey(key)
                }
            }
            else -> if (up && !event.isCanceled) vm.onKey(key)
        }
        return true
    }
}
