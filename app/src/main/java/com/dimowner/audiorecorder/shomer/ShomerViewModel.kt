/*
 * Shomer Recorder: key-driven UI for a flip phone, built on the engine of
 * Dimowner's Audio Recorder (https://github.com/Dimowner/AudioRecorder, Apache-2.0).
 */
package com.dimowner.audiorecorder.shomer

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dimowner.audiorecorder.BuildConfig
import com.dimowner.audiorecorder.audio.player.AudioPlaybackService
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.dpad.wrapTab
import com.dimowner.audiorecorder.exception.AppException
import com.dimowner.audiorecorder.util.AndroidUtils
import com.dimowner.audiorecorder.util.FileUtil
import com.dimowner.audiorecorder.v2.audio.AudioRecordingService
import com.dimowner.audiorecorder.v2.audio.AudioRecordingServiceEvent
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.extensions.getTreeDisplayName
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.BitRate
import com.dimowner.audiorecorder.v2.data.model.ChannelCount
import com.dimowner.audiorecorder.v2.data.model.NameFormat
import com.dimowner.audiorecorder.v2.data.model.PlaybackSpeed
import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.SampleRate
import com.dimowner.audiorecorder.v2.data.model.SortOrder
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.log10

enum class Tab { RECORD, PLAY }

enum class Key { UP, DOWN, LEFT, RIGHT, OK, SOFT_LEFT, SOFT_RIGHT, BACK }

data class MenuItem(
    val label: String,
    val value: String? = null,
    val checked: Boolean = false,
    val opensSub: Boolean = false,
    val action: () -> Unit,
)

sealed class Overlay {
    data class Menu(val title: String, val items: List<MenuItem>, val selected: Int = 0) : Overlay()
    data class Rename(val recordId: Long, val text: TextFieldValue) : Overlay()
    data class Info(val title: String, val lines: List<String>) : Overlay()
    data class Trash(val records: List<Record>, val selected: Int = 0, val session: Any = Any()) : Overlay()
}

data class ShomerState(
    val tab: Tab = Tab.RECORD,
    val dark: Boolean = true,
    val themeIndex: Int = 0,
    val followSystem: Boolean = true,
    // Record
    val isRecording: Boolean = false,
    val recordingPaused: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val level: Float = 0f,
    val timeLeftSec: Long = -1,
    val formatLine: String = "",
    val lastSaved: String? = null,
    // Play
    val records: List<Record> = emptyList(),
    val selected: Int = 0,
    val playingId: Long = -1,
    val isPaused: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: PlaybackSpeed = PlaybackSpeed.X1,
    val selectMode: Boolean = false,
    val checkedIds: Set<Long> = emptySet(),
    val undoIds: List<Long> = emptyList(),
    // Overlays and messages
    val overlays: List<Overlay> = emptyList(),
    val message: String? = null,
) {
    val isPlaybackActive: Boolean get() = playingId >= 0
    val topOverlay: Overlay? get() = overlays.lastOrNull()
}

/** Asks the activity for something only it can do. */
sealed class UiRequest {
    data object NeedRecordPermission : UiRequest()
    data object Finish : UiRequest()
    data object MoveToBack : UiRequest()
    data object PickFolder : UiRequest()
}

private const val HOLD_INTERVAL_MS = 250L
private const val RESTART_WINDOW_MS = 3000L
private const val LIST_PAGE_SIZE = 5000
private const val RECORDING_METER_INTERVAL_MS = 125L

@SuppressWarnings("LargeClass", "TooManyFunctions")
@HiltViewModel
class ShomerViewModel @Inject constructor(
    private val records: RecordsDataSource,
    private val files: FileDataSource,
    private val prefs: PrefsV2,
    private val player: PlayerContractNew.Player,
    @param:IoDispatcher private val io: CoroutineDispatcher,
    @ApplicationContext context: Context,
) : AndroidViewModel(context as Application) {

    private val app: Context get() = getApplication<Application>().applicationContext
    private val shomerPrefs = ShomerPrefs(context)

    private val _state = mutableStateOf(ShomerState())
    val state: State<ShomerState> = _state
    private var s: ShomerState
        get() = _state.value
        set(v) { _state.value = v }

    var request: ((UiRequest) -> Unit)? = null

    private var recService: AudioRecordingService? = null
    private var recBound = false
    private var recJobs = mutableListOf<Job>()
    private var messageJob: Job? = null
    private var undoJob: Job? = null
    private var trashJob: Job? = null
    private var recordsLoadGeneration = 0L
    private var lastHoldSeek = 0L
    private var diskPoll: Job? = null
    private var diskRead: Job? = null
    private var screenStarted = false

    private val recConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? AudioRecordingService.ServiceBinder)?.getService() ?: return
            recService = svc
            recBound = true
            // Shomer draws no waveform: skip the per-tick waveform array copy in the service.
            svc.liveWaveformEnabled = false
            recJobs.forEach { it.cancel() }
            recJobs.clear()
            recJobs += viewModelScope.launch {
                var lastMeterUpdate: Long? = null
                svc.recordingState.collect { st ->
                    val recording = st.isRecording()
                    val paused = st.isPaused()
                    val elapsedMs = if (recording) st.durationMills / 1000L * 1000L else 0L
                    val previous = s
                    val transition = previous.isRecording != recording || previous.recordingPaused != paused
                    val now = SystemClock.elapsedRealtime()
                    val last = lastMeterUpdate
                    val updateMeter = transition || last == null || now - last >= RECORDING_METER_INTERVAL_MS
                    val level = when {
                        !recording || paused -> 0f
                        updateMeter -> levelOf(st.amplitude)
                        else -> previous.level
                    }
                    if (updateMeter) lastMeterUpdate = now
                    if (transition || elapsedMs != previous.recordingElapsedMs || level != previous.level) {
                        s = previous.copy(isRecording = recording, recordingPaused = paused,
                            recordingElapsedMs = elapsedMs, level = level)
                    }
                }
            }
            recJobs += viewModelScope.launch {
                svc.event.collect { ev -> onRecordingEvent(ev) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recService = null
        }
    }

    private val playerCallback = object : PlayerContractNew.PlayerCallback {
        override fun onStartPlay() {
            viewModelScope.launch { s = s.copy(isPaused = false) }
        }
        override fun onPlayProgress(mills: Long) {
            viewModelScope.launch { s = s.copy(positionMs = mills) }
        }
        override fun onPausePlay() {
            viewModelScope.launch { s = s.copy(isPaused = true) }
        }
        override fun onSeek(mills: Long) {
            viewModelScope.launch { s = s.copy(positionMs = mills) }
        }
        override fun onStopPlay() {
            viewModelScope.launch {
                s = s.copy(playingId = -1, isPaused = false, positionMs = 0)
            }
        }
        override fun onError(throwable: AppException) {
            Timber.e(throwable)
            viewModelScope.launch {
                s = s.copy(playingId = -1, isPaused = false, positionMs = 0)
                showMessage("Can't play this recording")
            }
        }
    }

    init {
        firstRunSetup()
        s = s.copy(
            dark = prefs.isDarkTheme,
            themeIndex = shomerPrefs.themeIndex,
            followSystem = shomerPrefs.followSystem,
            speed = PlaybackSpeed.entries.getOrElse(shomerPrefs.playbackSpeedIndex) { PlaybackSpeed.X1 },
        )
        player.setPlaybackSpeed(s.speed.value)
        player.addPlayerCallback(playerCallback)
        if (player.isPlaying() || player.isPaused()) {
            s = s.copy(playingId = prefs.activeRecordId, isPaused = player.isPaused())
        }
        app.bindService(Intent(app, AudioRecordingService::class.java), recConnection, Context.BIND_AUTO_CREATE)
        refreshFormat()
    }

    private fun firstRunSetup() {
        if (!shomerPrefs.initialised) {
            prefs.settingNamingFormat = NameFormat.DateIso8601
            prefs.askToRenameAfterRecordingStopped = false
            prefs.isDarkTheme = true
            shomerPrefs.initialised = true
        }
        // Shomer modern look (modern-1): switch to the Shomer palette once.
        if (!shomerPrefs.modernApplied) {
            shomerPrefs.themeIndex = SHOMER_THEME_INDEX
            prefs.isDarkTheme = true
            shomerPrefs.modernApplied = true
        }
        // Shomer + dark was set by the app itself, so it counts as "nothing chosen": follow the phone.
        // Any other colour, or Dark mode turned off, was chosen by hand and stays.
        if (!shomerPrefs.followApplied) {
            shomerPrefs.followSystem = shomerPrefs.themeIndex == SHOMER_THEME_INDEX && prefs.isDarkTheme
            shomerPrefs.followApplied = true
        }
        // The new UI never asks to rename after saving.
        prefs.askToRenameAfterRecordingStopped = false
        if (prefs.settingAudioSource == AudioSource.SYSTEM_AUDIO) {
            prefs.settingAudioSource = AudioSource.DEFAULT
        }
        if (prefs.isFirstRun) prefs.confirmFirstRunExecuted()
        prefs.isAppV2 = true
    }

    override fun onCleared() {
        onStop()
        playbackRequest = null
        player.removePlayerCallback(playerCallback)
        recJobs.forEach { it.cancel() }
        if (recBound) {
            try { app.unbindService(recConnection) } catch (e: Exception) { Timber.e(e) }
            recBound = false
        }
        super.onCleared()
    }

    fun onStart() {
        if (screenStarted) return
        screenStarted = true
        loadRecords()
        refreshTimeLeft()
        diskPoll = viewModelScope.launch {
            while (true) {
                delay(5000)
                if (diskRead?.isActive != true) refreshTimeLeft()
            }
        }
    }

    fun onStop() {
        screenStarted = false
        diskPoll?.cancel()
        diskPoll = null
        diskRead?.cancel()
        diskRead = null
    }

    // ---------------------------------------------------------------- keys

    /** True when left/right are held for seeking (playback screen, no overlay). */
    fun wantsHoldSeek(): Boolean =
        s.overlays.isEmpty() && s.tab == Tab.PLAY && s.isPlaybackActive && !s.selectMode

    fun isRenameOpen(): Boolean = s.topOverlay is Overlay.Rename

    /** Text and cursor of the rename field, or null when it is not open. */
    fun renameValue(): TextFieldValue? = (s.topOverlay as? Overlay.Rename)?.text

    private val _pageSteps = MutableSharedFlow<Int>(extraBufferCapacity = 16)

    /** Up/Down presses on a reading page (-1 / +1); the page scrolls itself a fixed step. */
    val pageSteps: SharedFlow<Int> = _pageSteps

    /**
     * Left/Right pressed (first press only) on a screen where they switch tabs.
     * Returns true when a tab switch happened, so the key's release does nothing more.
     */
    fun onTabStep(step: Int): Boolean {
        if (step == 0 || s.overlays.isNotEmpty() || s.isRecording || s.isPlaybackActive) return false
        val tabs = Tab.entries
        showTab(tabs[wrapTab(s.tab.ordinal, step, tabs.size)])
        return true
    }

    fun onHold(key: Key, heldMs: Long) {
        if (!wantsHoldSeek()) return
        val now = System.currentTimeMillis()
        if (now - lastHoldSeek < HOLD_INTERVAL_MS) return
        lastHoldSeek = now
        val step = when {
            heldMs < 1500 -> 2000L
            heldMs < 3000 -> 5000L
            heldMs < 5000 -> 15000L
            else -> 30000L
        }
        val dir = if (key == Key.LEFT) -1 else 1
        val dur = s.durationMs
        var target = s.positionMs + dir * step
        if (target < 0) target = 0
        if (dur > 0 && target > dur - 500) target = (dur - 500).coerceAtLeast(0)
        s = s.copy(positionMs = target)
        player.seek(target)
    }

    fun onLongOk() {
        if (s.overlays.isNotEmpty()) { onKey(Key.OK); return }
        if (s.tab == Tab.PLAY && s.records.isNotEmpty()) {
            val r = s.records[s.selected]
            toggleChecked(r.id)
        } else onKey(Key.OK)
    }

    fun onKey(key: Key) {
        val top = s.topOverlay
        if (top != null) { onOverlayKey(top, key); return }
        when (s.tab) {
            Tab.RECORD -> onRecordKey(key)
            Tab.PLAY -> onPlayKey(key)
        }
    }

    private fun showTab(tab: Tab) {
        s = s.copy(tab = tab)
        if (s.tab == Tab.PLAY) loadRecords() else refreshTimeLeft()
    }

    private fun onRecordKey(key: Key) {
        val rec = s.isRecording
        when (key) {
            Key.OK -> if (rec) stopRecording() else request?.invoke(UiRequest.NeedRecordPermission)
            Key.SOFT_RIGHT -> if (rec) togglePauseRecording()
            Key.SOFT_LEFT -> openRecordMenu()
            // Left/Right switch tabs on the press (onTabStep); nothing more on release.
            Key.LEFT, Key.RIGHT, Key.UP, Key.DOWN -> Unit
            Key.BACK -> request?.invoke(if (rec) UiRequest.MoveToBack else UiRequest.Finish)
        }
    }

    private fun onPlayKey(key: Key) {
        val list = s.records
        when (key) {
            Key.UP -> if (list.isNotEmpty()) s = s.copy(selected = (s.selected - 1).coerceAtLeast(0))
            Key.DOWN -> if (list.isNotEmpty()) s = s.copy(selected = (s.selected + 1).coerceAtMost(list.size - 1))
            Key.OK -> {
                if (list.isEmpty()) return
                if (s.selectMode) { toggleChecked(list[s.selected].id); return }
                val r = list[s.selected]
                if (r.id == s.playingId) togglePausePlayback() else play(r)
            }
            // Without playback, Left/Right switched tabs on the press (onTabStep).
            Key.LEFT -> if (s.isPlaybackActive && !s.selectMode) {
                val idx = playingIndex()
                if (s.positionMs < RESTART_WINDOW_MS && idx > 0) play(list[idx - 1])
                else { player.seek(0); s = s.copy(positionMs = 0) }
            }
            Key.RIGHT -> if (s.isPlaybackActive && !s.selectMode) {
                val idx = playingIndex()
                if (idx >= 0 && idx < list.size - 1) play(list[idx + 1])
                else showMessage("Last recording")
            }
            Key.SOFT_LEFT -> openPlayMenu()
            Key.SOFT_RIGHT -> when {
                s.undoIds.isNotEmpty() -> undoDelete()
                s.selectMode -> deleteChecked()
                list.isNotEmpty() -> deleteRecords(listOf(list[s.selected].id))
            }
            Key.BACK -> when {
                s.selectMode -> s = s.copy(selectMode = false, checkedIds = emptySet())
                s.isPlaybackActive -> player.stop()
                else -> request?.invoke(UiRequest.Finish)
            }
        }
    }

    private fun onOverlayKey(top: Overlay, key: Key) {
        when (top) {
            is Overlay.Menu -> when (key) {
                Key.UP -> replaceTop(top.copy(selected = (top.selected - 1).coerceAtLeast(0)))
                Key.DOWN -> replaceTop(top.copy(selected = (top.selected + 1).coerceAtMost(top.items.size - 1)))
                Key.OK, Key.RIGHT -> top.items.getOrNull(top.selected)?.action?.invoke()
                Key.BACK, Key.SOFT_RIGHT, Key.LEFT -> popOverlay()
                Key.SOFT_LEFT -> s = s.copy(overlays = emptyList())
            }
            is Overlay.Info -> when (key) {
                Key.UP -> _pageSteps.tryEmit(-1)
                Key.DOWN -> _pageSteps.tryEmit(1)
                else -> popOverlay()
            }
            is Overlay.Rename -> when (key) {
                Key.SOFT_LEFT, Key.OK -> saveRename(top)
                Key.SOFT_RIGHT -> popOverlay()
                Key.BACK -> {
                    val t = top.text.text
                    if (t.isEmpty()) popOverlay()
                    else {
                        val selection = top.text.selection
                        val end = selection.max.coerceIn(0, t.length)
                        val start = selection.min.coerceIn(0, end)
                        val from = when {
                            start < end -> start
                            start > 0 -> t.offsetByCodePoints(start, -1)
                            else -> return
                        }
                        val n = t.removeRange(from, end)
                        replaceTop(top.copy(text = TextFieldValue(n, TextRange(from))))
                    }
                }
                else -> Unit
            }
            is Overlay.Trash -> when (key) {
                Key.UP -> replaceTop(top.copy(selected = (top.selected - 1).coerceAtLeast(0)))
                Key.DOWN -> replaceTop(top.copy(selected = (top.selected + 1).coerceAtMost((top.records.size - 1).coerceAtLeast(0))))
                Key.OK -> top.records.getOrNull(top.selected)?.let { openTrashItemMenu(it) }
                Key.SOFT_LEFT -> openTrashMenu()
                Key.BACK, Key.SOFT_RIGHT -> popOverlay()
                else -> Unit
            }
        }
    }

    fun setRenameText(v: TextFieldValue) {
        val top = s.topOverlay as? Overlay.Rename ?: return
        replaceTop(top.copy(text = v))
    }

    // ---------------------------------------------------------------- overlays

    private fun pushOverlay(o: Overlay) { s = s.copy(overlays = s.overlays + o) }
    private fun popOverlay() { s = s.copy(overlays = s.overlays.dropLast(1)) }
    private fun closeOverlays() { s = s.copy(overlays = emptyList()) }
    private fun replaceTop(o: Overlay) { s = s.copy(overlays = s.overlays.dropLast(1) + o) }

    /** Rebuilds the open menu (after a setting changed) keeping the highlight. */
    private fun refreshTopMenu(builder: () -> Overlay.Menu) {
        val top = s.topOverlay as? Overlay.Menu ?: return
        val fresh = builder()
        replaceTop(fresh.copy(selected = top.selected.coerceAtMost(fresh.items.size - 1)))
    }

    /** [dark] null = keep the light or dark that is set now. */
    private class ThemeChoice(val label: String, val index: Int, val follow: Boolean, val dark: Boolean?) {
        fun on(st: ShomerState) = index == st.themeIndex && follow == st.followSystem &&
            (follow || dark == null || dark == st.dark)
    }

    private fun themeChoices(): List<ThemeChoice> = listOf(
        ThemeChoice("Follow system", SHOMER_THEME_INDEX, true, null),
        ThemeChoice("Shomer Light", SHOMER_THEME_INDEX, false, false),
        ThemeChoice("Shomer Dark", SHOMER_THEME_INDEX, false, true),
    ) + THEME_COLOURS.mapIndexedNotNull { i, t ->
        if (i == SHOMER_THEME_INDEX) null else ThemeChoice(t.name, i, false, null)
    }

    private fun setTheme(t: ThemeChoice) {
        shomerPrefs.themeIndex = t.index
        shomerPrefs.followSystem = t.follow
        t.dark?.let { prefs.isDarkTheme = it }
        s = s.copy(themeIndex = t.index, followSystem = t.follow, dark = prefs.isDarkTheme)
    }

    private fun choice(
        title: String,
        options: List<Pair<String, Boolean>>,
        onPick: (Int) -> Unit,
    ) {
        val items = options.mapIndexed { i, (label, on) ->
            MenuItem(label, checked = on) {
                onPick(i)
                popOverlay()
                refreshParentMenus()
            }
        }
        val sel = options.indexOfFirst { it.second }.coerceAtLeast(0)
        pushOverlay(Overlay.Menu(title, items, sel))
    }

    /** Menus show current values; rebuild the one that is open underneath. */
    private var menuBuilders = mutableMapOf<String, () -> Overlay.Menu>()

    private fun refreshParentMenus() {
        val top = s.topOverlay as? Overlay.Menu ?: return
        val b = menuBuilders[top.title] ?: return
        refreshTopMenu(b)
    }

    private fun openMenu(title: String, builder: () -> Overlay.Menu) {
        menuBuilders[title] = builder
        pushOverlay(builder())
    }

    // ---------------------------------------------------------------- record

    private fun stopRecording() {
        recService?.stopRecording()
    }

    private fun togglePauseRecording() {
        val svc = recService ?: return
        if (s.recordingPaused) svc.resumeRecording() else svc.pauseRecording()
    }

    /** Called by the activity once RECORD_AUDIO is granted. */
    fun startRecording() {
        if (s.isRecording) return
        if (s.isPlaybackActive) player.stop()
        refreshFormat()
        if (requestAudioService("Couldn't start recording") {
                AudioRecordingService.startServiceForeground(app)
            }
        ) {
            s = s.copy(lastSaved = null)
        }
    }

    private fun onRecordingEvent(ev: AudioRecordingServiceEvent?) {
        when (ev) {
            is AudioRecordingServiceEvent.RecordingStopped -> {
                s = s.copy(lastSaved = ev.recordName)
                loadRecords(selectId = ev.recordId)
                refreshTimeLeft()
                showMessage("Saved")
            }
            is AudioRecordingServiceEvent.ShowErrorSnack -> showMessage(ev.message)
            is AudioRecordingServiceEvent.ShowInfoSnack -> showMessage(ev.message)
            else -> Unit
        }
    }

    private fun levelOf(amp: Int): Float {
        if (amp <= 0) return 0f
        val db = 20 * log10(amp / 32767f)
        return ((db + 60f) / 60f).coerceIn(0f, 1f)
    }

    private fun bytesPerSecond(): Long {
        val fmt = prefs.settingRecordingFormat
        val rate = prefs.settingSampleRate.value
        val ch = prefs.settingChannelCount.value
        return when (fmt) {
            RecordingFormat.M4a -> (prefs.settingBitrate.value / 8L).coerceAtLeast(1)
            RecordingFormat.Wav -> rate.toLong() * ch * 2
            RecordingFormat.ThreeGp -> if (rate <= 8000) 1525L else 3000L
        }
    }

    private fun refreshTimeLeft() {
        if (!screenStarted) return
        diskRead?.cancel()
        diskRead = viewModelScope.launch {
            val space = withContext(io) { files.getAvailableSpace() }
            s = s.copy(timeLeftSec = if (space > 0) space / bytesPerSecond() else -1)
        }
    }

    private fun refreshFormat() {
        val fmt = prefs.settingRecordingFormat
        val parts = mutableListOf(fmt.value.uppercase(Locale.ROOT), khz(prefs.settingSampleRate))
        if (fmt.config.hasBitrate) parts += "${prefs.settingBitrate.value / 1000} kbps"
        parts += if (prefs.settingChannelCount == ChannelCount.Mono) "Mono" else "Stereo"
        s = s.copy(formatLine = parts.joinToString(" · "))
        refreshTimeLeft()
    }

    private fun khz(sr: SampleRate): String {
        val k = sr.value / 1000f
        return if (k == k.toInt().toFloat()) "${k.toInt()} kHz" else String.format(Locale.ROOT, "%.2f kHz", k).replace("0 kHz", " kHz").replace("  ", " ")
    }

    /** Keeps sample rate, bitrate and channels valid for the chosen format. */
    private fun fixSettingsForFormat() {
        val cfg = prefs.settingRecordingFormat.config
        if (!cfg.isSampleRateSupported(prefs.settingSampleRate)) {
            prefs.settingSampleRate = cfg.supportedSampleRates.minBy { abs(it.value - prefs.settingSampleRate.value) }
        }
        if (cfg.hasBitrate && !cfg.isBitRateSupported(prefs.settingBitrate)) {
            prefs.settingBitrate = cfg.supportedBitRates.minBy { abs(it.value - prefs.settingBitrate.value) }
        }
        if (!cfg.isChannelCountSupported(prefs.settingChannelCount)) {
            prefs.settingChannelCount = cfg.supportedChannelCounts.first()
        }
    }

    private data class Preset(
        val name: String, val fmt: RecordingFormat, val sr: SampleRate, val br: BitRate?, val ch: ChannelCount,
    )

    private val presets = listOf(
        Preset("Voice (small files)", RecordingFormat.M4a, SampleRate.SR16000, BitRate.BR48, ChannelCount.Mono),
        Preset("Standard", RecordingFormat.M4a, SampleRate.SR44100, BitRate.BR128, ChannelCount.Mono),
        Preset("High", RecordingFormat.M4a, SampleRate.SR48000, BitRate.BR192, ChannelCount.Stereo),
        Preset("Lossless WAV", RecordingFormat.Wav, SampleRate.SR44100, null, ChannelCount.Mono),
    )

    private fun presetMatches(p: Preset): Boolean =
        prefs.settingRecordingFormat == p.fmt && prefs.settingSampleRate == p.sr &&
            prefs.settingChannelCount == p.ch && (p.br == null || prefs.settingBitrate == p.br)

    private fun applyPreset(p: Preset) {
        prefs.settingRecordingFormat = p.fmt
        prefs.settingSampleRate = p.sr
        p.br?.let { prefs.settingBitrate = it }
        prefs.settingChannelCount = p.ch
        fixSettingsForFormat()
        refreshFormat()
    }

    private fun settingsMenu(): Overlay.Menu {
        val fmt = prefs.settingRecordingFormat
        val items = mutableListOf<MenuItem>()
        items += MenuItem("Quality", presets.firstOrNull { presetMatches(it) }?.name ?: "Custom", opensSub = true) {
            choice("Quality", presets.map { it.name to presetMatches(it) }) { applyPreset(presets[it]) }
        }
        items += MenuItem("Format", fmt.value.uppercase(Locale.ROOT), opensSub = true) {
            val all = RecordingFormat.entries
            choice("Format", all.map { it.value.uppercase(Locale.ROOT) to (it == prefs.settingRecordingFormat) }) {
                prefs.settingRecordingFormat = all[it]
                fixSettingsForFormat()
                refreshFormat()
            }
        }
        items += MenuItem("Sample rate", khz(prefs.settingSampleRate), opensSub = true) {
            val opts = prefs.settingRecordingFormat.config.supportedSampleRates
            choice("Sample rate", opts.map { khz(it) to (it == prefs.settingSampleRate) }) {
                prefs.settingSampleRate = opts[it]
                refreshFormat()
            }
        }
        if (fmt.config.hasBitrate) {
            items += MenuItem("Bitrate", "${prefs.settingBitrate.value / 1000} kbps", opensSub = true) {
                val opts = prefs.settingRecordingFormat.config.supportedBitRates
                choice("Bitrate", opts.map { "${it.value / 1000} kbps" to (it == prefs.settingBitrate) }) {
                    prefs.settingBitrate = opts[it]
                    refreshFormat()
                }
            }
        }
        items += MenuItem("Channels", if (prefs.settingChannelCount == ChannelCount.Mono) "Mono" else "Stereo", opensSub = true) {
            val opts = prefs.settingRecordingFormat.config.supportedChannelCounts
            choice("Channels", opts.map { (if (it == ChannelCount.Mono) "Mono" else "Stereo") to (it == prefs.settingChannelCount) }) {
                prefs.settingChannelCount = opts[it]
                refreshFormat()
            }
        }
        val sources = AudioSource.entries.filter { it != AudioSource.SYSTEM_AUDIO }
        items += MenuItem("Mic source", sourceName(prefs.settingAudioSource), opensSub = true) {
            choice("Mic source", sources.map { sourceName(it) to (it == prefs.settingAudioSource) }) {
                prefs.settingAudioSource = sources[it]
            }
        }
        val names = NameFormat.entries.filter { it != NameFormat.Custom }
        items += MenuItem("File names", nameFormatLabel(prefs.settingNamingFormat), opensSub = true) {
            choice("File names", names.map { nameFormatLabel(it) to (it == prefs.settingNamingFormat) }) {
                prefs.settingNamingFormat = names[it]
            }
        }
        val themes = themeChoices()
        items += MenuItem("Theme", themes.firstOrNull { it.on(s) }?.label, opensSub = true) {
            choice("Theme", themes.map { it.label to it.on(s) }) { setTheme(themes[it]) }
        }
        // The Shomer looks are light or dark by themselves; the other colours have both.
        if (s.themeIndex != SHOMER_THEME_INDEX) {
            items += MenuItem("Dark mode", if (s.dark) "On" else "Off", opensSub = true) {
                choice("Dark mode", listOf("On" to s.dark, "Off" to !s.dark)) {
                    prefs.isDarkTheme = it == 0
                    s = s.copy(dark = it == 0)
                }
            }
        }
        items += MenuItem("Keep screen on", if (prefs.isKeepScreenOn) "On" else "Off", opensSub = true) {
            choice("Keep screen on", listOf("On" to prefs.isKeepScreenOn, "Off" to !prefs.isKeepScreenOn)) {
                prefs.isKeepScreenOn = it == 0
                s = s.copy() // triggers the activity to re-read the flag
                keepScreenOnChanged?.invoke(prefs.isKeepScreenOn)
            }
        }
        items += MenuItem("Save folder", saveFolderName(), opensSub = true) { openSaveFolderMenu() }
        items += MenuItem("Trash", opensSub = true) { openTrash() }
        items += MenuItem("About", opensSub = true) { openAbout() }
        return Overlay.Menu("Settings", items)
    }

    private fun saveFolderName(): String {
        val uri = prefs.publicRecordingDirUri ?: return "App storage"
        return getTreeDisplayName(app, uri) ?: "Chosen folder"
    }

    private fun openSaveFolderMenu() {
        openMenu("Save folder") { saveFolderMenu() }
    }

    private fun saveFolderMenu(): Overlay.Menu {
        val custom = prefs.publicRecordingDirUri != null
        val items = mutableListOf<MenuItem>()
        items += MenuItem("Choose a folder…", if (custom) saveFolderName() else null, checked = custom) {
            if (s.isRecording) showMessage("Stop recording first") else request?.invoke(UiRequest.PickFolder)
        }
        items += MenuItem("App storage", checked = !custom) {
            if (s.isRecording) {
                showMessage("Stop recording first")
            } else {
                prefs.publicRecordingDirUri = null
                popOverlay()
                refreshParentMenus()
                showMessage("Saving to app storage")
            }
        }
        return Overlay.Menu("Save folder", items)
    }

    /** Called by the activity with the folder the person picked in the system picker. */
    fun setSaveFolder(uri: Uri) {
        try {
            app.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            Timber.e(e, "takePersistableUriPermission failed")
            showMessage("Can't save to that folder")
            return
        }
        prefs.publicRecordingDirUri = uri.toString()
        if ((s.topOverlay as? Overlay.Menu)?.title == "Save folder") {
            popOverlay()
            refreshParentMenus()
        }
        showMessage("Saving to " + saveFolderName())
    }

    var keepScreenOnChanged: ((Boolean) -> Unit)? = null
    fun keepScreenOn(): Boolean = prefs.isKeepScreenOn

    private fun sourceName(a: AudioSource): String = when (a) {
        AudioSource.DEFAULT -> "Default"
        AudioSource.MIC -> "Microphone"
        AudioSource.VOICE_COMMUNICATION -> "Voice (noise reduced)"
        AudioSource.UNPROCESSED -> "Unprocessed"
        AudioSource.SYSTEM_AUDIO -> "System audio"
    }

    private fun nameFormatLabel(n: NameFormat): String {
        val now = System.currentTimeMillis()
        return when (n) {
            NameFormat.Record -> "Record-1, Record-2…"
            NameFormat.Timestamp -> "Timestamp ($now)"
            NameFormat.Date -> "Date (" + FileUtil.generateRecordNameDateVariant() + ")"
            NameFormat.DateUs -> "US date (" + FileUtil.generateRecordNameDateUS() + ")"
            NameFormat.DateIso8601 -> "Date and time (" + FileUtil.generateRecordNameDateISO8601() + ")"
            NameFormat.DateLong -> "Long date"
            NameFormat.Custom -> "Custom"
        }
    }

    private fun openRecordMenu() {
        openMenu("Menu") { recordMenu() }
    }

    private fun recordMenu(): Overlay.Menu {
        val items = mutableListOf<MenuItem>()
        if (s.isRecording) {
            items += MenuItem("Stop and save") { closeOverlays(); stopRecording() }
            items += MenuItem(if (s.recordingPaused) "Resume" else "Pause") { closeOverlays(); togglePauseRecording() }
        } else {
            items += MenuItem("Start recording") { closeOverlays(); request?.invoke(UiRequest.NeedRecordPermission) }
            items += MenuItem("Recordings", opensSub = true) { closeOverlays(); s = s.copy(tab = Tab.PLAY); loadRecords() }
        }
        items += settingsMenu().items
        return Overlay.Menu("Menu", items)
    }

    // ---------------------------------------------------------------- play

    private var playbackRequest: Any? = null

    private fun playingIndex(): Int = s.records.indexOfFirst { it.id == s.playingId }

    private fun play(r: Record) {
        if (s.isRecording) { showMessage("Stop recording first"); return }
        if (s.isPlaybackActive) player.stop()
        player.setPlaybackSpeed(s.speed.value)
        val token = Any()
        playbackRequest = token
        val refusal = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (resultCode != AudioPlaybackService.RESULT_PLAYBACK_REFUSED || playbackRequest !== token) return
                playbackRequest = null
                if (s.playingId == r.id) s = s.copy(playingId = -1, isPaused = false, positionMs = 0)
                showMessage("Can't play this recording")
            }
        }
        if (!requestAudioService("Couldn't start playback") {
                AudioPlaybackService.startServiceForeground(app, r.name, r.path, r.durationMills, refusal)
            }
        ) {
            if (playbackRequest === token) playbackRequest = null
            return
        }
        prefs.activeRecordId = r.id
        val idx = s.records.indexOfFirst { it.id == r.id }
        s = s.copy(
            playingId = r.id, isPaused = false, positionMs = 0, durationMs = r.durationMills,
            selected = if (idx >= 0) idx else s.selected,
        )
    }

    private fun requestAudioService(errorMessage: String, request: () -> Unit): Boolean {
        try {
            request()
            return true
        } catch (e: IllegalStateException) {
            Timber.e(e)
        } catch (e: SecurityException) {
            Timber.e(e)
        }
        showMessage(errorMessage)
        return false
    }

    private fun togglePausePlayback() {
        if (player.isPlaying()) player.pause() else if (player.isPaused()) player.unpause()
    }

    fun loadRecords(selectId: Long = -1) {
        val generation = ++recordsLoadGeneration
        val sortOrder = prefs.recordsSortOrder
        viewModelScope.launch {
            val list = withContext(io) {
                try { records.getRecordsWithoutWaveform(1, LIST_PAGE_SIZE, sortOrder) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { Timber.e(e); null }
            }
            if (generation != recordsLoadGeneration) return@launch
            if (list == null) {
                showMessage("Couldn't load recordings")
                return@launch
            }
            val keepId = if (selectId >= 0) selectId else s.records.getOrNull(s.selected)?.id ?: -1
            var sel = list.indexOfFirst { it.id == keepId }
            if (sel < 0) sel = s.selected.coerceAtMost((list.size - 1).coerceAtLeast(0))
            val ids = list.map { it.id }.toSet()
            s = s.copy(records = list, selected = sel.coerceAtLeast(0), checkedIds = s.checkedIds.intersect(ids))
            if (s.playingId >= 0) {
                list.firstOrNull { it.id == s.playingId }?.let { s = s.copy(durationMs = it.durationMills) }
            }
        }
    }

    private fun toggleChecked(id: Long) {
        val set = s.checkedIds.toMutableSet()
        if (!set.add(id)) set.remove(id)
        s = s.copy(checkedIds = set, selectMode = set.isNotEmpty())
    }

    private fun deleteChecked() {
        if (s.checkedIds.isEmpty()) return
        deleteRecords(s.checkedIds.toList())
        s = s.copy(selectMode = false, checkedIds = emptySet())
    }

    private fun deleteRecords(ids: List<Long>) {
        if (ids.isEmpty() || trashJob?.isActive == true) return
        if (ids.contains(s.playingId)) player.stop()
        trashJob = viewModelScope.launch {
            val moved = withContext(io) {
                moveSelectedToTrash(ids, records::moveRecordsToRecycle) {
                    records.getMovedToRecycleRecords().map { it.id }
                }
            }
            loadRecords()
            if (moved.isEmpty()) {
                showMessage("Couldn't move recordings to Trash. Check Trash before trying again.")
                return@launch
            }
            if (prefs.activeRecordId in moved) prefs.activeRecordId = -1
            s = s.copy(undoIds = moved)
            showMessage(when {
                moved.size < ids.distinct().size -> "Moved ${moved.size} of ${ids.distinct().size} to Trash"
                moved.size == 1 -> "Moved to Trash"
                else -> "${moved.size} moved to Trash"
            })
            undoJob?.cancel()
            undoJob = viewModelScope.launch {
                delay(5000)
                s = s.copy(undoIds = emptyList())
            }
        }
    }

    private fun undoDelete() {
        val ids = s.undoIds
        if (ids.isEmpty() || trashJob?.isActive == true) return
        undoJob?.cancel()
        s = s.copy(undoIds = emptyList())
        trashJob = viewModelScope.launch {
            val restored = withContext(io) { restoreSelectedFromTrash(ids, records::restoreRecordFromRecycle) }
            loadRecords(selectId = restored.firstOrNull() ?: -1)
            showMessage(when {
                restored.isEmpty() -> "Couldn't undo. Check Trash."
                restored.size < ids.size -> "Restored ${restored.size} of ${ids.size}. Check Trash for the rest."
                else -> "Restored"
            })
        }
    }

    private fun selectedRecord(): Record? = s.records.getOrNull(s.selected)

    private fun openRename(r: Record) {
        pushOverlay(Overlay.Rename(r.id, TextFieldValue(r.name, TextRange(r.name.length))))
    }

    private fun saveRename(o: Overlay.Rename) {
        val name = FileUtil.removeUnallowedSignsFromName(o.text.text.trim())
        if (name.isEmpty()) { showMessage("Name is empty"); return }
        popOverlay()
        viewModelScope.launch {
            val got: String? = withContext(io) {
                val r = records.getRecord(o.recordId)
                if (r == null) null else try { records.renameRecord(r, name) } catch (e: Exception) { Timber.e(e); null }
            }
            loadRecords(selectId = o.recordId)
            showMessage(
                when {
                    got == null -> "Couldn't rename"
                    got != name -> "Renamed to $got"
                    else -> "Renamed"
                },
            )
        }
    }

    private fun share(rs: List<Record>) {
        if (rs.isEmpty()) return
        try {
            if (rs.size == 1) {
                val r = rs[0]
                AndroidUtils.shareAudioFile(app.newTaskContext(), r.path, r.name, r.format)
            } else {
                AndroidUtils.shareAudioFiles(app.newTaskContext(), rs.map { it.path })
            }
        } catch (e: Exception) {
            Timber.e(e)
            showMessage("Can't share")
        }
    }

    /** Sharing needs an activity context; the activity sets it. */
    var activityContext: (() -> Context?)? = null
    private fun Context.newTaskContext(): Context = activityContext?.invoke() ?: this

    private fun info(r: Record) {
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val lines = mutableListOf(
            "Name: ${r.name}",
            "Length: ${formatTime(r.durationMills)}",
            "Created: ${df.format(Date(r.created))}",
            "Format: ${r.format.uppercase(Locale.ROOT)}",
            "Size: ${formatSize(r.size)}",
            "Sample rate: ${r.sampleRate} Hz",
            "Channels: ${if (r.channelCount == 1) "Mono" else "Stereo"}",
        )
        if (r.bitrate > 0) lines += "Bitrate: ${r.bitrate / 1000} kbps"
        lines += "File: ${r.path}"
        pushOverlay(Overlay.Info("Info", lines))
    }

    private fun sortLabel(o: SortOrder): String = when (o) {
        SortOrder.DateAsc -> "Oldest first"
        SortOrder.DateDesc -> "Newest first"
        SortOrder.NameAsc -> "Name A–Z"
        SortOrder.NameDesc -> "Name Z–A"
        SortOrder.DurationShortest -> "Shortest first"
        SortOrder.DurationLongest -> "Longest first"
    }

    private fun speedLabel(p: PlaybackSpeed): String = "${p.value}x".replace(".0x", "x")

    private fun openPlayMenu() {
        openMenu("Recordings") { playMenu() }
    }

    private fun playMenu(): Overlay.Menu {
        val items = mutableListOf<MenuItem>()
        val r = selectedRecord()
        val checked = s.records.filter { it.id in s.checkedIds }
        if (s.isPlaybackActive) {
            items += MenuItem(if (s.isPaused) "Continue" else "Pause") { closeOverlays(); togglePausePlayback() }
            items += MenuItem("Stop") { closeOverlays(); player.stop() }
        } else if (r != null) {
            items += MenuItem("Play") { closeOverlays(); play(r) }
        }
        if (s.selectMode) {
            items += MenuItem("Share selected (${checked.size})") { closeOverlays(); share(checked) }
            items += MenuItem("Delete selected (${checked.size})") { closeOverlays(); deleteChecked() }
            items += MenuItem("Select all") {
                s = s.copy(checkedIds = s.records.map { it.id }.toSet(), selectMode = true); closeOverlays()
            }
            items += MenuItem("Clear selection") { s = s.copy(checkedIds = emptySet(), selectMode = false); closeOverlays() }
        }
        if (r != null) {
            items += MenuItem("Rename", opensSub = true) { closeOverlays(); openRename(r) }
            items += MenuItem("Delete") { closeOverlays(); deleteRecords(listOf(r.id)) }
            items += MenuItem("Share") { closeOverlays(); share(listOf(r)) }
            items += MenuItem("Info", opensSub = true) { closeOverlays(); info(r) }
            if (!s.selectMode) {
                items += MenuItem("Select") { closeOverlays(); toggleChecked(r.id) }
                items += MenuItem("Select all") {
                    s = s.copy(checkedIds = s.records.map { it.id }.toSet(), selectMode = true); closeOverlays()
                }
            }
        }
        items += MenuItem("Speed", speedLabel(s.speed), opensSub = true) {
            val all = PlaybackSpeed.entries
            choice("Speed", all.map { speedLabel(it) to (it == s.speed) }) {
                s = s.copy(speed = all[it])
                shomerPrefs.playbackSpeedIndex = it
                player.setPlaybackSpeed(all[it].value)
            }
        }
        items += MenuItem("Sort", sortLabel(prefs.recordsSortOrder), opensSub = true) {
            val all = SortOrder.entries
            choice("Sort", all.map { sortLabel(it) to (it == prefs.recordsSortOrder) }) {
                prefs.recordsSortOrder = all[it]
                loadRecords()
            }
        }
        items += MenuItem("Trash", opensSub = true) { openTrash() }
        items += MenuItem("Settings", opensSub = true) { openMenu("Settings") { settingsMenu() } }
        items += MenuItem("About", opensSub = true) { openAbout() }
        return Overlay.Menu("Recordings", items)
    }

    // ---------------------------------------------------------------- trash

    private var trashOpenGeneration = 0L

    private fun openTrash() {
        val owner = s.topOverlay ?: return
        val generation = ++trashOpenGeneration
        viewModelScope.launch {
            val list = withContext(io) {
                try {
                    records.getMovedToRecycleRecords()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    null
                }
            }
            if (generation != trashOpenGeneration || s.topOverlay !== owner) return@launch
            if (list == null) {
                showMessage("Couldn't load Trash")
                return@launch
            }
            pushOverlay(Overlay.Trash(list))
        }
    }

    private var trashReloadGeneration = 0L

    private fun reloadTrash(session: Any) {
        if (s.overlays.none { it is Overlay.Trash && it.session === session }) return
        val generation = ++trashReloadGeneration
        viewModelScope.launch {
            val list = withContext(io) {
                try {
                    records.getMovedToRecycleRecords()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    null
                }
            }
            if (generation != trashReloadGeneration) return@launch
            val index = s.overlays.indexOfLast { it is Overlay.Trash && it.session === session }
            if (index < 0) return@launch
            val current = s.overlays[index] as Overlay.Trash
            if (list == null) {
                showMessage("Couldn't refresh Trash")
                return@launch
            }
            val currentId = current.records.getOrNull(current.selected)?.id
            val selected = list.indexOfFirst { it.id == currentId }
                .takeIf { it >= 0 } ?: current.selected.coerceIn(0, (list.size - 1).coerceAtLeast(0))
            val overlays = s.overlays.toMutableList()
            overlays[index] = current.copy(records = list, selected = selected)
            s = s.copy(overlays = overlays)
        }
    }

    private fun openTrashItemMenu(r: Record) {
        val session = (s.topOverlay as? Overlay.Trash)?.session ?: return
        pushOverlay(
            Overlay.Menu(
                r.name,
                listOf(
                    MenuItem("Restore") {
                        popOverlay()
                        viewModelScope.launch {
                            val restored = withContext(io) {
                                attemptTrashChange { records.restoreRecordFromRecycle(r.id) } == true
                            }
                            reloadTrash(session)
                            loadRecords()
                            showMessage(if (restored) "Restored" else "Couldn't restore recording.")
                        }
                    },
                    MenuItem("Delete forever", opensSub = true) {
                        confirm("Delete \"${r.name}\" forever?") {
                            viewModelScope.launch {
                                val deleted = withContext(io) {
                                    attemptTrashChange { records.deleteRecordAndFileForever(r.id) } == true
                                }
                                reloadTrash(session)
                                showMessage(if (deleted) "Deleted" else "Couldn't delete recording.")
                            }
                        }
                    },
                ),
            ),
        )
    }

    private fun openTrashMenu() {
        val top = s.topOverlay as? Overlay.Trash ?: return
        val session = top.session
        pushOverlay(
            Overlay.Menu(
                "Trash",
                listOf(
                    MenuItem("Empty trash (${top.records.size})", opensSub = true) {
                        confirm("Delete everything in Trash forever?") {
                            viewModelScope.launch {
                                val cleared = withContext(io) {
                                    attemptTrashChange { records.clearRecycle() } == true
                                }
                                reloadTrash(session)
                                showMessage(if (cleared) "Trash emptied" else "Couldn't fully empty Trash.")
                            }
                        }
                    },
                ),
            ),
        )
    }

    /** A yes/no list; on Yes both the question and the menu that opened it close. */
    private fun confirm(question: String, onYes: () -> Unit) {
        pushOverlay(
            Overlay.Menu(
                question,
                listOf(
                    MenuItem("No") { popOverlay() },
                    MenuItem("Yes") { popOverlay(); popOverlay(); onYes() },
                ),
            ),
        )
    }

    private fun openAbout() {
        pushOverlay(
            Overlay.Info(
                "About",
                listOf(
                    "Recorder ${BuildConfig.VERSION_NAME}",
                    "A keypad recorder for flip phones.",
                    "Built on Audio Recorder by Dmytro Ponomarenko (Dimowner).",
                    "github.com/Dimowner/AudioRecorder",
                    "Licensed under the Apache License 2.0.",
                    "",
                    "OK: record / stop. Right key: pause.",
                    "Left/right: switch tabs.",
                    "Play: OK plays/pauses, left/right skip,",
                    "hold to seek, Back stops.",
                    "Long OK: select. Right key: delete.",
                ),
            ),
        )
    }

    // ---------------------------------------------------------------- misc

    fun showMessage(text: String) {
        messageJob?.cancel()
        s = s.copy(message = text)
        messageJob = viewModelScope.launch {
            delay(3000)
            s = s.copy(message = null)
        }
    }
}

fun formatTime(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    val h = t / 3600
    val m = (t % 3600) / 60
    val sec = t % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
    else String.format(Locale.ROOT, "%d:%02d", m, sec)
}

fun formatSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000f)
    bytes >= 1000 -> "${bytes / 1000} KB"
    else -> "$bytes B"
}

fun formatTimeLeft(sec: Long): String {
    if (sec < 0) return "–"
    val h = sec / 3600
    val m = (sec % 3600) / 60
    return if (h > 0) "${h} h ${m} min" else "$m min"
}
