package dev.stahlnecker.diarize.app.ui

import android.content.Context
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.stahlnecker.diarize.app.service.CompanionUiState
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService
import dev.stahlnecker.diarize.core.model.RecordingDto

@Composable
fun RecordingsTab(
    state: CompanionUiState,
    wide: Boolean,
    ctx: Context,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var editingSpeakerId by remember { mutableStateOf<String?>(null) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }

    val selected = state.recordings.firstOrNull { it.id == selectedId }
        ?: if (wide) state.recordings.firstOrNull() else null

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

    confirmDeleteId?.let { delId ->
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("Delete Recording?") },
            text = { Text("This permanently deletes the audio file and transcript from this phone.") },
            confirmButton = {
                Button(
                    onClick = {
                        DiarizeForegroundService.deleteRecording(ctx, delId)
                        if (selectedId == delId) selectedId = null
                        confirmDeleteId = null
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteId = null }) { Text("Cancel") }
            },
        )
    }

    if (wide) {
        Row(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RecordingsListPane(
                recordings = state.recordings,
                selectedId = selected?.id,
                onSelect = { selectedId = it },
                modifier = Modifier.weight(0.42f).fillMaxSize(),
            )
            RecordingDetailPane(
                recording = selected,
                state = state,
                showBack = false,
                ctx = ctx,
                onBack = {},
                onSpeakerClick = { editingSpeakerId = it },
                onRequestDelete = { confirmDeleteId = it },
                modifier = Modifier.weight(0.58f).fillMaxSize(),
            )
        }
    } else {
        if (selected != null) {
            RecordingDetailPane(
                recording = selected,
                state = state,
                showBack = true,
                ctx = ctx,
                onBack = { selectedId = null },
                onSpeakerClick = { editingSpeakerId = it },
                onRequestDelete = { confirmDeleteId = it },
                modifier = Modifier.fillMaxSize().padding(16.dp),
            )
        } else {
            RecordingsListPane(
                recordings = state.recordings,
                selectedId = null,
                onSelect = { selectedId = it },
                modifier = Modifier.fillMaxSize().padding(16.dp),
            )
        }
    }
}

@Composable
private fun RecordingsListPane(
    recordings: List<RecordingDto>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Recordings (${recordings.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        if (recordings.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No recordings yet. Start one on the Live tab or from DM Cockpit.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(recordings, key = { it.id }) { rec ->
                    val isSelected = rec.id == selectedId
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onSelect(rec.id) },
                        colors = if (isSelected) {
                            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
                        } else {
                            CardDefaults.cardColors()
                        },
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(text = rec.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Text(
                                    text = rec.state.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when (rec.state) {
                                        "done" -> MaterialTheme.colorScheme.primary
                                        "recording" -> MaterialTheme.colorScheme.error
                                        "analyzing" -> MaterialTheme.colorScheme.secondary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                            Text(
                                text = "${formatDuration(rec.durationSec)} • ${rec.language.uppercase()} • ${if (rec.hasAudio) "WAV kept" else "Audio deleted"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordingDetailPane(
    recording: RecordingDto?,
    state: CompanionUiState,
    showBack: Boolean,
    ctx: Context,
    onBack: () -> Unit,
    onSpeakerClick: (String) -> Unit,
    onRequestDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (recording == null) {
            Card(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Select a recording to view its transcript.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            return
        }

        val segments = remember(recording.id, state.speakers, state.recordings, state.liveSegments.size) {
            DiarizeForegroundService.loadSegments(ctx, recording.id)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBack) {
                TextButton(onClick = onBack) { Text("← Back") }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = recording.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = "${recording.state.uppercase()} • ${formatDuration(recording.durationSec)} • ${segments.size} segments",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (recording.hasAudio && recording.state !in setOf("recording", "analyzing")) {
                Button(onClick = { DiarizeForegroundService.retranscribeRecording(ctx, recording.id) }) {
                    Text("Re-analyze (Pyannote)")
                }
                OutlinedButton(onClick = { DiarizeForegroundService.deleteRecordingAudio(ctx, recording.id) }) {
                    Text("Delete Audio")
                }
            }
            if (recording.state !in setOf("recording", "analyzing")) {
                TextButton(onClick = { onRequestDelete(recording.id) }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
            if (segments.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (recording.state == "analyzing") {
                            "Transcribing & diarizing…"
                        } else if (recording.hasAudio) {
                            "No transcript yet. Tap Re-analyze (Pyannote) to transcribe offline."
                        } else {
                            "No speech segments found."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp)) {
                    items(segments, key = { "${it.recordingId}:${it.id}" }) { seg ->
                        TranscriptSegmentRow(
                            segment = seg,
                            speakers = state.speakers,
                            onSpeakerClick = onSpeakerClick,
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                    item { Spacer(modifier = Modifier.height(12.dp)) }
                }
            }
        }
    }
}
