/*
 * Copyright 2026 Dmytro Ponomarenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dimowner.audiorecorder.v2.audio

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import android.content.res.Resources
import com.dimowner.audiorecorder.ARApplication
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.AppConstantsV2
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.app.DecodeService
import com.dimowner.audiorecorder.audio.AudioDecoder
import com.dimowner.audiorecorder.audio.player.PlayerContractNew
import com.dimowner.audiorecorder.exception.AlreadyRecordingException
import com.dimowner.audiorecorder.exception.AppException
import com.dimowner.audiorecorder.exception.CantCreateFileException
import com.dimowner.audiorecorder.exception.ErrorParser
import com.dimowner.audiorecorder.exception.RecordingStopFailedException
import com.dimowner.audiorecorder.util.TimeUtils
import com.dimowner.audiorecorder.v2.analytics.ANALYTICS_VALUE_NONE
import com.dimowner.audiorecorder.v2.analytics.ANALYTICS_VALUE_UNKNOWN_NUMBER
import com.dimowner.audiorecorder.v2.analytics.AnalyticsTracker
import com.dimowner.audiorecorder.v2.analytics.RecordingStartFailure
import com.dimowner.audiorecorder.v2.analytics.RecordingStartFailureReason
import com.dimowner.audiorecorder.v2.DefaultValues
import com.dimowner.audiorecorder.v2.app.getNewRecordName
import com.dimowner.audiorecorder.v2.data.FileDataSource
import com.dimowner.audiorecorder.v2.data.PrefsV2
import com.dimowner.audiorecorder.v2.data.RecordsDataSource
import com.dimowner.audiorecorder.v2.data.extensions.isContentUri
import com.dimowner.audiorecorder.v2.data.model.AudioSource
import com.dimowner.audiorecorder.v2.data.model.Record
import com.dimowner.audiorecorder.v2.data.model.RecordTarget
import com.dimowner.audiorecorder.v2.data.model.RecordingFormat
import com.dimowner.audiorecorder.v2.data.model.convertToRecordingFormat
import com.dimowner.audiorecorder.v2.data.model.isSystemAudioCaptureSupported
import com.dimowner.audiorecorder.v2.di.qualifiers.IoDispatcher
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.LinkedList
import javax.inject.Inject

/** Scaling factor applied to raw amplitude samples to visually amplify the recorded waveform. */
private const val WAVEFORM_AMPLITUDE_SCALE = 1.2f

@AndroidEntryPoint
class AudioRecordingService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 1002
        private const val CHANNEL_ID = "audio_recording_channel"
        private const val NOTIFICATION_UPDATE_INTERVAL = 5000L // 5 seconds

        private const val ACTION_START_RECORDING = "com.dimowner.audiorecorder.ACTION_START_RECORDING"
        private const val ACTION_PAUSE_RESUME_RECORDING = "com.dimowner.audiorecorder.ACTION_PAUSE_RESUME_RECORDING"
        private const val ACTION_STOP_RECORDING = "com.dimowner.audiorecorder.ACTION_STOP_RECORDING"

        private const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        /**
         * Starts a recording.
         *
         * [projectionData] is the payload of the screen-capture consent dialog, and is required
         * only when the selected audio source is [AudioSource.SYSTEM_AUDIO]; pass `null` for
         * microphone recording. It has to be obtained by an Activity and handed over here,
         * because a service cannot show the consent dialog itself.
         */
        @JvmOverloads
        fun startServiceForeground(
            context: Context,
            projectionResultCode: Int = Activity.RESULT_CANCELED,
            projectionData: Intent? = null,
        ) {
            val intent = Intent(context, AudioRecordingService::class.java).apply {
                action = ACTION_START_RECORDING
                if (projectionData != null) {
                    putExtra(EXTRA_PROJECTION_RESULT_CODE, projectionResultCode)
                    putExtra(EXTRA_PROJECTION_DATA, projectionData)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val binder = ServiceBinder()

    private lateinit var audioRecorder: RecorderV2

    @Inject
    lateinit var audioRecorderDelegate: AudioRecorderDelegate

    @Inject
    lateinit var recordsDataSource: RecordsDataSource

    @Inject
    lateinit var fileDataSource: FileDataSource

    @Inject
    lateinit var prefs: PrefsV2

    @Inject
    lateinit var analyticsTracker: AnalyticsTracker

    /**
     * The playback player, the same singleton instance [AudioPlaybackService] drives, so that
     * stopping it here also tears that service and its notification down.
     */
    @Inject
    lateinit var audioPlayer: PlayerContractNew.Player

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    private val serviceJob = SupervisorJob()
    private val serviceScope by lazy { CoroutineScope(ioDispatcher + serviceJob) }

    private val notificationHandler = Handler(Looper.getMainLooper())

    /** Delivers [MediaProjection.Callback] invocations; separate only to keep the names honest. */
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notificationManager: NotificationManager? = null

    private val _recordingState = MutableStateFlow(RecordingServiceState())
    val recordingState: StateFlow<RecordingServiceState> = _recordingState.asStateFlow()

    private val _event = MutableSharedFlow<AudioRecordingServiceEvent?>()
    val event: SharedFlow<AudioRecordingServiceEvent?> = _event

    /**
     * The number of recording amplitude samples that fit in half the waveform view width.
     * Calculated from screen width so the buffer adapts to different screen sizes.
     */
    private val recordingAmplitudeBufferSize: Int = calculateRecordingAmplitudeBufferSize()

    /**
     * Fixed-size sliding-window buffer of recording amplitudes, pre-filled with zeros.
     * When a new amplitude arrives it is appended at the end and the oldest value is removed
     * from the front, creating a moving-waveform effect.
     */
    private val recordingAmplitudes = LinkedList<Int>()

    /**
     * Whether a bound UI draws the live waveform. The key-only Shomer screen turns this off so
     * the sliding window is not copied into a new array on every progress tick.
     */
    @Volatile
    var liveWaveformEnabled: Boolean = true

    /** Total number of amplitude samples received during the current recording session. */
    private var totalRecordingSampleCount: Int = 0

    /**
     * Full-session amplitude accumulator. Stays memory-bounded via progressive pair-averaging
     * halving. Used to persist an initial waveform on the [Record] immediately after recording
     * stops, before [DecodeService] replaces it with the fully decoded version.
     *
     * Initialised lazily so [ARApplication.longWaveformSampleCount] is resolved after
     * [Application.onCreate] has run.
     */
    private val recordingFullDataBuffer: RecordingWaveformBuffer by lazy {
        RecordingWaveformBuffer(ARApplication.longWaveformSampleCount)
    }

    /**
     * The projection backing an in-progress system-audio recording, plus the callback registered
     * on it. Both are null for microphone recordings.
     *
     * A projection is single-use from Android 14, so it is created per start command and released
     * on stop; [MediaProjection.Callback] registration is mandatory there too, and it is what
     * tells us the user revoked the capture from the system UI.
     */
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionCallback: MediaProjection.Callback? = null

    /** Job for the current recorder-events subscription; cancelled before re-subscribing. */
    private var subscriptionJob: Job? = null

    /**
     * True between the moment the recorder is asked to start and the moment it reports the first
     * recorded data back. It is what tells a start failure apart from an error raised later on,
     * during a recording that is already running - only the former is reported to analytics.
     *
     * Written from the service scope and read from the recorder-events collector, hence volatile.
     */
    @Volatile
    private var isStartingRecording: Boolean = false

    /** Capture source of the current start attempt, reported alongside a start failure. */
    @Volatile
    private var startingAudioSource: String = ANALYTICS_VALUE_NONE

    /**
     * Path or content:// Uri of the record currently being written; used to check available
     * space at the actual recording location (which may be a user-selected public directory).
     */
    @Volatile private var currentRecordPathOrUri: String? = null

    /**
     * Timestamp (in ms) of the last available-space check.
     * Space is checked at most once every [AppConstants.MIN_REMAIN_RECORDING_TIME] / 2 ms
     * to avoid redundant I/O on every recording progress tick.
     */
    private var lastAvailableSpaceCheckTime: Long = 0L

    inner class ServiceBinder : Binder() {
        fun getService(): AudioRecordingService = this@AudioRecordingService
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        callWatcher = com.dimowner.audiorecorder.shomer.CallWatcher(this) { pauseForCall() }
        callWatcher?.start()
    }

    /** Shomer: a phone call pauses a running recording; it stays paused after the call. */
    private var callWatcher: com.dimowner.audiorecorder.shomer.CallWatcher? = null

    private fun pauseForCall() {
        if (!::audioRecorder.isInitialized) return
        val st = _recordingState.value
        if (callWatcher?.shouldPause(st.isRecording(), st.isPaused()) == true &&
            audioRecorder.isRecording && !audioRecorder.isPaused && audioRecorder.pauseRecording()
        ) {
            emitEvent(AudioRecordingServiceEvent.ShowInfoSnack("Paused for a call"))
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    private val recordingStartClaim = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Claim this external session before selecting a recorder or changing projection,
        // naming and segment state. Rollovers remain internal to the claimed session.
        if (intent?.action == ACTION_START_RECORDING &&
            !recordingStartClaim.compareAndSet(false, true)
        ) {
            Timber.d("Ignoring duplicate recording start while a session owns the service")
            return START_STICKY
        }
        // Notification pause/stop commands must not replace the recorder chosen for this
        // session or cancel the event collector while it is saving a stopped recording.
        if (!::audioRecorder.isInitialized || intent?.action == ACTION_START_RECORDING) {
            val selected = audioRecorderDelegate.provideAudioRecorder()
            if (!::audioRecorder.isInitialized || audioRecorder !== selected) {
                audioRecorder = selected
                subscribeRecorderEvents()
            } else if (subscriptionJob?.isActive != true) {
                subscribeRecorderEvents()
            }
        }
        when (intent?.action) {
            ACTION_START_RECORDING -> {
                try {
                    // Recording and playback must never overlap, and the stop belongs here rather
                    // than at the call sites: this is the one point every entry into recording goes
                    // through, including the home screen widget, which otherwise records over the
                    // track that is playing.
                    stopPlaybackBeforeRecording()
                    // The projection has to exist before handleStartRecording() picks an input, but
                    // it can only be created once the service is foreground with the mediaProjection
                    // type (enforced from Android 14), hence this ordering.
                    val useSystemAudio = isSystemAudioSelected() && intent.hasProjectionConsent()
                    // Must call startForeground() synchronously before any async work
                    // to satisfy the foreground service contract and avoid ANR.
                    startForegroundWithNotification(withMediaProjection = useSystemAudio)
                    if (useSystemAudio) {
                        createMediaProjection(intent)
                        if (mediaProjection == null) {
                            // The recording falls back to the microphone, so drop the type it no
                            // longer backs rather than running as a projection service holding none.
                            startForegroundWithNotification(withMediaProjection = false)
                        }
                    }
                } catch (canceled: kotlinx.coroutines.CancellationException) {
                    throw canceled
                } catch (failure: RuntimeException) {
                    Timber.e(failure, "Could not prepare foreground recording")
                    emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                        applicationContext.getString(R.string.error_on_recording)
                    ))
                    try {
                        stopForegroundService()
                    } catch (cleanupFailure: RuntimeException) {
                        Timber.e(cleanupFailure, "Could not fully clean up foreground recording setup")
                        stopSelf(startId)
                    } finally {
                        recordingStartClaim.set(false)
                    }
                    return START_NOT_STICKY
                }
                serviceScope.launch {
                    val recordName = prefs.settingNamingFormat.getNewRecordName(prefs)
                    resetRecordedRecordPartCounter()
                    prefs.recordedRecordBaseName = recordName
                    handleStartRecording(recordName)
                }
            }
            ACTION_PAUSE_RESUME_RECORDING -> handlePauseResumeAction()
            ACTION_STOP_RECORDING -> handleStopAction()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        callWatcher?.stop()
        callWatcher = null
        releaseMediaProjection()
        subscriptionJob?.cancel()
        serviceJob.cancel()
        stopNotificationUpdates()
        notificationManager = null
    }

    fun getCurrentProgress(): Long {
        return _recordingState.value.durationMills
    }

    /** Stops playback, if any, so the microphone does not open on top of a playing track. */
    private fun stopPlaybackBeforeRecording() {
        if (audioPlayer.isPlaying() || audioPlayer.isPaused()) {
            Timber.d("AudioRecordingService: stopping playback before recording starts")
            audioPlayer.stop()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_recording_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_recording_description)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
            }

            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun subscribeRecorderEvents() {
        subscriptionJob?.cancel()
        subscriptionJob = serviceScope.launch {
            audioRecorder.subscribeRecorderEvents().collect { event ->
                Timber.d("AudioRecordingService: event: $event")
                when (event) {
                    is RecorderEvent.OnStartRecording -> {
                        isStartingRecording = false
                        recordingAmplitudes.clear()
                        totalRecordingSampleCount = 0
                        lastAvailableSpaceCheckTime = 0L
                        recordingFullDataBuffer.reset()
                        _recordingState.value = _recordingState.value.copy(
                            recordingState = RecordingState.STARTED,
                            amplitudes = intArrayOf(),
                            totalSampleCount = 0,
                            waveformDataOffset = 0,
                            durationMills = 0L,
                        )
                        startNotificationUpdates()
                        updateNotification()
                        // A call can begin while the recorder is still starting.
                        pauseForCall()
                    }
                    is RecorderEvent.OnRecordingProgress -> {
                        handleRecordingProgress(event.durationMills, event.amplitude)
                    }
                    is RecorderEvent.OnPauseRecording -> {
                        _recordingState.value = _recordingState.value.copy(
                            recordingState = RecordingState.PAUSED,
                        )
                        updateNotification()
                    }
                    is RecorderEvent.OnResumeRecording -> {
                        _recordingState.value = _recordingState.value.copy(
                            recordingState = RecordingState.RESUMED,
                        )
                        updateNotification()
                    }
                    is RecorderEvent.OnStopRecording -> {
                        handleRecordingStopped()
                    }
                    is RecorderEvent.OnMaxDurationReached -> {
                        handleMaxDurationReachedInternal()
                    }
                    is RecorderEvent.OnError -> {
                        Timber.e(event.exception, "AudioRecordingService: recorder error")
                        // Read before handleRecorderError() below resets the state the report
                        // describes the failed attempt with.
                        if (isStartingRecording) {
                            isStartingRecording = false
                            analyticsTracker.trackRecordingStartFailed(
                                buildRecordingStartFailure(
                                    reason = RecordingStartFailureReason.fromException(event.exception),
                                    error = event.exception,
                                )
                            )
                        }
                        handleRecorderError(event.exception)
                    }
                }
            }
        }
    }

    /**
     * Decides what to do with the in-flight recording after the recorder reported [exception].
     *
     * The distinction that matters is whether any audio made it to disk. A recorder that failed
     * before producing anything leaves an empty stub file worth cleaning up; a recorder that fails
     * after minutes - or hours - of capture leaves the user's recording, and that file must be
     * saved like a normal stop. The previous version deleted the record for every init/file error
     * regardless of how long it had been recording, so a mid-session I/O failure (running out of
     * space being the obvious one on a long recording) destroyed the whole session.
     *
     * Either outcome ends the session, so neither may be applied to a recorder that is still
     * running: an error is not by itself a terminal state. See [recordingCompletionEvents] for
     * the sequence a recorder that did end its session reports.
     */
    private suspend fun handleRecorderError(exception: AppException) {
        if (exception is AlreadyRecordingException) {
            // A rejected duplicate start says nothing about the recording that is already
            // running, so reporting it must not tear that recording down.
            showRecorderError(exception)
            return
        }

        if (exception is RecordingStopFailedException) {
            // The recorder captured the audio but failed while closing the container, so the
            // file still holds everything - only the index that makes it playable is missing.
            // That is the same damage a force-kill leaves behind, so run it through the same
            // recovery before telling the user the recording is lost.
            val recordedRecordId = prefs.recordedRecordId
            prefs.recordedRecordId = -1
            val recovered = try {
                recordedRecordId >= 0 && recoverUnfinalizedRecord(recordedRecordId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Could not recover stopped recording")
                false
            }
            if (!recovered) {
                showRecorderError(exception)
            }
            stopForegroundService()
            return
        }

        showRecorderError(exception)

        if (audioRecorder.isRecording) {
            // The session is still live - a failed pause or resume, for instance, leaves the
            // recorder capturing into the same file. Neither finalising nor deleting it is safe
            // while it is still being written, and a recorder that does end the session reports
            // that separately, after its container is closed. So the report is all this error
            // gets: whatever ends the recording later saves it.
            return
        }

        if (_recordingState.value.durationMills > 0 && prefs.recordedRecordId >= 0) {
            // Audio is already on disk, so finish the file the way a normal stop does instead
            // of discarding what the user recorded. handleRecordingStopped() reads and clears
            // prefs.recordedRecordId itself and stops the service once the record is saved.
            handleRecordingStopped()
            return
        }

        // Nothing was captured: the record is an empty stub, so drop it along with its file.
        val recordedRecordId = prefs.recordedRecordId
        prefs.recordedRecordId = -1
        if (recordedRecordId >= 0) {
            recordsDataSource.deleteRecordAndFileForever(recordedRecordId)
        }
        stopForegroundService()
    }

    /** Shows the user-facing message [ErrorParser] maps [exception] to. */
    private fun showRecorderError(exception: AppException) {
        emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
            applicationContext.getString(ErrorParser.parseException(exception))
        ))
    }

    fun handleRecordingProgress(durationMills: Long, amplitude: Int) {
        _recordingState.value = _recordingState.value.copy(
            recordingState = RecordingState.PROGRESS,
        )
        val state = _recordingState.value
        state.recordingFormat?.let { format ->
            val now = System.currentTimeMillis()
            if (now - lastAvailableSpaceCheckTime >= AppConstants.MIN_REMAIN_RECORDING_TIME / 2) {
                lastAvailableSpaceCheckTime = now
                val space = fileDataSource.getAvailableSpace(currentRecordPathOrUri)
                val availableTimeSeconds = convertSpaceBytesToTimeInSeconds(
                    spaceBytes = space,
                    recordingFormat = format,
                    sampleRate = state.sampleRate,
                    bitrate = state.bitrate,
                    channels = state.channelCount,
                )
                if (RecordingStorageReserve.shouldStop(
                        availableTimeSeconds, AppConstants.MIN_REMAIN_RECORDING_TIME
                    )
                ) {
                    // Take the same finalization path as a manual stop to keep
                    // what has already been captured.
                    audioRecorder.stopRecording()
                }
            }
        }

        // Derive sample count from durationMills so waveform stays in sync with the
        // recorder's clock (the single source of truth) instead of counting timer ticks
        // which drift due to scheduling jitter.
        val newSampleCount =
            (durationMills / AppConstants.RECORDING_VISUALIZATION_INTERVAL_NEW).toInt()
        val samplesToAdd = (newSampleCount - totalRecordingSampleCount).coerceAtLeast(0)
        val scaledAmplitude = (amplitude * WAVEFORM_AMPLITUDE_SCALE).toInt()

        // If the timer skipped ticks, fill the gap by repeating the current amplitude
        // so the waveform buffer stays aligned with the time-derived sample count.
        repeat(samplesToAdd) {
            recordingAmplitudes.addLast(scaledAmplitude)
            if (recordingAmplitudes.size > recordingAmplitudeBufferSize) {
                recordingAmplitudes.removeFirst()
            }

            // Feed the full-session buffer with raw (unscaled) amplitude values so the
            // persisted waveform stays in the 0–32767 range expected by WaveformStaticWidget.
            recordingFullDataBuffer.add(amplitude)
        }
        totalRecordingSampleCount = newSampleCount

//        // Feed the full-session buffer with raw (unscaled) amplitude values so the
//        // persisted waveform stays in the 0–32767 range expected by WaveformStaticWidget.
//        repeat(samplesToAdd) { recordingFullDataBuffer.add(amplitude) }

        val amps = if (liveWaveformEnabled) {
            recordingAmplitudes.toIntArray()
        } else {
            _recordingState.value.amplitudes
        }
        val waveformDataOffset =
            (totalRecordingSampleCount - amps.size).coerceAtLeast(0)
        val widthScale =
            durationMills * (AppConstantsV2.DEFAULT_WIDTH_SCALE / AppConstantsV2.SHORT_RECORD)

        _recordingState.value = _recordingState.value.copy(
            durationMills = durationMills,
            amplitude = amplitude,
            amplitudes = amps,
            totalSampleCount = totalRecordingSampleCount,
            waveformDataOffset = waveformDataOffset,
            widthScale = widthScale,
        )
    }

    /**
     * Picks what this recording captures.
     *
     * System audio needs a projection granted for *this* start. Both entry points collect that
     * consent before starting the service, so a missing projection here means the token could not
     * be redeemed (it is single-use from Android 14) rather than a user choice. The recording
     * falls back to the microphone instead of failing outright, and the stored preference is left
     * alone so the next attempt still tries system audio.
     *
     * When a recording is split on [prefs].maxRecordingDurationMills the next part comes through
     * here again with no new intent; it reuses the same live projection, which stays valid until
     * the service releases it.
     */
    private fun resolveAudioInput(): AudioInput {
        val source = prefs.settingAudioSource
        if (!source.isSystemAudio) {
            return AudioInput.Mic(source.value)
        }
        if (!isSystemAudioCaptureSupported()) {
            // Settings never offer system audio below Android 10, but a restored backup or a
            // migrated device can still carry it - and its sentinel is not a microphone source.
            Timber.w("System audio is stored but unsupported on this device; using the mic")
            return AudioInput.Mic(DefaultValues.DefaultAudioSource.value)
        }
        val projection = mediaProjection
        if (projection == null) {
            Timber.w("System audio was selected but no MediaProjection was granted; using the mic")
            return AudioInput.Mic(DefaultValues.DefaultAudioSource.value)
        }
        return AudioInput.SystemPlayback(projection)
    }

    // - Has available space
    // - Is already recoding
    // - Create a record file
    // - Create empty record in the database with created file path
    // - Set it as active record
    // - Start recording
    private suspend fun handleStartRecording(recordName: String): Long? {
        val audioInput = resolveAudioInput()
        val rawFormat = prefs.settingRecordingFormat
        val format = if (rawFormat == RecordingFormat.ThreeGp && audioInput !is AudioInput.Mic) {
            prefs.settingRecordingFormat = DefaultValues.DefaultRecordingFormat
            DefaultValues.DefaultRecordingFormat
        } else {
            rawFormat
        }
        val sampleRate = prefs.settingSampleRate.value
        val bitrate = prefs.settingBitrate.value
        val channelCount = prefs.settingChannelCount.value

        startingAudioSource = audioInput.analyticsLabel()
        if (audioRecorder.isRecording) {
            Timber.e("Can't start recording, recording is already in progress")
            analyticsTracker.trackRecordingStartFailed(
                buildRecordingStartFailure(
                    reason = RecordingStartFailureReason.ALREADY_RECORDING,
                    format = format.value,
                    sampleRate = sampleRate,
                    bitrate = bitrate,
                    channelCount = channelCount,
                    availableSpaceBytes = runCatching { fileDataSource.getAvailableSpace() }
                        .getOrDefault(ANALYTICS_VALUE_UNKNOWN_NUMBER),
                )
            )
            return null
        }
        var availableSpaceBytes = ANALYTICS_VALUE_UNKNOWN_NUMBER
        try {
            // The record file is created before the space check because the available space
            // at a user-selected public directory can only be queried through an existing
            // document's file descriptor.
            val target = fileDataSource.createRecordTarget(addExtension(recordName))
            if (prefs.publicRecordingDirUri != null && target is RecordTarget.LocalFile) {
                // The user-selected public directory was not accessible;
                // the record fell back to app-private storage.
                emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                    applicationContext.getString(R.string.error_public_dir_unavailable)
                ))
            }
            availableSpaceBytes = fileDataSource.getAvailableSpace(target.pathOrUri)
            val availableTimeSeconds = convertSpaceBytesToTimeInSeconds(
                spaceBytes = availableSpaceBytes,
                recordingFormat = format,
                sampleRate = sampleRate,
                bitrate = bitrate,
                channels = channelCount
            )
            if (!RecordingStorageReserve.mayStart(
                    availableTimeSeconds, AppConstants.MIN_REMAIN_RECORDING_TIME
                )
            ) {
                Timber.e("Not enough space to start recording, available time: $availableTimeSeconds s")
                // Remove the just-created empty file.
                fileDataSource.deleteRecordFile(target.pathOrUri)
                analyticsTracker.trackRecordingStartFailed(
                    buildRecordingStartFailure(
                        reason = RecordingStartFailureReason.NOT_ENOUGH_SPACE,
                        format = format.value,
                        sampleRate = sampleRate,
                        bitrate = bitrate,
                        channelCount = channelCount,
                        availableSpaceBytes = availableSpaceBytes,
                    )
                )
                emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                    applicationContext.getString(R.string.error_no_available_space)
                ))
                stopForegroundService()
                return null
            }

            currentRecordPathOrUri = target.pathOrUri
            // Use the actual file name (without extension) in case a suffix was added to avoid collision
            val actualRecordName = target.nameWithoutExtension
            val record = Record(
                id = 0,
                name = actualRecordName,
                durationMills = 0,
                created = target.created,
                added = System.currentTimeMillis(),
                removed = Long.MAX_VALUE,
                path = target.pathOrUri,
                format = format.value,
                size = 0,
                sampleRate = sampleRate,
                channelCount = channelCount,
                bitrate = if (format.hasBitrate) bitrate else 0,
                isBookmarked = false,
                isWaveformProcessed = false,
                isMovedToRecycle = false,
                amps = IntArray(ARApplication.longWaveformSampleCount),
                description = "",
            )
            val id = try {
                recordsDataSource.insertRecord(record)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Timber.e(e, "Could not register recording before capture")
                // A failed insert does not tell us whether the database committed it.
                // Leave the allocated target for the normal recovery path.
                emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                    applicationContext.getString(R.string.error_failed_to_start_recording)
                ))
                resetRecordedRecordPartCounter()
                stopForegroundService()
                return null
            }
            prefs.activeRecordId = -1
            prefs.recordedRecordId = id
            prefs.recordedRecordPartCounter += 1

            _recordingState.value = _recordingState.value.copy(
                recordId = id,
                recordName = actualRecordName,
                recordingFormat = format,
                sampleRate = sampleRate,
                bitrate = bitrate,
                channelCount = channelCount,
                // Belongs to the record just inserted, so it starts at zero even when the
                // previous part left a duration behind: handleRecorderError() reads this to
                // tell a recording that captured audio from an empty stub, and a start that
                // fails before OnStartRecording never gets to reset it.
                durationMills = 0L,
            )

            // Set before starting, because a recorder can report its failure synchronously.
            isStartingRecording = true
            audioRecorder.startRecording(
                output = target.toRecordingOutput(),
                channelCount = channelCount,
                sampleRate = sampleRate,
                bitrate = bitrate,
                maxRecordingDurationMills = prefs.maxRecordingDurationMills,
                audioInput = audioInput,
            )
            return id
        } catch (e: CantCreateFileException) {
            Timber.e(e, "Failed to start recording with name: $recordName")
            isStartingRecording = false
            analyticsTracker.trackRecordingStartFailed(
                buildRecordingStartFailure(
                    reason = RecordingStartFailureReason.CANT_CREATE_FILE,
                    format = format.value,
                    sampleRate = sampleRate,
                    bitrate = bitrate,
                    channelCount = channelCount,
                    availableSpaceBytes = availableSpaceBytes,
                    error = e,
                )
            )
            val cantCreateFileMsg = applicationContext.getString(R.string.error_cant_create_file)
            val failedToStartRecordingMsg = applicationContext.getString(R.string.error_failed_to_start_recording)
            emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                "$failedToStartRecordingMsg\n$cantCreateFileMsg"
            ))
            stopForegroundService()
        }
        return null
    }

    private fun RecordTarget.toRecordingOutput(): RecordingOutput {
        return when (this) {
            is RecordTarget.LocalFile -> RecordingOutput.OutputFile(file)
            is RecordTarget.PublicDocument -> RecordingOutput.OutputDocument(uri)
        }
    }

    /**
     * Builds the report for a recording that failed to start.
     *
     * The settings default to the ones in [_recordingState], which [handleStartRecording] fills in
     * right before it touches the recorder - so a failure reported from the recorder-events
     * collector still describes the attempt that failed, not the preferences as they are now.
     * The call sites that fail before that point pass their values explicitly.
     */
    @Suppress("LongParameterList")
    private fun buildRecordingStartFailure(
        reason: RecordingStartFailureReason,
        format: String = _recordingState.value.recordingFormat?.value ?: ANALYTICS_VALUE_NONE,
        sampleRate: Int = _recordingState.value.sampleRate,
        bitrate: Int = _recordingState.value.bitrate,
        channelCount: Int = _recordingState.value.channelCount,
        availableSpaceBytes: Long = runCatching { fileDataSource.getAvailableSpace() }
            .getOrDefault(ANALYTICS_VALUE_UNKNOWN_NUMBER),
        error: Throwable? = null,
    ) = RecordingStartFailure(
        reason = reason,
        format = format,
        sampleRate = sampleRate,
        bitrate = bitrate,
        channelCount = channelCount,
        audioSource = startingAudioSource,
        availableSpaceBytes = availableSpaceBytes,
        error = error,
    )

    /** Capture source label reported with a recording start failure. */
    private fun AudioInput.analyticsLabel(): String = when (this) {
        is AudioInput.Mic -> AudioSource.fromValue(audioSource).name.lowercase()
        is AudioInput.SystemPlayback -> AudioSource.SYSTEM_AUDIO.name.lowercase()
    }

    /** Whether the user has chosen to record system audio and this build/device can do it. */
    private fun isSystemAudioSelected(): Boolean =
        prefs.settingAudioSource.isSystemAudio && isSystemAudioCaptureSupported()

    private fun Intent.hasProjectionConsent(): Boolean =
        getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED) == Activity.RESULT_OK &&
            projectionDataExtra() != null

    @Suppress("DEPRECATION")
    private fun Intent.projectionDataExtra(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            getParcelableExtra(EXTRA_PROJECTION_DATA)
        }

    /**
     * Turns the consent result carried by [intent] into a live [MediaProjection].
     *
     * Failing here is not fatal: [handleStartRecording] sees a null projection and records the
     * microphone instead, which is better than refusing to record at all.
     */
    private fun createMediaProjection(intent: Intent) {
        val data = intent.projectionDataExtra() ?: return
        val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (manager == null) {
            Timber.e("MediaProjectionManager is unavailable")
            return
        }
        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (e: IllegalStateException) {
            // Thrown when the consent token has already been used - it is single-use from
            // Android 14, so a re-delivered start intent lands here.
            Timber.e(e, "Failed to obtain a MediaProjection")
            null
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to obtain a MediaProjection")
            null
        }
        if (projection == null) {
            Timber.e("MediaProjection was not granted")
            return
        }
        // Registering a callback is mandatory from Android 14, and onStop is how we learn the
        // user revoked the capture from the system UI mid-recording.
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                // The callback can already be queued when its projection is released.
                if (mediaProjection !== projection) return
                Timber.d("MediaProjection stopped by the system or the user")
                if (audioRecorder.isRecording) audioRecorder.stopRecording()
            }
        }
        // Keep ownership even if registration fails so the refusal path can stop it.
        mediaProjection = projection
        projection.registerCallback(callback, mainHandler)
        mediaProjectionCallback = callback
    }

    private fun releaseMediaProjection() {
        val projection = mediaProjection ?: return
        mediaProjection = null
        mediaProjectionCallback?.let { projection.unregisterCallback(it) }
        mediaProjectionCallback = null
        try {
            projection.stop()
        } catch (e: IllegalStateException) {
            Timber.e(e, "MediaProjection stop failed")
        }
    }

    private fun startForegroundWithNotification(withMediaProjection: Boolean = false) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // mediaProjection is added only for a system-audio recording: from Android 14 a
            // service claiming that type is expected to hold a projection, and this call is what
            // makes getMediaProjection() legal, so it has to come first. microphone stays in both
            // cases because playback capture still goes through AudioRecord under RECORD_AUDIO.
            val type = if (withMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun handlePauseResumeAction() {
        if (audioRecorder.isPaused) {
            audioRecorder.resumeRecording()
        } else if (audioRecorder.isRecording) {
            audioRecorder.pauseRecording()
        }
    }

    private fun handleStopAction() {
        audioRecorder.stopRecording()
    }

    fun pauseRecording() {
        if (audioRecorder.isRecording && !audioRecorder.isPaused) {
            audioRecorder.pauseRecording()
        }
    }

    fun resumeRecording() {
        if (audioRecorder.isRecording && audioRecorder.isPaused) {
            audioRecorder.resumeRecording()
        }
    }

    fun stopRecording() {
        audioRecorder.stopRecording()
    }

    private suspend fun handleRecordingStopped(isNotMaxDurationHandling: Boolean = true): Long? {
        val recordedRecordId = prefs.recordedRecordId
        if (recordedRecordId < 0) return null
        // Claim this ID before switching dispatchers; don't clear a later session's ID on IO.
        prefs.recordedRecordId = -1
        val savedRecordId = try {
            finalizeStoppedRecording(recordedRecordId, isNotMaxDurationHandling)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Could not finalize stopped recording")
            emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                applicationContext.getString(R.string.msg_save_recording_failed)
            ))
            null
        }
        if (isNotMaxDurationHandling) {
            resetRecordedRecordPartCounter()
            stopForegroundService()
        }
        return savedRecordId
    }

    private suspend fun finalizeStoppedRecording(
        recordedRecordId: Long,
        isNotMaxDurationHandling: Boolean,
    ): Long? {
        // - Read recorded file info
        // - Update recorded file duration, size, format, bitrate, sample rate, channel count
        // - Move updated to recycle if requested to delete the record, otherwise set it as active record
        return withContext(ioDispatcher) {
            var savedRecordId: Long? = null
            if (recordedRecordId >= 0) {
                val record = recordsDataSource.getRecord(recordedRecordId)
                if (record != null) {
                    val info = if (record.path.isContentUri()) {
                        AudioDecoder.readRecordInfo(applicationContext, Uri.parse(record.path))
                    } else {
                        AudioDecoder.readRecordInfo(File(record.path))
                    }
                    if (record.path.isContentUri()) {
                        // Metadata tags are not written for records in a public directory:
                        // the tag library requires direct file access.
                        Timber.d("Skip writing tags for SAF record: ${record.path}")
                    } else {
                        File(record.path).writeTags(record.name, prefs.recordAuthorName)
                    }
                    val recordUpdated = record.copy(
                        durationMills = info.duration / 1000,
                        format = info.format,
                        size = info.size,
                        sampleRate = info.sampleRate,
                        channelCount = info.channelCount,
                        bitrate = if (record.format.convertToRecordingFormat()?.hasBitrate == true) info.bitrate else 0,
                        // Persist the full-session amplitude data captured during recording as
                        // the initial waveform. Gives the UI an immediate waveform to display
                        // while DecodeService runs in the background to produce the final version.
                        amps = recordingFullDataBuffer.downsampleToIntArray(),
                    )
                    val success = recordsDataSource.updateRecord(recordUpdated)
                    _recordingState.value = _recordingState.value.copy(
                        recordingState = RecordingState.STOPPED,
                    )
                    if (success) {
                        savedRecordId = recordedRecordId
                        prefs.activeRecordId = recordedRecordId
                        //Record saved successfully
                        emitEvent(AudioRecordingServiceEvent.ShowInfoSnack(
                            applicationContext.getString(R.string.msg_recording_saved_with_name, record.name)
                        ))
                        if (isNotMaxDurationHandling) {
                            emitEvent(AudioRecordingServiceEvent.RecordingStopped(
                                recordId = recordedRecordId,
                                recordName = record.name,
                            ))
                            decodeRecord(
                                recordId = recordUpdated.id,
                                path = recordUpdated.path,
                                durationMills = recordUpdated.durationMills,
                            )
                        }
                    } else {
                        //Failed to save record
                        emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                            applicationContext.getString(R.string.msg_save_recording_failed)
                        ))
                    }
                } else {
                   //Failed to save record
                    emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                        applicationContext.getString(R.string.msg_save_recording_failed)
                    ))
                }
            }
            savedRecordId
        }
    }

    /**
     * Rebuilds a record whose file was left without a readable container by a failed stop.
     *
     * The audio itself survives such a failure - only the index the player needs is missing - so
     * the file goes through the same restoration the broken-record dialog runs after a
     * force-kill. On success the record is completed the way [handleRecordingStopped] completes
     * a normal one: metadata read back from the recovered file, waveform queued for decoding and
     * the record made active. Returns false when nothing playable came back, leaving the caller
     * to report the failure to the user.
     */
    private suspend fun recoverUnfinalizedRecord(recordId: Long): Boolean {
        return withContext(ioDispatcher) {
            val record = recordsDataSource.getRecord(recordId) ?: return@withContext false
            val recovered = if (recordsDataSource.restoreBrokenRecord(recordId)) {
                recordsDataSource.getRecord(recordId)
            } else {
                null
            }
            // A restore that came back without a duration left the file as unplayable as it was.
            if (recovered == null || recovered.durationMills <= 0) {
                Timber.e("Failed to recover the record left by a failed stop: id=$recordId")
                analyticsTracker.trackBrokenRecordRestoreFailed(format = record.format)
                return@withContext false
            }
            analyticsTracker.trackBrokenRecordRestoreSuccess(format = recovered.format)
            // Keep the waveform captured while recording, same as the normal stop path does -
            // it gives the UI something to draw until DecodeService replaces it.
            recordsDataSource.updateRecord(
                recovered.copy(amps = recordingFullDataBuffer.downsampleToIntArray())
            )
            prefs.activeRecordId = recordId
            _recordingState.value = _recordingState.value.copy(
                recordingState = RecordingState.STOPPED,
            )
            emitEvent(AudioRecordingServiceEvent.ShowInfoSnack(
                applicationContext.getString(R.string.msg_recording_saved_with_name, recovered.name)
            ))
            emitEvent(AudioRecordingServiceEvent.RecordingStopped(
                recordId = recordId,
                recordName = recovered.name,
            ))
            decodeRecord(
                recordId = recovered.id,
                path = recovered.path,
                durationMills = recovered.durationMills,
            )
            resetRecordedRecordPartCounter()
            true
        }
    }

    private fun stopForegroundService() {
        isStartingRecording = false
        currentRecordPathOrUri = null
        releaseMediaProjection()
        recordingAmplitudes.clear()
        totalRecordingSampleCount = 0
        recordingFullDataBuffer.reset()
        _recordingState.value = RecordingServiceState()
        stopNotificationUpdates()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        recordingStartClaim.set(false)
    }

    private fun decodeRecord(recordId: Long, path: String, durationMills: Long) {
        try {
            DecodeService.startNotificationV2(
                applicationContext,
                recordId,
                path,
                durationMills
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // The recording and its initial waveform are already saved.
            Timber.e(e, "Could not start waveform decoding after recording was saved")
        }
    }

    private fun startNotificationUpdates() {
        notificationHandler.postDelayed(object : Runnable {
            override fun run() {
                if (audioRecorder.isRecording) {
                    updateNotification()
                    notificationHandler.postDelayed(this, NOTIFICATION_UPDATE_INTERVAL)
                }
            }
        }, NOTIFICATION_UPDATE_INTERVAL)
    }

    private fun stopNotificationUpdates() {
        notificationHandler.removeCallbacksAndMessages(null)
    }

    private fun updateNotification() {
        val notification = buildNotification()
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(): Notification {
        val state = _recordingState.value
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.dimowner.audiorecorder.shomer.ShomerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            flags
        )

        val pauseResumeIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, AudioRecordingService::class.java).apply {
                action = ACTION_PAUSE_RESUME_RECORDING
            },
            flags
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioRecordingService::class.java).apply {
                action = ACTION_STOP_RECORDING
            },
            flags
        )

        val pauseResumeIcon: Int
        val pauseResumeText: String
        val statusText: String

        if (state.isPaused()) {
            pauseResumeIcon = R.drawable.ic_recording_light
            pauseResumeText = getString(R.string.button_resume)
            statusText = getString(R.string.status_recording_paused)
        } else {
            pauseResumeIcon = R.drawable.ic_pause_light
            pauseResumeText = getString(R.string.button_pause)
            statusText = getString(R.string.status_recording_active)
        }

        val durationText = TimeUtils.formatTimeIntervalHourMinSec2(state.durationMills)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(statusText)
            .setContentText(durationText)
            .setSmallIcon(R.drawable.ic_record_rec)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(pauseResumeIcon, pauseResumeText, pauseResumeIntent)
            .addAction(R.drawable.ic_stop, getString(R.string.button_stop), stopIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1)
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setDefaults(0)
            .setSound(null)
            .build()
    }

    private fun addExtension(name: String): String {
        return "$name.${prefs.settingRecordingFormat.value}"
    }

    private fun getPartName(baseName: String, partCounter: Int): String {
        return "${baseName}_$partCounter"
    }

    private suspend fun handleMaxDurationReachedInternal() {
        // Address this saved segment by ID; the global active record may be an unrelated file.
        val savedRecordId = handleRecordingStopped(isNotMaxDurationHandling = false)
        if (savedRecordId == null) {
            resetRecordedRecordPartCounter()
            stopForegroundService()
            return
        }

        val partCounter = prefs.recordedRecordPartCounter
        val savedRecord = withContext(ioDispatcher) {
            recordsDataSource.getRecord(savedRecordId)
        }

        savedRecord?.let {
            val baseName = prefs.recordedRecordBaseName
            if (baseName != null) {
                // Rename saved record to record name and part 1 at the end.
                // Because the first part has base name without part number by default.
                if (partCounter == 1) {
                    withContext(ioDispatcher) {
                        recordsDataSource.renameRecord(it, getPartName(baseName, partCounter))
                    }
                }
                recordsDataSource.getRecord(it.id)?.let { recordUpdated ->
                    decodeRecord(
                        recordId = recordUpdated.id,
                        path = recordUpdated.path,
                        durationMills = recordUpdated.durationMills,
                    )
                }
                val incrementedPart = partCounter + 1

                // Get record part name for the next part and start recording
                val recordName = getPartName(baseName, incrementedPart)
                val recordId = handleStartRecording(recordName)
                recordId?.let {
                    emitEvent(
                        AudioRecordingServiceEvent.NewRecordingPartStarted(
                            part = incrementedPart, recordId = recordId,
                        )
                    )
                }
            } else {
                //In case if there something wrong with base record name, just start normal recording.
                handleStartRecording(prefs.settingNamingFormat.getNewRecordName(prefs))
            }
        } ?: run {
            // Failed to get saved segment after max duration was reached.
            // The current part was already saved; we can't start the next part, so stop the service.
            Timber.e("AudioRecordingService: failed to get saved segment after max duration reached")
            emitEvent(AudioRecordingServiceEvent.ShowErrorSnack(
                applicationContext.getString(R.string.error_on_recording)
            ))
            resetRecordedRecordPartCounter()
            stopForegroundService()
        }
    }

    private fun convertSpaceBytesToTimeInSeconds(
        spaceBytes: Long,
        recordingFormat: RecordingFormat,
        sampleRate: Int,
        bitrate: Int,
        channels: Int
    ): Long {
        return when (recordingFormat) {
            RecordingFormat.M4a,
            RecordingFormat.ThreeGp -> {
                // For compressed formats, use bitrate
                if (bitrate > 0) {
                    (spaceBytes * 8) / bitrate
                } else {
                    Long.MAX_VALUE
                }
            }
            RecordingFormat.Wav -> {
                // For WAV: bytes per second = sampleRate * channels * 2 (16-bit)
                val bytesPerSecond = sampleRate * channels * 2
                if (bytesPerSecond > 0) {
                    spaceBytes / bytesPerSecond
                } else {
                    Long.MAX_VALUE
                }
            }
        }
    }

    fun resetRecordedRecordPartCounter() {
        prefs.recordedRecordPartCounter = 0
    }

    private fun emitEvent(event: AudioRecordingServiceEvent) {
        serviceScope.launch {
            _event.emit(event)
        }
    }
}

data class RecordingServiceState(
    val recordingFormat: RecordingFormat? = null,
    val sampleRate: Int = 0,
    val bitrate: Int = 0,
    val channelCount: Int = 0,
    val recordingState: RecordingState = RecordingState.IDLE,
    val durationMills: Long = 0L,
    val amplitude: Int = 0,
    val recordId: Long = -1L,
    val recordName: String? = null,
    /** Sliding-window amplitude buffer snapshot for waveform rendering. */
    val amplitudes: IntArray = intArrayOf(),
    /** Total number of amplitude samples received during the current recording session. */
    val totalSampleCount: Int = 0,
    /** Offset of the first element in [amplitudes] relative to the total sample timeline. */
    val waveformDataOffset: Int = 0,
    /** Width scale for waveform rendering. */
    val widthScale: Float = 1.5f,
) {

    fun isRecording(): Boolean {
        return this.recordingState == RecordingState.STARTED
                || this.recordingState == RecordingState.PROGRESS
                || this.recordingState == RecordingState.RESUMED
                || this.recordingState == RecordingState.PAUSED
    }

    fun isPaused(): Boolean {
        return this.recordingState == RecordingState.PAUSED
    }

    fun isStoppedRecording(): Boolean {
        return this.recordingState == RecordingState.STOPPED
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RecordingServiceState) return false
        if (recordingFormat != other.recordingFormat) return false
        if (sampleRate != other.sampleRate) return false
        if (bitrate != other.bitrate) return false
        if (channelCount != other.channelCount) return false
        if (recordingState != other.recordingState) return false
        if (durationMills != other.durationMills) return false
        if (amplitude != other.amplitude) return false
        if (recordId != other.recordId) return false
        if (recordName != other.recordName) return false
        if (!amplitudes.contentEquals(other.amplitudes)) return false
        if (totalSampleCount != other.totalSampleCount) return false
        if (waveformDataOffset != other.waveformDataOffset) return false
        if (widthScale != other.widthScale) return false
        return true
    }

    override fun hashCode(): Int {
        var result = recordingFormat?.hashCode() ?: 0
        result = 31 * result + sampleRate
        result = 31 * result + bitrate
        result = 31 * result + channelCount
        result = 31 * result + recordingState.hashCode()
        result = 31 * result + durationMills.hashCode()
        result = 31 * result + amplitude
        result = 31 * result + recordId.hashCode()
        result = 31 * result + (recordName?.hashCode() ?: 0)
        result = 31 * result + amplitudes.contentHashCode()
        result = 31 * result + totalSampleCount
        result = 31 * result + waveformDataOffset
        result = 31 * result + widthScale.hashCode()
        return result
    }
}

enum class RecordingState {
    IDLE,
    STARTED,
    PROGRESS,
    PAUSED,
    RESUMED,
    STOPPED,
}

/**
 * Calculates how many amplitude samples fit in half the waveform view width.
 *
 * The calculation mirrors the rendering math in WaveformComposeView:
 *   pxPerMill  = screenWidth × DEFAULT_WIDTH_SCALE / SHORT_RECORD
 *   pxPerSample = pxPerMill × RECORDING_VISUALIZATION_INTERVAL_NEW
 *   bufferSize  = (screenWidth / 2) / pxPerSample
 */
private fun calculateRecordingAmplitudeBufferSize(): Int {
    val screenWidthPx = Resources.getSystem().displayMetrics.widthPixels
    val pxPerMill = screenWidthPx * AppConstantsV2.DEFAULT_WIDTH_SCALE / AppConstantsV2.SHORT_RECORD
    val pxPerSample = pxPerMill * AppConstants.RECORDING_VISUALIZATION_INTERVAL_NEW
    return ((screenWidthPx / 2f) / pxPerSample).toInt() + 5
}

sealed class AudioRecordingServiceEvent {
    data class ShowErrorSnack(val message: String) : AudioRecordingServiceEvent()
    data class ShowInfoSnack(val message: String) : AudioRecordingServiceEvent()
    data class NewRecordingPartStarted(val part: Int, val recordId: Long) : AudioRecordingServiceEvent()
    /**
     * Emitted after the recording file has been successfully saved and
     * [prefs.activeRecordId] has been set to [recordId].
     */
    data class RecordingStopped(val recordId: Long, val recordName: String?) : AudioRecordingServiceEvent()
}
