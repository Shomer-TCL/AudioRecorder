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
package com.dimowner.audiorecorder.audio.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.dimowner.audiorecorder.AppConstants
import com.dimowner.audiorecorder.R
import com.dimowner.audiorecorder.exception.AppException
import com.dimowner.audiorecorder.util.TimeUtils
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class AudioPlaybackService : Service() {

    companion object {
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "audio_playback_channel"
        private const val NOTIFICATION_UPDATE_INTERVAL = 5000L // 5 seconds

        private const val ACTION_START_PLAYBACK = "com.dimowner.audiorecorder.ACTION_START_PLAYBACK"
        private const val ACTION_PAUSE_RESUME_PLAYBACK = "com.dimowner.audiorecorder.ACTION_PAUSE_RESUME_PLAYBACK"
        private const val ACTION_STOP_PLAYBACK = "com.dimowner.audiorecorder.ACTION_STOP_PLAYBACK"

        const val EXTRA_FILE_PATH = "extra_file_path"
        const val EXTRA_FILE_NAME = "extra_file_name"
        const val EXTRA_DURATION = "extra_duration"
        private const val EXTRA_REFUSAL_RECEIVER = "extra_playback_refusal_receiver"
        const val RESULT_PLAYBACK_REFUSED = 1

        fun startServiceForeground(context: Context, name: String, path: String, durationMills: Long) {
            startServiceForeground(context, name, path, durationMills, null)
        }

        fun startServiceForeground(
            context: Context, name: String, path: String, durationMills: Long,
            refusalReceiver: ResultReceiver?,
        ) {
            val intent = Intent(context, AudioPlaybackService::class.java)
            intent.setAction(ACTION_START_PLAYBACK)
            intent.putExtra(EXTRA_FILE_PATH, path)
            intent.putExtra(EXTRA_FILE_NAME, name)
            intent.putExtra(EXTRA_DURATION, durationMills)
            if (refusalReceiver != null) intent.putExtra(EXTRA_REFUSAL_RECEIVER, refusalReceiver)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val binder = ServiceBinder()

    @Inject
    lateinit var audioPlayer: PlayerContractNew.Player

    private val notificationHandler = Handler(Looper.getMainLooper())
    private var notificationManager: NotificationManager? = null
    private var playerCallback: PlayerContractNew.PlayerCallback? = null
    private var ownsPlayback = false

    private val _playbackState = MutableStateFlow(PlaybackState())

    private var currentFilePath: String? = null
    private var currentFileName: String? = null
    private var currentDuration: Long = 0L

    inner class ServiceBinder : Binder() {
        fun getService(): AudioPlaybackService = this@AudioPlaybackService
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        setupPlayerCallbacks()
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PLAYBACK -> handleStartServiceAction(intent, startId)
            ACTION_PAUSE_RESUME_PLAYBACK -> handlePlayPauseAction()
            ACTION_STOP_PLAYBACK -> handleStopAction()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Timber.d("AudioPlaybackService onTaskRemoved: stopping playback")
        if (ownsPlayback) {
            ownsPlayback = false
            audioPlayer.stop()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        val callback = playerCallback
        playerCallback = null
        callback?.let { audioPlayer.removePlayerCallback(it) }
        stopNotificationUpdates()
        if (ownsPlayback) {
            ownsPlayback = false
            audioPlayer.stop()
        }
        notificationManager = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_playback_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_playback_description)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
            }

            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun setupPlayerCallbacks() {
        val callback = object : PlayerContractNew.PlayerCallback {
            override fun onStartPlay() {
                if (playerCallback !== this || !ownsPlayback) return
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = true,
                    isPaused = false
                )
                startNotificationUpdates()
                updateNotification()
            }

            override fun onPlayProgress(mills: Long) {
                if (playerCallback !== this || !ownsPlayback) return
                _playbackState.value = _playbackState.value.copy(
                    currentPositionMills = mills
                )
            }

            override fun onPausePlay() {
                if (playerCallback !== this || !ownsPlayback) return
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = false,
                    isPaused = true
                )
                updateNotification()
            }

            override fun onSeek(mills: Long) {
                if (playerCallback !== this || !ownsPlayback) return
                _playbackState.value = _playbackState.value.copy(
                    currentPositionMills = mills
                )
            }

            override fun onStopPlay() {
                if (playerCallback !== this || !ownsPlayback) return
                ownsPlayback = false
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = false,
                    isPaused = false,
                    currentPositionMills = 0L,
                    trackName = null,
                    duration = 0L
                )
                stopNotificationUpdates()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            override fun onError(throwable: AppException) {
                if (playerCallback !== this || !ownsPlayback) return
                ownsPlayback = false
                Timber.e(throwable)
                _playbackState.value = _playbackState.value.copy(
                    isPlaying = false,
                    isPaused = false,
                    error = throwable
                )
                stopNotificationUpdates()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        playerCallback = callback
        audioPlayer.addPlayerCallback(callback)
    }

    fun play(filePath: String, fileName: String, duration: Long) {
        play(filePath, fileName, duration, null)
    }

    private fun play(
        filePath: String, fileName: String, duration: Long, startId: Int?,
        refusalReceiver: ResultReceiver? = null,
    ) {
        val proposed = PlaybackState(trackName = fileName, duration = duration)
        if (!ownsPlayback) {
            try {
                startForegroundWithNotification(proposed)
            } catch (canceled: kotlinx.coroutines.CancellationException) {
                throw canceled
            } catch (failure: RuntimeException) {
                Timber.e(failure, "Could not promote playback")
                if (refusalReceiver == null) {
                    Toast.makeText(applicationContext, R.string.error_failed_to_init_player, Toast.LENGTH_SHORT).show()
                } else {
                    refusalReceiver.send(RESULT_PLAYBACK_REFUSED, null)
                }
                if (startId == null) stopSelf() else stopSelf(startId)
                return
            }
        }
        ownsPlayback = true
        currentFilePath = filePath
        currentFileName = fileName
        currentDuration = duration
        _playbackState.value = proposed
        // A synchronous player error can stop the service. Never promote after this call.
        audioPlayer.play(filePath)
    }

    fun pause() {
        if (ownsPlayback && audioPlayer.isPlaying()) {
            audioPlayer.pause()
        }
    }

    fun resume() {
        if (ownsPlayback && audioPlayer.isPaused()) {
            audioPlayer.unpause()
        }
    }

    fun stop() {
        if (ownsPlayback) audioPlayer.stop()
    }

    fun seek(mills: Long) {
        if (ownsPlayback) audioPlayer.seek(mills)
    }

    fun isPlaying(): Boolean = audioPlayer.isPlaying()

    fun getCurrentProgress(): Long {
        return _playbackState.value.currentPositionMills
    }

    fun isPaused(): Boolean = audioPlayer.isPaused()

    private fun handleStartServiceAction(intent: Intent, startId: Int) {
        val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
        val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: getString(R.string.app_name)
        val duration = intent.getLongExtra(EXTRA_DURATION, 0L)

        if (filePath != null) {
            @Suppress("DEPRECATION")
            val refusalReceiver = intent.getParcelableExtra<ResultReceiver>(EXTRA_REFUSAL_RECEIVER)
            play(filePath, fileName, duration, startId, refusalReceiver)
        }
    }

    private fun handlePlayPauseAction() {
        if (audioPlayer.isPlaying()) {
            pause()
        } else if (audioPlayer.isPaused()) {
            resume()
        }
    }

    private fun handleStopAction() {
        stop()
    }

    private fun startNotificationUpdates() {
        notificationHandler.postDelayed(object : Runnable {
            override fun run() {
                if (audioPlayer.isPlaying()) {
                    updateNotification()
                    notificationHandler.postDelayed(this, NOTIFICATION_UPDATE_INTERVAL)
                }
            }
        }, NOTIFICATION_UPDATE_INTERVAL)
    }

    private fun stopNotificationUpdates() {
        notificationHandler.removeCallbacksAndMessages(null)
    }

    private fun startForegroundWithNotification(state: PlaybackState) {
        val notification = buildNotification(
            trackName = state.trackName ?: getString(R.string.app_name),
            currentPosition = state.currentPositionMills,
            duration = state.duration,
            isPlaying = state.isPlaying,
            isPaused = state.isPaused
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val state = _playbackState.value
        val notification = buildNotification(
            trackName = state.trackName ?: getString(R.string.app_name),
            currentPosition = state.currentPositionMills,
            duration = state.duration,
            isPlaying = state.isPlaying,
            isPaused = state.isPaused
        )

        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(
        trackName: String,
        currentPosition: Long,
        duration: Long,
        isPlaying: Boolean,
        isPaused: Boolean
    ): Notification {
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

        val playPauseIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, AudioPlaybackService::class.java).apply {
                action = ACTION_PAUSE_RESUME_PLAYBACK
            },
            flags
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioPlaybackService::class.java).apply {
                action = ACTION_STOP_PLAYBACK
            },
            AppConstants.PENDING_INTENT_FLAGS or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val playPauseIcon: Int
        val playPauseText: String

        when {
            isPlaying -> {
                playPauseIcon = R.drawable.ic_pause_light
                playPauseText = getString(R.string.button_pause)
            }
            isPaused -> {
                playPauseIcon = R.drawable.ic_play_light
                playPauseText = getString(R.string.button_resume)
            }
            else -> {
                playPauseIcon = R.drawable.ic_play_light
                playPauseText = getString(R.string.btn_play)
            }
        }

        val timeText = if (duration > 0) {
            "${TimeUtils.formatTimeIntervalHourMinSec2(currentPosition)} / ${TimeUtils.formatTimeIntervalHourMinSec2(duration)}"
        } else {
            TimeUtils.formatTimeIntervalHourMinSec2(currentPosition)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(trackName)
            .setContentText(timeText)
            .setSmallIcon(R.drawable.ic_play_circle)
            .setContentIntent(contentIntent)
            .setShowWhen(false)
            .addAction(playPauseIcon, playPauseText, playPauseIntent)
            .addAction(R.drawable.ic_stop, getString(R.string.button_stop), stopIntent)
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1)
            )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setDefaults(0)
            .setSound(null)
            .build()
    }
}

internal data class PlaybackState(
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val currentPositionMills: Long = 0L,
    val trackName: String? = null,
    val duration: Long = 0L,
    val error: AppException? = null
)
