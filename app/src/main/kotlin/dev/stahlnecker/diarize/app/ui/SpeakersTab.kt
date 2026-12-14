package dev.stahlnecker.diarize.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.stahlnecker.diarize.app.service.CompanionUiState
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService

@Composable
fun SpeakersTab(
    state: CompanionUiState,
    ctx: Context,
) {
    var editingSpeakerId by remember { mutableStateOf<String?>(null) }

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
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Speakers (${state.speakers.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Voice profiles persist across sessions. Tap any speaker to rename or merge duplicate voices.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.speakers.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No speakers detected yet. Record a session with live transcription or run Pyannote analysis.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.speakers, key = { it.id }) { sp ->
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { editingSpeakerId = sp.id },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(speakerColor(sp.id)))
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = speakerDisplayName(sp.id, state.speakers),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${sp.segmentCount} lines • ${formatDuration(sp.speechSec)} • ${sp.recordingCount} sessions",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    sp.notes?.let { n ->
                                        Text(
                                            text = n,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.tertiary,
                                        )
                                    }
                                }
                            }
                            OutlinedButton(onClick = { editingSpeakerId = sp.id }) {
                                Text("Edit")
                            }
                        }
                    }
                }
            }
        }
    }
}
