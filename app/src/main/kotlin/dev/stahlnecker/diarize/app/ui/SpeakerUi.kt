package dev.stahlnecker.diarize.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.stahlnecker.diarize.core.model.SpeakerDto
import dev.stahlnecker.diarize.core.model.StoredSegment
import java.util.Locale
import kotlin.math.abs

private val SpeakerPalette = listOf(
    Color(0xFF64B5F6), // Sky
    Color(0xFFFFB74D), // Amber
    Color(0xFF81C784), // Emerald
    Color(0xFFBA68C8), // Orchid
    Color(0xFFE57373), // Coral
    Color(0xFF4DD0E1), // Cyan
    Color(0xFFDCE775), // Lime
    Color(0xFFF06292), // Rose
)

fun speakerColor(speakerId: String): Color =
    SpeakerPalette[abs(speakerId.hashCode()) % SpeakerPalette.size]

fun speakerDisplayName(speakerId: String, speakers: List<SpeakerDto>): String {
    val idx = speakers.indexOfFirst { it.id == speakerId }
    val sp = speakers.getOrNull(idx)
    if (!sp?.label.isNullOrBlank()) return sp!!.label!!
    return if (idx >= 0) "Speaker ${idx + 1}" else "Speaker ${speakerId.takeLast(4)}"
}

fun formatDuration(sec: Double): String {
    val total = sec.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

@Composable
fun SpeakerPill(
    speakerId: String,
    speakers: List<SpeakerDto>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = speakerColor(speakerId)
    val name = speakerDisplayName(speakerId, speakers)
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = color.copy(alpha = 0.18f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(color))
            Text(
                text = name,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
            )
        }
    }
}

@Composable
fun TranscriptSegmentRow(
    segment: StoredSegment,
    speakers: List<SpeakerDto>,
    onSpeakerClick: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SpeakerPill(
                speakerId = segment.speakerId,
                speakers = speakers,
                onClick = { onSpeakerClick(segment.speakerId) },
            )
            Text(
                text = formatDuration(segment.start),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = segment.text,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * 1-tap Assign / Rename / Merge Speaker Dialog usable live during a session.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeakerAssignDialog(
    speakerId: String,
    speakers: List<SpeakerDto>,
    onDismiss: () -> Unit,
    onRename: (label: String?, notes: String?) -> Unit,
    onMergeInto: (targetSpeakerId: String) -> Unit,
) {
    val current = speakers.firstOrNull { it.id == speakerId }
    var labelText by remember(speakerId) { mutableStateOf(current?.label.orEmpty()) }
    var notesText by remember(speakerId) { mutableStateOf(current?.notes.orEmpty()) }
    val others = remember(speakerId, speakers) { speakers.filter { it.id != speakerId } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(speakerColor(speakerId)))
                Text("Assign Speaker")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Naming updates all lines in this session and remembers this voice for future sessions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Quick 1-tap role presets
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("DM", "Player 1", "Player 2", "Player 3", "Player 4").forEach { preset ->
                        AssistChip(
                            onClick = { labelText = preset },
                            label = { Text(preset) },
                        )
                    }
                }

                OutlinedTextField(
                    value = labelText,
                    onValueChange = { labelText = it },
                    label = { Text("Name (e.g. DM, Anna / Brigga)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = notesText,
                    onValueChange = { notesText = it },
                    label = { Text("Notes (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (others.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    HorizontalDivider()
                    Text(
                        text = "Or merge this voice into an existing speaker:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        others.forEach { other ->
                            OutlinedButton(onClick = { onMergeInto(other.id) }) {
                                Text("Merge → ${speakerDisplayName(other.id, speakers)}")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onRename(labelText.trim().takeIf { it.isNotEmpty() }, notesText.trim().takeIf { it.isNotEmpty() })
                },
            ) {
                Text("Save Name")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
