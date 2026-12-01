package com.oldradio.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.viewmodel.compose.viewModel
import com.oldradio.app.ui.ChannelListScreen
import com.oldradio.app.ui.NowPlayingScreen
import com.oldradio.app.ui.RadioViewModel

class MainActivity : ComponentActivity() {

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* ignore */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Start (or bind to) the radio service so playback survives and the
        // lock-screen controls appear as soon as the user taps a station.
        startService(android.content.Intent(this, com.oldradio.app.radio.RadioService::class.java))

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF1A1206)
                ) {
                    val vm: RadioViewModel = viewModel()
                    var showNowPlaying by remember { mutableStateOf(false) }
                    if (showNowPlaying) {
                        NowPlayingScreen(vm, onBack = { showNowPlaying = false })
                    } else {
                        ChannelListScreen(vm, onOpenNowPlaying = { showNowPlaying = true })
                    }
                }
            }
        }
    }
}
