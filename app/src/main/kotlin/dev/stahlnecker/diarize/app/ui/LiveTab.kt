package dev.stahlnecker.diarize.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.stahlnecker.diarize.app.models.ModelManagerState
import dev.stahlnecker.diarize.app.service.CompanionUiState
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService

@Composable
fun LiveTab(
    state: CompanionUiState,
    modelState: ModelManagerState,
    ctx: Context,
    onJumpToSetup: () -> Unit,
) {
    var editingSpeakerId by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    // Auto-scroll live feed as new utterances arrive
    LaunchedEffect(state.liveSegments.size) {
        if (state.liveSegments.isNotEmpty()) {
            listState.animateScrollToItem(state.liveSegments.lastIndex)
        }
    }

    editingSpeakerId?.let { spkId ->
        SpeakerAssignDialog(
            speakerId = spkId,
            speakers = state.speakers,
            onDismiss = { editingSpeakerId = null },
            onRename = { label, notes ->
                DiarizeForegroundService.renameSpeaker(ctx, spkId, label, notes)
                editingSpeakerId = null
            },
            onMergeInto = { targetId ->
                DiarizeForegroundService.mergeSpeaker(ctx, spkId, targetId)
                editingSpeakerId = null
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Hero Record / Stop + Live Controls Card
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (state.isRecording) {
                                "REC • ${formatDuration(state.activeDurationSec)}"
                            } else {
                                "Live Session"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            fontFamily = if (state.isRecording) FontFamily.Monospace else FontFamily.Default,
                            color = if (state.isRecording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = state.activeTitle ?: if (state.serverRunning) "Ready — start here or from DM Cockpit" else "Ready to record",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.isRecording) {
                        Button(
                            onClick = { DiarizeForegroundService.stopActiveRecording(ctx) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) {
                            Text("Stop")
                        }
                    } else {
                        Button(
                            onClick = {
                                DiarizeForegroundService.startStandaloneRecording(
                                    ctx = ctx,
                                    title = null,
                                    language = state.liveLanguage,
                                )
                            },
                        ) {
                            Text("Record")
                        }
                    }
                }

                if (state.isRecording) {
                    LinearProgressIndicator(
                        progress = { state.micLevel.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                    )
                }

                state.analyzingStep?.let { step ->
                    Text(
                        text = "Analyzing: $step",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    val frac = state.analyzingFraction
                    if (frac != null) {
                        LinearProgressIndicator(progress = { frac.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(6.dp))
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("de" to "DE", "en" to "EN", "auto" to "Auto").forEach { (code, label) ->
                            FilterChip(
                                selected = state.liveLanguage == code,
                                enabled = !state.isRecording,
                                onClick = { DiarizeForegroundService.setLiveLanguage(code) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Live Text", style = MaterialTheme.typography.labelMedium)
                        Switch(
                            checked = state.liveEnabled,
                            onCheckedChange = { DiarizeForegroundService.setLiveEnabled(it) },
                        )
                    }
                }

                if (state.liveEnabled && !modelState.liveReady) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Download offline models (incl. 0.6 MB Silero VAD) for live text.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = onJumpToSetup) {
                            Text("Models")
                        }
                    }
                }

                state.errorText?.let { err ->
                    Text(text = err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Live Scrolling Transcript Feed with 1-tap Speaker Naming
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Live Transcript (${state.liveSegments.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (state.liveSegments.isNotEmpty()) {
                Text(
                    text = "Tap any speaker pill to name or merge",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (state.liveSegments.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (state.isRecording && state.liveEnabled && modelState.liveReady) {
                            "Listening for speech… utterances appear every ~3–6 s."
                        } else if (state.isRecording) {
                            "Recording WAV to archive. Live text is off."
                        } else {
                            "Tap Record (or start from DM Cockpit) to see live speech here."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    items(state.liveSegments, key = { "${it.recordingId}:${it.id}" }) { seg ->
                        TranscriptSegmentRow(
                            segment = seg,
                            speakers = state.speakers,
                            onSpeakerClick = { editingSpeakerId = it },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                    item { Spacer(modifier = Modifier.height(12.dp)) }
                }
            }
        }
    }
}
