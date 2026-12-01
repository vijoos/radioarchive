package com.oldradio.app.radio

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.oldradio.app.MainActivity
import com.oldradio.app.Prefs

/**
 * Background playback service. Owns the single ExoPlayer instance, shows the
 * media notification (lock-screen controls) and hosts [RadioScheduler], which
 * implements the "virtual live radio" logic: join mid-episode, advance by
 * index when an episode ends, preload the next one.
 *
 * Media3 maps the notification's previous/next buttons onto channel
 * down/up inside RadioScheduler.onMediaButtonEvent.
 */
class RadioService : MediaSessionService() {

    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    var scheduler: RadioScheduler? = null
        private set

    override fun onCreate() {
        super.onCreate()

        // Buffer enough ahead that the next episode starts seamlessly.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,   // min buffer
                60_000,   // max buffer
                12_000,   // playback start target
                20_000    // rebuffer target
            )
            .build()

        val newPlayer = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true) // pauses when headphones unplug
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        val prefs = Prefs.get(this)
        val sched = RadioScheduler(applicationContext, newPlayer, prefs)
        newPlayer.addListener(sched)
        sched.start()

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val newSession = MediaSession.Builder(this, newPlayer)
            .setSessionActivity(sessionActivityIntent)
            .setCallback(sched) // custom commands + media button routing
            .build()

        player = newPlayer
        session = newSession
        scheduler = sched
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        session

    /** Keep playing when the last UI controller disconnects. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        if (p == null || !p.playWhenReady || p.mediaItem == null) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        session?.run {
            release()
            session = null
        }
        scheduler?.stop()
        scheduler = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
