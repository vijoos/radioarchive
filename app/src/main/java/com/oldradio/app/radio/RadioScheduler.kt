package com.oldradio.app.radio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.oldradio.app.Prefs
import com.oldradio.app.data.CatalogRepository
import com.oldradio.app.data.Channel

/**
 * The brain of the virtual radio. One instance lives inside RadioService and
 * drives the ExoPlayer like a station that never stops:
 *
 *  - tune(channelId) computes (now - epoch) mod playlistLength and starts
 *    playing mid-episode at the right offset;
 *  - when an episode ends we advance BY INDEX (never by wall clock), so drift
 *    between real stream length and catalog length is harmless;
 *  - if the played item's real duration differs from the catalog value by
 *    more than [DURATION_TRUST_MS], we also trust the player and move on;
 *  - the next episode is preloaded via MediaPlaylistManager-less manual
 *    handling: we queue it immediately after the current item so ExoPlayer
 *    buffers it ahead of time;
 *  - one retry on stream error, then skip to the next episode with a message.
 *
 * UI state is exposed through [RadioStateHolder] (a plain singleton), because
 * the ViewModel talks to the service through a MediaController and simple
 * values are easier to keep in one shared object.
 */
class RadioScheduler(
    private val context: Context,
    private val player: Player,
    private val prefs: Prefs
) : Player.Listener, MediaSession.Callback {

    companion object {
        /** Commands sent by the app UI to this service-owned session. */
        val COMMAND_TUNE = SessionCommand("com.oldradio.app.TUNE", android.os.Bundle.EMPTY)
        val COMMAND_RESTART = SessionCommand("com.oldradio.app.RESTART", android.os.Bundle.EMPTY)
        val COMMAND_SLEEP = SessionCommand("com.oldradio.app.SLEEP", android.os.Bundle.EMPTY)
        val COMMAND_HIDE_SERIES = SessionCommand("com.oldradio.app.HIDE_SERIES", android.os.Bundle.EMPTY)

        /** Real-vs-catalog duration difference beyond which we trust the player. */
        const val DURATION_TRUST_MS = 8_000L

        /**
         * The scheduler runs on the main looper inside the service process;
         * MediaController callbacks arrive on a background executor, so every
         * ExoPlayer mutation is posted through this helper.
         */
        private inline fun onMain(handler: Handler, crossinline block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post { block() }
        }
    }

    // ------------------------------------------------------------------
    // Catalog & schedule state
    // ------------------------------------------------------------------
    @Volatile private var channels: List<Channel> = emptyList()
    private var tuned: Channel? = null
    private var currentIndex: Int = -1
    private var loadRetryCount: Int = 0
    private var lastCatalogDurationMs: Long = 0L

    // Sleep timer
    private enum class SleepMode { OFF, MINUTES, END_OF_EPISODE }
    private var sleepMode: SleepMode = SleepMode.OFF
    private var sleepDeadlineElapsed: Long = 0L // SystemClock.elapsedRealtime base

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            publishProgress()
            checkSleep()
            handler.postDelayed(this, 1_000L)
        }
    }

    fun start() {
        // Loading the asset catalog is fast but still IO — do it off-main.
        Thread {
            val result = CatalogRepository.load(context)
            handler.post {
                channels = result.channels
                RadioStateHolder.setCatalogLoaded(result.channels, result.generatedAtUtc)
                // Restore the last tuned station (paused — user taps play).
                prefs.resolveLastChannel(channels)?.let { ch ->
                    RadioStateHolder.tunedChannelId = ch.id
                    prepareTunedButPaused(ch)
                }
            }
        }.start()
        handler.post(ticker)
    }

    fun stop() {
        handler.removeCallbacks(ticker)
    }

    // ------------------------------------------------------------------
    // Tuning
    // ------------------------------------------------------------------

    /** Tune to a channel and start playing at the correct live position. */
    private fun tune(channelId: String) {
        val ch = channels.firstOrNull { it.id == channelId } ?: return
        tuned = ch
        prefs.lastChannelId = ch.id
        RadioStateHolder.tunedChannelId = ch.id
        RadioStateHolder.clearMessage()
        loadRetryCount = 0
        clearSleep()

        val ph = ch.playheadAt(System.currentTimeMillis())
        beginEpisode(ch, ph.episodeIndex, ph.offsetMs, autoplay = true)
    }

    /** Prepare the restored channel without stealing audio focus on launch. */
    private fun prepareTunedButPaused(ch: Channel) {
        tuned = ch
        loadRetryCount = 0
        val ph = ch.playheadAt(System.currentTimeMillis())
        beginEpisode(ch, ph.episodeIndex, ph.offsetMs, autoplay = false)
    }

    private fun beginEpisode(ch: Channel, index: Int, offsetMs: Long, autoplay: Boolean) {
        if (ch.episodes.isEmpty()) {
            RadioStateHolder.setMessage("This station has no episodes yet.")
            return
        }
        val safeIndex = index.mod(ch.episodes.size)
        currentIndex = safeIndex
        val ep = ch.episodes[safeIndex]
        lastCatalogDurationMs = (ep.durationSeconds * 1000).toLong()

        val item = MediaItem.Builder()
            .setMediaId("${ch.id}#${ep.index}")
            .setUri(ep.streamUrl())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(ep.title)
                    .setArtist(ep.series)
                    .setAlbumTitle(ch.name)
                    .setExtras(mapOf("air_date" to ep.airDate))
                    .build()
            )
            .build()

        player.setMediaItem(item)
        player.seekTo(offsetMs.coerceIn(0L, maxOf(0L, lastCatalogDurationMs - 1_000L)))
        player.prepare()
        // Preload the following episode too, so the handoff is seamless.
        queueNext(ch, safeIndex + 1)
        player.playWhenReady = autoplay
    }

    /** Append the upcoming episode as the next media item (preload buffer). */
    private fun queueNext(ch: Channel, index: Int) {
        if (ch.episodes.isEmpty()) return
        val ep = ch.episodes[index.mod(ch.episodes.size)]
        val next = MediaItem.Builder()
            .setMediaId("${ch.id}#${ep.index}")
            .setUri(ep.streamUrl())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(ep.title)
                    .setArtist(ep.series)
                    .setAlbumTitle(ch.name)
                    .build()
            )
            .build()
        player.addMediaItem(next)
    }

    /** Called when the current item finished OR when we decide to skip. */
    private fun advance(reason: SkipReason) {
        val ch = tuned ?: return
        if (ch.episodes.isEmpty()) return
        when (reason) {
            SkipReason.NATURAL_END -> {
                // Keep the queued next item; trim the finished one away.
                if (player.mediaItemCount > 1) {
                    player.removeMediaItem(0)
                } else {
                    val idx = (currentIndex + 1).mod(ch.episodes.size)
                    beginEpisode(ch, idx, 0L, autoplay = true)
                    return
                }
                currentIndex = (currentIndex + 1).mod(ch.episodes.size)
            }
            SkipReason.ERROR -> {
                val idx = (currentIndex + 1).mod(ch.episodes.size)
                beginEpisode(ch, idx, 0L, autoplay = true)
                RadioStateHolder.setMessage("Problem with that episode — moved on to the next one.")
                return
            }
            SkipReason.TRUST_PLAYER -> {
                val idx = (currentIndex + 1).mod(ch.episodes.size)
                beginEpisode(ch, idx, 0L, autoplay = true)
                return
            }
        }
        // After natural end: make sure exactly [current, next] remain queued.
        while (player.mediaItemCount < 2) {
            queueNext(ch, currentIndex + player.mediaItemCount)
        }
        loadRetryCount = 0
    }

    private enum class SkipReason { NATURAL_END, ERROR, TRUST_PLAYER }

    private fun restartEpisode() {
        val ch = tuned ?: return
        if (currentIndex < 0) return
        beginEpisode(ch, currentIndex, 0L, autoplay = true)
        RadioStateHolder.setMessage("Restarted this episode.")
    }

    private fun stepChannel(delta: Int) {
        if (channels.isEmpty()) return
        val cur = tuned?.let { channels.indexOf(it) } ?: -1
        val next = ((if (cur < 0) 0 else cur) + delta).mod(channels.size)
        tune(channels[next].id)
    }

    // ------------------------------------------------------------------
    // Sleep timer
    // ------------------------------------------------------------------

    /** mode: "off" | "15" | "30" | "60" | "episode" */
    private fun setSleep(mode: String) {
        when (mode) {
            "15", "30", "60" -> {
                sleepMode = SleepMode.MINUTES
                sleepDeadlineElapsed =
                    SystemClock.elapsedRealtime() + mode.toLong() * 60_000L
                RadioStateHolder.setMessage("Sleeping in $mode minutes.")
            }
            "episode" -> {
                sleepMode = SleepMode.END_OF_EPISODE
                RadioStateHolder.setMessage("Sleeping at the end of this episode.")
            }
            else -> {
                clearSleep()
                RadioStateHolder.setMessage("Sleep timer cancelled.")
            }
        }
    }

    private fun clearSleep() {
        sleepMode = SleepMode.OFF
        sleepDeadlineElapsed = 0L
    }

    private fun checkSleep() {
        when (sleepMode) {
            SleepMode.MINUTES ->
                if (SystemClock.elapsedRealtime() >= sleepDeadlineElapsed) {
                    player.pause()
                    clearSleep()
                    RadioStateHolder.setMessage("Goodnight — playback stopped.")
                }
            SleepMode.END_OF_EPISODE -> {} // handled in onMediaItemTransition
            SleepMode.OFF -> {}
        }
    }

    // ------------------------------------------------------------------
    // Player.Listener
    // ------------------------------------------------------------------

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val ch = tuned ?: return
        if (mediaItem == null) return
        when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> {
                if (sleepMode == SleepMode.END_OF_EPISODE) {
                    // Stop at the boundary: rewind the new item to its start
                    // then pause, so resuming plays it from the beginning.
                    player.seekTo(0, 0L)
                    player.pause()
                    clearSleep()
                    RadioStateHolder.setMessage("Goodnight — stopped at the end of the episode.")
                    currentIndex = parseEpisodeIndex(mediaItem)
                    publishNowPlaying(ch, mediaItem)
                    return
                }
                currentIndex = parseEpisodeIndex(mediaItem)
                lastCatalogDurationMs =
                    ch.episodes.getOrNull(currentIndex)?.let {
                        (it.durationSeconds * 1000).toLong()
                    } ?: 0L
                // Keep exactly two items queued: now playing + preload.
                while (player.mediaItemCount > 2) player.removeMediaItem(player.mediaItemCount - 1)
                if (player.mediaItemCount < 2) queueNext(ch, currentIndex + 1)
                publishNowPlaying(ch, mediaItem)
            }
            else -> {
                currentIndex = parseEpisodeIndex(mediaItem)
                publishNowPlaying(ch, mediaItem)
            }
        }
    }

    private fun parseEpisodeIndex(item: MediaItem): Int =
        item.mediaId.substringAfterLast('#').toIntOrNull() ?: currentIndex

    private fun publishNowPlaying(ch: Channel, item: MediaItem) {
        val md = item.mediaMetadata
        val ep = ch.episodes.getOrNull(currentIndex)
        RadioStateHolder.nowPlaying = NowPlayingInfo(
            channelName = ch.name,
            series = md.artist?.toString() ?: ep?.series ?: "",
            title = md.title?.toString() ?: ep?.title ?: "",
            airDate = ep?.airDate ?: "",
            episodeIndex = currentIndex,
            episodeCount = ch.episodes.size,
            catalogDurationMs = (ep?.durationSeconds?.times(1000))?.toLong() ?: 0L
        )
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val ch = tuned ?: return
        when (playbackState) {
            Player.STATE_ENDED -> advance(SkipReason.NATURAL_END)
            Player.STATE_READY -> {
                RadioStateHolder.isPreparing = false
                RadioStateHolder.isPlaying = player.isPlaying
                // Trust the player over the catalog for total length: if the
                // real duration differs a lot, let the shorter/longer stream
                // end naturally and continue by index.
                val real = if (player.duration > 0) player.duration else C.TIME_UNSET
                if (real != C.TIME_UNSET &&
                    lastCatalogDurationMs > 0 &&
                    kotlin.math.abs(real - player.currentPosition - lastCatalogDurationMs) > DURATION_TRUST_MS
                ) {
                    RadioStateHolder.nowPlaying =
                        RadioStateHolder.nowPlaying?.copy(catalogDurationMs = player.currentPosition + real)
                }
            }
            Player.STATE_BUFFERING -> RadioStateHolder.isPreparing = true
            Player.STATE_IDLE -> {}
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        RadioStateHolder.isPlaying = isPlaying
    }

    override fun onPlayerError(error: PlaybackException) {
        if (loadRetryCount < 1) {
            loadRetryCount++
            RadioStateHolder.setMessage("Connection hiccup — trying again…")
            handler.postDelayed({
                player.prepare()
                player.playWhenReady = true
            }, 2_000L)
        } else {
            loadRetryCount = 0
            advance(SkipReason.ERROR)
        }
    }

    private fun publishProgress() {
        val np = RadioStateHolder.nowPlaying ?: return
        val pos = player.currentPosition.coerceAtLeast(0L)
        RadioStateHolder.positionMs = pos
        RadioStateHolder.isPlaying = player.isPlaying
        // Safety net: if the player thinks it still has lots of time left but
        // the catalog says the episode ended long ago, don't force anything —
        // we simply follow the player (design rule: trust the player).
        if (np.catalogDurationMs in 1 until pos) {
            // past catalog end but stream continues: allowed, no action.
        }
    }

    // ------------------------------------------------------------------
    // MediaSession.Callback — custom commands from the UI controller
    // ------------------------------------------------------------------

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo
    ): MediaSession.ConnectionResult {
        val available = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(
                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(COMMAND_TUNE)
                    .add(COMMAND_RESTART)
                    .add(COMMAND_SLEEP)
                    .add(COMMAND_HIDE_SERIES)
                    .build()
            )
            .build()
        return available
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: android.os.Bundle
    ): ListenableFuture<SessionResult> {
        handler.post {
            when (customCommand.customAction) {
                COMMAND_TUNE.customAction ->
                    args.getString("channel_id")?.let { tune(it) }
                COMMAND_RESTART.customAction -> restartEpisode()
                COMMAND_SLEEP.customAction ->
                    setSleep(args.getString("mode") ?: "off")
                COMMAND_HIDE_SERIES.customAction -> {
                    val name = args.getString("series") ?: return@post
                    prefs.hideSeries(name)
                    RadioStateHolder.setMessage("Hiding “$name” from all stations.")
                }
            }
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }
}

/** What the now-playing screen shows. */
data class NowPlayingInfo(
    val channelName: String,
    val series: String,
    val title: String,
    val airDate: String,
    val episodeIndex: Int,
    val episodeCount: Int,
    val catalogDurationMs: Long
)

/**
 * Process-wide snapshot written by [RadioScheduler] and read by the UI
 * ViewModel. Deliberately trivial — no threading cleverness beyond volatile.
 */
object RadioStateHolder {
    @Volatile var tunedChannelId: String? = null
    @Volatile var nowPlaying: NowPlayingInfo? = null
    @Volatile var isPlaying: Boolean = false
    @Volatile var isPreparing: Boolean = false
    @Volatile var positionMs: Long = 0L
    @Volatile var channelsLoaded: List<Channel> = emptyList()
    @Volatile var generatedAtUtc: String? = null

    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners += l } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners -= l } }
    private fun notifyChange() {
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach { it() }
    }

    var message: String? = null
        private set

    fun setMessage(text: String) {
        message = text
        notifyChange()
    }

    fun clearMessage() {
        message = null
        notifyChange()
    }

    fun setCatalogLoaded(channels: List<Channel>, generated: String?) {
        channelsLoaded = channels
        generatedAtUtc = generated
        notifyChange()
    }
}
