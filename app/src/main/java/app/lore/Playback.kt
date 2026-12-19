package app.lore

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager

// One audio waiting in the "Play all" queue: the file, the playlist folder tree it lives in, and its folder path
class QueueItem(val audio: Doc, val tree: Uri, val folder: List<Pair<String, String>>)

// The one MediaPlayer of the app and everything around it that has to survive the screen turning off:
// audio focus, "headphones unplugged", speed, and the link to the foreground service that shows the
// lock-screen / notification controls and receives headphone buttons. The lesson screen only draws it.
object Playback {
    var player: MediaPlayer? = null
    var service: PlaybackService? = null
    var title = ""
    var subtitle = ""
    var speed = 1f
    // set by the open lesson screen: jump to the previous (-1) or next (1) line; false if it can't
    var stepLine: ((Int) -> Boolean)? = null

    // "Play all" (Playlist tab): the audios in the order they play, which one is playing, and how many times
    // each one plays before the queue moves on. Kept here so it survives the screen turning off.
    var queue: List<QueueItem>? = null
    var queueAt = 0
    var random = false
    var times = 1
    var crashHooked = false                                 // the crash reporter is installed once per process
    var round = 1                                           // which of those plays the current audio is on

    private var app: Context? = null
    private var resumeOnGain = false
    private var noisy: BroadcastReceiver? = null
    private var focus: AudioFocusRequest? = null
    private var hold: PowerManager.WakeLock? = null

    val playing get() = try { player?.isPlaying == true } catch (e: IllegalStateException) { false }
    val position get() = try { player?.currentPosition ?: 0 } catch (e: IllegalStateException) { 0 }
    val duration get() = try { player?.duration ?: 0 } catch (e: IllegalStateException) { 0 }

    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private fun audio() = app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> pause()
            // a call, a navigation prompt: pause, and carry on when it is over
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                if (playing) { pause(abandon = false); resumeOnGain = true }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnGain) { resumeOnGain = false; app?.let { play(it) } }
        }
    }

    @Suppress("DEPRECATION")
    private fun takeFocus(): Boolean {
        val am = audio() ?: return true
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val r = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(focusListener).build().also { focus = it }
            am.requestAudioFocus(r)
        } else am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun dropFocus() {
        val am = audio() ?: return
        if (Build.VERSION.SDK_INT >= 26) focus?.let { am.abandonAudioFocusRequest(it) } else am.abandonAudioFocus(focusListener)
    }

    // unplugging the headphones must not blast the lesson out of the speaker
    private fun watchNoisy() {
        val c = app ?: return
        if (noisy != null) return
        noisy = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { if (playing) pause() }
        }
        c.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    private fun unwatchNoisy() {
        val n = noisy ?: return
        noisy = null
        try { app?.unregisterReceiver(n) } catch (e: IllegalArgumentException) { }
    }

    fun applySpeed() {
        try { player?.let { it.playbackParams = it.playbackParams.setSpeed(speed) } } catch (e: Exception) { }
    }

    fun play(ctx: Context): Boolean {
        val p = player ?: return false
        app = ctx.applicationContext
        if (!takeFocus()) return false
        try { p.start(); applySpeed() } catch (e: IllegalStateException) { return false }
        resumeOnGain = false
        watchNoisy()
        val s = service
        if (s != null) s.update() else start(ctx)
        return true
    }

    fun pause(abandon: Boolean = true) {
        try { player?.pause() } catch (e: IllegalStateException) { }
        resumeOnGain = false
        unwatchNoisy()
        if (abandon) dropFocus()
        service?.update()
    }

    // the lesson reached its end by itself
    fun ended() { resumeOnGain = false; unwatchNoisy(); service?.update() }

    fun seek(ms: Int) {
        try { player?.seekTo(ms.coerceIn(0, maxOf(duration, 0))) } catch (e: IllegalStateException) { }
        service?.sync()
    }

    fun skip(ms: Int) = seek(position + ms)

    // headphone / lock-screen next and previous: a line when the lesson has timed lines, else 10 seconds
    fun line(d: Int) { if (stepLine?.invoke(d) != true) skip(d * 10000) }

    // new lesson in the same player slot: the service (and its notification) stays alive in between,
    // which is what lets a playlist move to the next episode while the screen is off
    fun drop() {
        val p = player
        player = null
        try { p?.release() } catch (e: Exception) { }
        stepLine = null
    }

    fun release() {
        queue = null
        resumeOnGain = false
        unwatchNoisy()
        dropFocus()
        drop()
        val s = service
        if (s != null) s.shutdown() else app?.let { it.stopService(Intent(it, PlaybackService::class.java)) }
    }

    // keep the CPU awake for the short gap between one episode ending and the next starting
    @Suppress("DEPRECATION")
    fun stayAwake(ctx: Context) {
        val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val w = hold ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lore:advance").also { hold = it }
        w.acquire(15000)
    }

    private fun start(ctx: Context) {
        val i = Intent(ctx.applicationContext, PlaybackService::class.java)
        if (Build.VERSION.SDK_INT >= 26) ctx.applicationContext.startForegroundService(i) else ctx.applicationContext.startService(i)
    }
}
