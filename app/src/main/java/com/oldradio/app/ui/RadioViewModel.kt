package com.oldradio.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.ComponentName
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import com.oldradio.app.Prefs
import com.oldradio.app.data.Channel
import com.oldradio.app.radio.RadioScheduler
import com.oldradio.app.radio.RadioStateHolder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class UiState(
    val channels: List<Channel> = emptyList(),
    val hiddenSeries: Set<String> = emptySet(),
    val tunedChannelId: String? = null,
    val nowPlaying: com.oldradio.app.radio.NowPlayingInfo? = null,
    val isPlaying: Boolean = false,
    val isPreparing: Boolean = false,
    val positionMs: Long = 0L,
    val message: String? = null,
    val catalogLoaded: Boolean = false,
    val generatedAtUtc: String? = null
)

/**
 * Bridges the UI to RadioService. All radio actions go through a
 * MediaController (custom SessionCommands); playback state is polled from
 * RadioStateHolder every second, which also drives the progress line.
 */
class RadioViewModel(appContext: Context) : ViewModel() {

    private val app = appContext.applicationContext
    private val prefs = Prefs.get(app)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var controller: MediaController? = null

    init {
        connectController()
        viewModelScope.launch {
            while (true) {
                refresh()
                delay(1_000L)
            }
        }
    }

    private fun connectController() {
        if (controller != null) return
        val token = androidx.media3.session.SessionToken(
            app,
            ComponentName(app, "com.oldradio.app.radio.RadioService")
        )
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            runCatching {
                controller = future.get()
            }
        }, directExecutor())
    }

    private fun directExecutor() =
        com.google.common.util.concurrent.MoreExecutors.directExecutor()

    private fun refresh() {
        val hidden = prefs.hiddenSeries()
        _state.value = _state.value.copy(
            channels = RadioStateHolder.channelsLoaded,
            hiddenSeries = hidden,
            tunedChannelId = RadioStateHolder.tunedChannelId,
            nowPlaying = RadioStateHolder.nowPlaying,
            isPlaying = RadioStateHolder.isPlaying,
            isPreparing = RadioStateHolder.isPreparing,
            positionMs = RadioStateHolder.positionMs,
            message = RadioStateHolder.message,
            catalogLoaded = RadioStateHolder.channelsLoaded.isNotEmpty(),
            generatedAtUtc = RadioStateHolder.generatedAtUtc
        )
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    fun tune(channelId: String) {
        send(RadioScheduler.COMMAND_TUNE) { putString("channel_id", channelId) }
    }

    fun restartEpisode() {
        send(RadioScheduler.COMMAND_RESTART) {}
    }

    /** mode: "off" | "15" | "30" | "60" | "episode" */
    fun setSleep(mode: String) {
        send(RadioScheduler.COMMAND_SLEEP) { putString("mode", mode) }
    }

    fun hideSeries(name: String) {
        send(RadioScheduler.COMMAND_HIDE_SERIES) { putString("series", name) }
        refresh()
    }

    fun playPause() {
        val c = controller ?: return
        if (c.isPlaying || c.playWhenReady) c.pause() else c.play()
    }

    fun nextChannel() {
        val s = _state.value
        val idx = s.channels.indexOfFirst { it.id == s.tunedChannelId }
        val next = s.channels.getOrNull(((if (idx < 0) -1 else idx) + 1) % maxOf(1, s.channels.size))
        next?.let { tune(it.id) }
    }

    fun previousChannel() {
        val s = _state.value
        val idx = s.channels.indexOfFirst { it.id == s.tunedChannelId }
        val prev = s.channels.getOrNull(((if (idx < 0) 0 else idx) - 1 + s.channels.size) % maxOf(1, s.channels.size))
        prev?.let { tune(it.id) }
    }

    private fun send(cmd: SessionCommand, build: android.os.Bundle.() -> Unit) {
        connectController()
        val c = controller ?: return
        val bundle = android.os.Bundle().apply(build)
        c.sendCustomCommand(cmd, bundle)
            .addListener({
                runCatching {
                    val result = (it as ListenableFuture<SessionResult>).get()
                    if (result.resultCode != SessionError.RESULT_ERROR &&
                        result.resultCode != SessionResult.RESULT_SUCCESS
                    ) {
                        // Non-fatal; scheduler messages surface in state.
                    }
                }
            }, directExecutor())
    }

    override fun onCleared() {
        controller?.release()
        controller = null
        super.onCleared()
    }
}
