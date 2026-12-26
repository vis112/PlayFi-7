package com.example.core.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.core.data.DeviceMediaRepository
import com.example.core.model.RepeatMode

data class BackgroundPlaybackSnapshot(
    val mediaId: String,
    val title: String,
    val subtitle: String,
    val isPlaying: Boolean,
    val isVideo: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val isShuffleEnabled: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val albumArtUriString: String? = null,
)

interface PlayFiPlaybackCommandListener {
    fun onPlaybackServiceTogglePlayPause()
    fun onPlaybackServicePrevious()
    fun onPlaybackServiceNext()
    fun onPlaybackServiceStop()
    fun onPlaybackServiceSeekTo(positionMs: Long)
    fun onPlaybackServiceToggleShuffle() {}
    fun onPlaybackServiceCycleRepeatMode() {}
}

object PlayFiPlaybackBridge {
    @Volatile
    private var listener: PlayFiPlaybackCommandListener? = null

    fun registerListener(commandListener: PlayFiPlaybackCommandListener) {
        listener = commandListener
    }

    fun unregisterListener(commandListener: PlayFiPlaybackCommandListener) {
        if (listener === commandListener) {
            listener = null
        }
    }

    fun dispatchTogglePlayPause() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceTogglePlayPause() }
    }

    fun dispatchPrevious() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServicePrevious() }
    }

    fun dispatchNext() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceNext() }
    }

    fun dispatchStop() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceStop() }
    }

    fun dispatchSeekTo(positionMs: Long) {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceSeekTo(positionMs) }
    }

    fun dispatchToggleShuffle() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceToggleShuffle() }
    }

    fun dispatchCycleRepeatMode() {
        Handler(Looper.getMainLooper()).post { listener?.onPlaybackServiceCycleRepeatMode() }
    }
}

/**
 * Foreground MediaPlayback service paired with a platform MediaSession and optional
 * device-level floating audio overlay window so audio tracks and backgrounded video audio
 * continue playing outside the app with matching transport controls.
 */
class PlayFiPlaybackService : Service() {

    private var mediaSession: MediaSession? = null
    private var brandLogoBitmap: Bitmap? = null
    private var isForegroundActive: Boolean = false
    private var overlayController: PlayFiDeviceFloatingOverlayController? = null
    private var lastNotificationMediaId: String? = null
    private var lastNotificationPlaying: Boolean? = null
    private var lastNotificationTitle: String? = null
    private var lastNotificationSubtitle: String? = null
    private var lastNotificationSentAtMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        brandLogoBitmap = runCatching {
            BitmapFactory.decodeResource(resources, R.drawable.playfi_logo)
        }.getOrNull()

        overlayController = PlayFiDeviceFloatingOverlayController(
            context = this,
            onOpenApp = {
                forceShowOverlay = false
                overlayController?.hide()
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_OPEN_AUDIO_PLAYER, true)
                }
                runCatching { startActivity(openIntent) }
            },
            onClose = {
                forceShowOverlay = false
                overlayController?.hide()
                PlayFiPlaybackBridge.dispatchStop()
                stopForegroundAndSelf()
            },
            onToggleShuffle = { PlayFiPlaybackBridge.dispatchToggleShuffle() },
            onPreviousClick = { PlayFiPlaybackBridge.dispatchPrevious() },
            onTogglePlayPause = { PlayFiPlaybackBridge.dispatchTogglePlayPause() },
            onNextClick = { PlayFiPlaybackBridge.dispatchNext() },
            onCycleRepeatMode = { PlayFiPlaybackBridge.dispatchCycleRepeatMode() },
            onSeekTo = { positionMs -> PlayFiPlaybackBridge.dispatchSeekTo(positionMs) },
        )

        mediaSession = MediaSession(this, "PlayFiMediaSession").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        if (latestSnapshot?.isPlaying != true) {
                            PlayFiPlaybackBridge.dispatchTogglePlayPause()
                        }
                    }

                    override fun onPause() {
                        if (latestSnapshot?.isPlaying == true) {
                            PlayFiPlaybackBridge.dispatchTogglePlayPause()
                        }
                    }

                    override fun onSkipToPrevious() {
                        PlayFiPlaybackBridge.dispatchPrevious()
                    }

                    override fun onSkipToNext() {
                        PlayFiPlaybackBridge.dispatchNext()
                    }

                    override fun onStop() {
                        PlayFiPlaybackBridge.dispatchStop()
                        stopForegroundAndSelf()
                    }

                    override fun onSeekTo(pos: Long) {
                        PlayFiPlaybackBridge.dispatchSeekTo(pos.coerceAtLeast(0L))
                    }
                },
            )
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY_PAUSE -> PlayFiPlaybackBridge.dispatchTogglePlayPause()
            ACTION_PREVIOUS -> PlayFiPlaybackBridge.dispatchPrevious()
            ACTION_NEXT -> PlayFiPlaybackBridge.dispatchNext()
            ACTION_TOGGLE_SHUFFLE -> PlayFiPlaybackBridge.dispatchToggleShuffle()
            ACTION_CYCLE_REPEAT -> PlayFiPlaybackBridge.dispatchCycleRepeatMode()
            ACTION_SHOW_OVERLAY -> {
                forceShowOverlay = true
                syncDeviceFloatingOverlay()
            }
            ACTION_HIDE_OVERLAY -> {
                forceShowOverlay = false
                overlayController?.hide()
            }
            ACTION_SYNC_OVERLAY -> {
                syncDeviceFloatingOverlay()
            }
            ACTION_STOP -> {
                forceShowOverlay = false
                overlayController?.hide()
                PlayFiPlaybackBridge.dispatchStop()
                stopForegroundAndSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_STATE, null -> {
                val snapshot = latestSnapshot
                if (snapshot == null) {
                    stopForegroundAndSelf()
                    return START_NOT_STICKY
                }
                updateMediaSession(snapshot)
                val now = System.currentTimeMillis()
                val shouldNotify = !isForegroundActive ||
                    lastNotificationMediaId != snapshot.mediaId ||
                    lastNotificationPlaying != snapshot.isPlaying ||
                    lastNotificationTitle != snapshot.title ||
                    lastNotificationSubtitle != snapshot.subtitle ||
                    (now - lastNotificationSentAtMs) >= 1_500L
                if (shouldNotify) {
                    val notification = buildNotification(snapshot)
                    promoteOrUpdateNotification(notification, snapshot.isPlaying)
                    lastNotificationMediaId = snapshot.mediaId
                    lastNotificationPlaying = snapshot.isPlaying
                    lastNotificationTitle = snapshot.title
                    lastNotificationSubtitle = snapshot.subtitle
                    lastNotificationSentAtMs = now
                }
                syncDeviceFloatingOverlay()
            }
        }
        return if (latestSnapshot?.isPlaying == true) START_STICKY else START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val snapshot = latestSnapshot
        if (snapshot?.isPlaying != true) {
            stopForegroundAndSelf()
        } else {
            updateMediaSession(snapshot)
            promoteOrUpdateNotification(buildNotification(snapshot), isPlaying = true)
            syncDeviceFloatingOverlay()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isForegroundActive = false
        overlayController?.destroy()
        overlayController = null
        mediaSession?.let { session ->
            runCatching {
                session.isActive = false
                session.release()
            }
        }
        mediaSession = null
        brandLogoBitmap = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncDeviceFloatingOverlay() {
        val snapshot = latestSnapshot
        val floatingPrefEnabled = runCatching {
            getSharedPreferences(DeviceMediaRepository.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(DeviceMediaRepository.KEY_DEVICE_FLOATING_PLAYER_ENABLED, true)
        }.getOrDefault(true)
        val hasOverlayPermission = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)
        val shouldShow = snapshot != null &&
            !snapshot.isVideo &&
            floatingPrefEnabled &&
            hasOverlayPermission &&
            (!isAppInForeground || forceShowOverlay)

        if (shouldShow && snapshot != null) {
            overlayController?.showOrUpdate(snapshot)
        } else {
            overlayController?.hide()
        }
    }

    @VisibleForTesting
    internal fun isDeviceFloatingOverlayVisibleForTest(): Boolean = overlayController?.isShowing == true

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bg_player_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.bg_player_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateMediaSession(snapshot: BackgroundPlaybackSnapshot) {
        val session = mediaSession ?: return
        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, snapshot.mediaId)
            .putString(MediaMetadata.METADATA_KEY_TITLE, snapshot.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, snapshot.subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, snapshot.durationMs.coerceAtLeast(0L))
        brandLogoBitmap?.let { art ->
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, art)
        }
        session.setMetadata(metadataBuilder.build())

        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SEEK_TO

        val stateCode = if (snapshot.isPlaying) {
            PlaybackState.STATE_PLAYING
        } else {
            PlaybackState.STATE_PAUSED
        }
        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .setState(
                stateCode,
                snapshot.positionMs.coerceAtLeast(0L),
                if (snapshot.isPlaying) 1.0f else 0f,
            )
            .build()
        session.setPlaybackState(playbackState)
    }

    @VisibleForTesting
    internal fun buildNotification(snapshot: BackgroundPlaybackSnapshot): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            REQ_CONTENT,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (!snapshot.isVideo) {
                    putExtra(EXTRA_OPEN_AUDIO_PLAYER, true)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val statusSuffix = if (snapshot.isVideo) {
            getString(R.string.bg_player_video_status)
        } else if (snapshot.isPlaying) {
            getString(R.string.bg_player_playing_status)
        } else {
            getString(R.string.bg_player_paused_status)
        }
        val artistText = snapshot.subtitle.ifBlank { getString(R.string.unknown_artist) }
        val subtitleText = "$artistText • $statusSuffix"

        val compactViews = RemoteViews(packageName, R.layout.playfi_notification_compact).also { views ->
            bindNotificationRemoteViews(
                views = views,
                snapshot = snapshot,
                subtitleText = subtitleText,
                includeCloseButton = false,
            )
        }
        val expandedViews = RemoteViews(packageName, R.layout.playfi_notification_expanded).also { views ->
            bindNotificationRemoteViews(
                views = views,
                snapshot = snapshot,
                subtitleText = subtitleText,
                includeCloseButton = true,
            )
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_playfi)
            .setLargeIcon(brandLogoBitmap)
            .setColor(ContextCompat.getColor(this, R.color.playfi_orange))
            .setContentTitle(snapshot.title)
            .setContentText(subtitleText)
            .setSubText(getString(R.string.app_name))
            .setContentIntent(contentIntent)
            .setDeleteIntent(servicePendingIntent(ACTION_STOP, REQ_DELETE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(snapshot.isPlaying)
            .setCustomContentView(compactViews)
            .setCustomBigContentView(expandedViews)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .build()
    }

    private fun bindNotificationRemoteViews(
        views: RemoteViews,
        snapshot: BackgroundPlaybackSnapshot,
        subtitleText: String,
        includeCloseButton: Boolean,
    ) {
        views.setImageViewResource(R.id.notif_artwork, R.drawable.playfi_logo)
        views.setTextViewText(R.id.notif_title, snapshot.title)
        views.setTextViewText(R.id.notif_subtitle, subtitleText)

        views.setImageViewResource(R.id.notif_btn_prev, R.drawable.ic_notif_skip_previous_selector)
        views.setOnClickPendingIntent(R.id.notif_btn_prev, servicePendingIntent(ACTION_PREVIOUS, REQ_PREV))

        val playPauseIconRes = if (snapshot.isPlaying) {
            R.drawable.ic_notif_pause_white
        } else {
            R.drawable.ic_notif_play_white
        }
        val playPauseBgRes = if (snapshot.isPlaying) {
            R.drawable.bg_notif_play_active
        } else {
            R.drawable.bg_notif_play_inactive
        }
        val playPauseDesc = getString(
            if (snapshot.isPlaying) R.string.notif_action_pause else R.string.notif_action_play,
        )
        views.setImageViewResource(R.id.notif_btn_play_pause, playPauseIconRes)
        views.setInt(R.id.notif_btn_play_pause, "setBackgroundResource", playPauseBgRes)
        views.setContentDescription(R.id.notif_btn_play_pause, playPauseDesc)
        views.setOnClickPendingIntent(
            R.id.notif_btn_play_pause,
            servicePendingIntent(ACTION_TOGGLE_PLAY_PAUSE, REQ_PLAY_PAUSE),
        )

        views.setImageViewResource(R.id.notif_btn_next, R.drawable.ic_notif_skip_next_selector)
        views.setOnClickPendingIntent(R.id.notif_btn_next, servicePendingIntent(ACTION_NEXT, REQ_NEXT))

        if (includeCloseButton) {
            views.setOnClickPendingIntent(R.id.notif_btn_close, servicePendingIntent(ACTION_STOP, REQ_STOP))
        }
    }

    private fun promoteOrUpdateNotification(notification: Notification, isPlaying: Boolean) {
        val manager = getSystemService(NotificationManager::class.java)
        if (isPlaying || !isForegroundActive) {
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                true
            }.getOrDefault(false)
            isForegroundActive = started
            if (!started) {
                runCatching { manager?.notify(NOTIFICATION_ID, notification) }
            }
        } else {
            runCatching { manager?.notify(NOTIFICATION_ID, notification) }
        }
    }

    private fun stopForegroundAndSelf() {
        isForegroundActive = false
        forceShowOverlay = false
        overlayController?.hide()
        lastNotificationMediaId = null
        lastNotificationPlaying = null
        lastNotificationTitle = null
        lastNotificationSubtitle = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        stopSelf()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlayFiPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_ID = "playfi_playback_channel"
        const val NOTIFICATION_ID = 4102

        const val EXTRA_OPEN_AUDIO_PLAYER = "com.example.playfi.EXTRA_OPEN_AUDIO_PLAYER"

        const val ACTION_UPDATE_STATE = "com.example.playfi.playback.ACTION_UPDATE_STATE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.example.playfi.playback.ACTION_TOGGLE_PLAY_PAUSE"
        const val ACTION_PREVIOUS = "com.example.playfi.playback.ACTION_PREVIOUS"
        const val ACTION_NEXT = "com.example.playfi.playback.ACTION_NEXT"
        const val ACTION_TOGGLE_SHUFFLE = "com.example.playfi.playback.ACTION_TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "com.example.playfi.playback.ACTION_CYCLE_REPEAT"
        const val ACTION_SHOW_OVERLAY = "com.example.playfi.playback.ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.example.playfi.playback.ACTION_HIDE_OVERLAY"
        const val ACTION_SYNC_OVERLAY = "com.example.playfi.playback.ACTION_SYNC_OVERLAY"
        const val ACTION_STOP = "com.example.playfi.playback.ACTION_STOP"

        private const val REQ_CONTENT = 2001
        private const val REQ_PREV = 2002
        private const val REQ_PLAY_PAUSE = 2003
        private const val REQ_NEXT = 2004
        private const val REQ_STOP = 2005
        private const val REQ_DELETE = 2006

        @Volatile
        @VisibleForTesting
        var latestSnapshot: BackgroundPlaybackSnapshot? = null
            private set

        @Volatile
        var isAppInForeground: Boolean = true
            private set

        @Volatile
        var forceShowOverlay: Boolean = false
            private set

        fun setAppInForeground(context: Context, inForeground: Boolean) {
            if (isAppInForeground == inForeground) return
            isAppInForeground = inForeground
            if (inForeground) {
                forceShowOverlay = false
            }
            val snapshot = latestSnapshot
            if (snapshot != null && !snapshot.isVideo) {
                val action = if (inForeground) ACTION_HIDE_OVERLAY else ACTION_SYNC_OVERLAY
                runCatching {
                    context.startService(
                        Intent(context, PlayFiPlaybackService::class.java).apply {
                            this.action = action
                        },
                    )
                }
            }
        }

        fun requestShowDeviceFloatingOverlay(context: Context) {
            forceShowOverlay = true
            val snapshot = latestSnapshot ?: return
            if (snapshot.isVideo) return
            val intent = Intent(context, PlayFiPlaybackService::class.java).apply {
                action = ACTION_SHOW_OVERLAY
            }
            runCatching { context.startService(intent) }
        }

        fun syncOverlayVisibility(context: Context) {
            if (latestSnapshot == null) return
            runCatching {
                context.startService(
                    Intent(context, PlayFiPlaybackService::class.java).apply {
                        action = ACTION_SYNC_OVERLAY
                    },
                )
            }
        }

        fun syncPlayback(context: Context, snapshot: BackgroundPlaybackSnapshot) {
            val previous = latestSnapshot
            latestSnapshot = snapshot
            val intent = Intent(context, PlayFiPlaybackService::class.java).apply {
                action = ACTION_UPDATE_STATE
            }
            val shouldStartForeground = snapshot.isPlaying || previous == null
            runCatching {
                if (shouldStartForeground) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stopPlaybackService(context: Context) {
            latestSnapshot = null
            forceShowOverlay = false
            runCatching {
                context.stopService(Intent(context, PlayFiPlaybackService::class.java))
            }
        }

        internal fun resetSnapshotForNewProcessInstance() {
            latestSnapshot = null
            forceShowOverlay = false
            isAppInForeground = true
        }
    }
}
