package app.lore

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder

// Foreground service that keeps the process alive while the screen is off and exposes the lesson
// as a media session: lock-screen controls, notification buttons and headphone / Bluetooth buttons.
// The audio itself is played by Playback.player; this class only shows it and forwards commands.
class PlaybackService : Service() {
    private var session: MediaSession? = null
    private var foreground = false

    companion object {
        private const val CHANNEL = "playback"
        private const val ID = 7
        private const val BACK10 = "app.lore.BACK10"
        private const val FWD10 = "app.lore.FWD10"
        private const val PREV = "app.lore.PREV"
        private const val NEXT = "app.lore.NEXT"
        private const val TOGGLE = "app.lore.TOGGLE"
    }

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() { Playback.play(this@PlaybackService) }
        override fun onPause() { Playback.pause() }
        override fun onStop() { Playback.pause() }
        override fun onSkipToNext() { Playback.line(1) }
        override fun onSkipToPrevious() { Playback.line(-1) }
        override fun onSeekTo(pos: Long) { Playback.seek(pos.toInt()) }
        override fun onFastForward() { Playback.skip(10000) }
        override fun onRewind() { Playback.skip(-10000) }
        override fun onCustomAction(action: String, extras: Bundle?) {
            if (action == BACK10) Playback.skip(-10000) else if (action == FWD10) Playback.skip(10000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        Playback.service = this
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        session = MediaSession(this, "Lore Companion").apply {
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setCallback(callback)
            packageManager.getLaunchIntentForPackage(packageName)?.let {
                setSessionActivity(PendingIntent.getActivity(this@PlaybackService, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            isActive = true
        }
    }

    // started when playback begins, and again by each notification button
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            TOGGLE -> if (Playback.playing) Playback.pause() else Playback.play(this)
            BACK10 -> Playback.skip(-10000)
            FWD10 -> Playback.skip(10000)
            PREV -> Playback.line(-1)
            NEXT -> Playback.line(1)
        }
        update()
        if (Playback.player == null) shutdown()
        return START_NOT_STICKY
    }

    // closing the app from the recent-apps list closes the lesson too
    override fun onTaskRemoved(rootIntent: Intent?) {
        Playback.release()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (Playback.service === this) Playback.service = null
        session?.isActive = false
        session?.release()
        session = null
        super.onDestroy()
    }

    fun shutdown() {
        if (Playback.service === this) Playback.service = null   // a lesson opened right now gets a fresh service
        foreground = false
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // lock-screen state: playing or paused, where we are, which buttons exist
    fun sync() {
        val s = session ?: return
        val playing = Playback.playing
        val state = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                Playback.position.toLong(), if (playing) Playback.speed else 0f)
            .addCustomAction(PlaybackState.CustomAction.Builder(BACK10, "Back 10 seconds", R.drawable.ic_back10).build())
            .addCustomAction(PlaybackState.CustomAction.Builder(FWD10, "Forward 10 seconds", R.drawable.ic_fwd10).build())
            .build()
        s.setPlaybackState(state)
    }

    // title, length and the notification: call when the lesson or the playing / paused state changes
    fun update() {
        val s = session ?: return
        s.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, Playback.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, Playback.subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, Playback.duration.toLong()).build())
        sync()
        val n = notification()
        if (!foreground) {
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, 2)   // 2 = foregroundServiceType mediaPlayback
                else startForeground(ID, n)
                foreground = true
            } catch (e: Exception) { /* not allowed right now: playback goes on, only the notification is missing */ }
        } else getSystemService(NotificationManager::class.java).notify(ID, n)
    }

    private fun command(action: String, code: Int) = PendingIntent.getService(this, code,
        Intent(this, PlaybackService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(icon: Int, name: String, command: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(this, icon), name, command).build()

    @Suppress("DEPRECATION")
    private fun notification(): Notification {
        val playing = Playback.playing
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(Playback.title.ifEmpty { "Lore Companion" })
            .setContentText(Playback.subtitle)
            .setOnlyAlertOnce(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .addAction(action(R.drawable.ic_back10, "Back 10 seconds", command(BACK10, 1)))
            .addAction(action(R.drawable.ic_prev, "Previous line", command(PREV, 2)))
            .addAction(action(if (playing) R.drawable.ic_pause else R.drawable.ic_play, if (playing) "Pause" else "Play", command(TOGGLE, 3)))
            .addAction(action(R.drawable.ic_next, "Next line", command(NEXT, 4)))
            .addAction(action(R.drawable.ic_fwd10, "Forward 10 seconds", command(FWD10, 5)))
            .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(1, 2, 3))
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            b.setContentIntent(PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return b.build()
    }
}
