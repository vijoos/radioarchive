package com.oldradio.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.oldradio.app.data.Channel

private val Ink = Color(0xFF1A1206)
private val Paper = Color(0xFFF4E9D8)
private val PaperDim = Color(0xFFDCCFB6)
private val Amber = Color(0xFFFFB300)

@Composable
fun ChannelListScreen(
    vm: RadioViewModel,
    onOpenNowPlaying: () -> Unit
) {
    val state by vm.state.collectAsState()

    Surface(color = Ink, modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .background(Color(0xFF4CAF50), CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "Always on air",
                    color = PaperDim,
                    fontSize = 13.sp,
                    letterSpacing = 2.sp
                )
            }

            if (!state.catalogLoaded) {
                EmptyOrErrorCard(
                    title = "No programme schedule found",
                    body = "The catalog was not bundled with this build. Run the " +
                        "\u201CBuild catalog\u201D GitHub action once, then rebuild the app."
                )
                return@Column
            }

            LazyColumn(
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, bottom = 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(state.channels, key = { it.id }) { channel ->
                    ChannelCard(
                        channel = channel,
                        isTuned = channel.id == state.tunedChannelId,
                        isPlayingHere = channel.id == state.tunedChannelId && state.isPlaying,
                        onClick = {
                            vm.tune(channel.id)
                            onOpenNowPlaying()
                        }
                    )
                }
                item {
                    state.generatedAtUtc?.let {
                        Text(
                            "Schedule built: $it",
                            color = Color(0xFF6E5F49),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelCard(
    channel: Channel,
    isTuned: Boolean,
    isPlayingHere: Boolean,
    onClick: () -> Unit
) {
    val accentColor = runCatching { Color(channel.accentRgb.toInt()) }.getOrDefault(Amber)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isTuned) Color(0xFF2A1F10) else Color(0xFF22190C)
        )
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(accentColor, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    channel.name.take(1),
                    color = Ink,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    channel.name,
                    color = Paper,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    channel.tagline.ifBlank { "${channel.episodes.size} episodes in rotation" },
                    color = PaperDim,
                    fontSize = 12.sp
                )
            }
            if (isPlayingHere) {
                Text("ON AIR", color = accentColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            } else if (isTuned) {
                Text("PAUSED", color = PaperDim, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun EmptyOrErrorCard(title: String, body: String) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF22190C))
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(title, color = Amber, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(body, color = PaperDim, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}
