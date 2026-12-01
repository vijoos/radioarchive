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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun fmtClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d:%02d".format(total / 3600, (total % 3600) / 60, total % 60)
}

@Composable
fun NowPlayingScreen(vm: RadioViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsState()
    val np = state.nowPlaying
    val tuned = state.channels.firstOrNull { it.id == state.tunedChannelId }
    val accent = runCatching { Color(tuned?.accentRgb?.toInt() ?: 0xFFFFB300.toInt()) }
        .getOrDefault(Color(0xFFFFB300))

    Surface(color = Color(0xFF1A1206), modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header row: back + station name
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = onBack) { Text("Stations", color = Color(0xFFDCCFB6)) }
                Spacer(Modifier.width(12.dp))
                Box(Modifier.size(12.dp).background(accent, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    tuned?.name?.uppercase() ?: "NOT TUNED IN",
                    color = Color(0xFFF4E9D8),
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    letterSpacing = 3.sp
                )
            }

            if (np == null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF22190C)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(Modifier.padding(20.dp)) {
                        Text("Nothing on yet", color = Color(0xFFFFB300), fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Pick a station from the list and it will join whatever is " +
                                "on air right now, just like real radio.",
                            color = Color(0xFFDCCFB6), fontSize = 13.sp, lineHeight = 19.sp
                        )
                    }
                }
                return@Column
            }

            // Episode card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF22190C)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text(np.series, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.5.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        np.title.ifBlank { "Untitled episode" },
                        color = Color(0xFFF4E9D8),
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 27.sp
                    )
                    if (np.airDate.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text("First aired: ${np.airDate}", color = Color(0xFF9C8B70), fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(16.dp))

                    // Read-only progress line (no seek bar — this is live radio)
                    val total = np.catalogDurationMs.coerceAtLeast(1L)
                    val pos = state.positionMs.coerceIn(0L, total)
                    LinearProgressIndicator(
                        progress = { (pos.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = accent,
                        trackColor = Color(0xFF3A2C17),
                        strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(fmtClock(pos), color = Color(0xFF9C8B70), fontSize = 11.sp)
                        Text(
                            "Episode ${np.episodeIndex + 1} of ${np.episodeCount} in today's rotation",
                            color = Color(0xFF9C8B70), fontSize = 11.sp, textAlign = TextAlign.Center
                        )
                        Text(fmtClock(total), color = Color(0xFF9C8B70), fontSize = 11.sp)
                    }
                }
            }

            // Transport controls: channel down / play-pause / channel up
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { vm.previousChannel() }) {
                    Icon(Icons.Filled.SkipPrevious, "Previous station",
                        tint = Color(0xFFDCCFB6), modifier = Modifier.size(36.dp))
                }
                Spacer(Modifier.width(24.dp))
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .background(accent, CircleShape)
                        .clickableCircle { vm.playPause() },
                    contentAlignment = Alignment.Center
                ) {
                    if (state.isPreparing && !state.isPlaying) {
                        Text("…", color = Color(0xFF1A1206), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Icon(
                            if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (state.isPlaying) "Pause" else "Play",
                            tint = Color(0xFF1A1206),
                            modifier = Modifier.size(38.dp)
                        )
                    }
                }
                Spacer(Modifier.width(24.dp))
                IconButton(onClick = { vm.nextChannel() }) {
                    Icon(Icons.Filled.SkipNext, "Next station",
                        tint = Color(0xFFDCCFB6), modifier = Modifier.size(36.dp))
                }
            }

            // Restart episode
            Button(
                onClick = { vm.restartEpisode() },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF2E2210),
                    contentColor = Color(0xFFF4E9D8)
                )
            ) {
                Text("Restart this episode from the beginning")
            }

            // Sleep timer
            Text("Sleep timer", color = Color(0xFF9C8B70), fontSize = 12.sp, letterSpacing = 1.5.sp)
            var sleepChoice by remember { mutableStateOf("off") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("15", "30", "60", "episode").forEach { mode ->
                    val label = if (mode == "episode") "End of episode" else "$mode min"
                    FilterChip(
                        selected = sleepChoice == mode,
                        onClick = {
                            sleepChoice = mode
                            vm.setSleep(mode)
                        },
                        label = { Text(label, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = accent,
                            selectedLabelColor = Color(0xFF1A1206),
                            containerColor = Color(0xFF22190C),
                            labelColor = Color(0xFFDCCFB6)
                        )
                    )
                }
                FilterChip(
                    selected = sleepChoice == "off",
                    onClick = {
                        sleepChoice = "off"
                        vm.setSleep("off")
                    },
                    label = { Text("Off", fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF3A2C17),
                        selectedLabelColor = Color(0xFFF4E9D8),
                        containerColor = Color(0xFF22190C),
                        labelColor = Color(0xFFDCCFB6)
                    )
                )
            }

            // Hide this series
            OutlinedButton(
                onClick = { vm.hideSeries(np.series) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Never play “${np.series}” again", color = Color(0xFF9C8B70), fontSize = 13.sp)
            }

            // Small unobtrusive status message
            state.message?.let {
                Text(
                    it,
                    color = Color(0xFF9C8B70),
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

private fun Modifier.clickableCircle(onClick: () -> Unit): Modifier =
    this.clip(CircleShape).clickable(onClick = onClick)
