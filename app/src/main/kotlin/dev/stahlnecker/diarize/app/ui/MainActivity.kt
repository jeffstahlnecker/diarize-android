package dev.stahlnecker.diarize.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.stahlnecker.diarize.app.service.CompanionUiState
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiarizeForegroundService.loadInitialOrigins(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    CompanionScreen()
                }
            }
        }
    }
}

@Composable
private fun CompanionScreen() {
    val ctx = LocalContext.current
    val state by DiarizeForegroundService.uiState.collectAsState()

    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var notifGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        micGranted = results[Manifest.permission.RECORD_AUDIO] ?: micGranted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifGranted = results[Manifest.permission.POST_NOTIFICATIONS] ?: notifGranted
        }
    }

    var newOriginText by remember { mutableStateOf("") }
    var copiedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        DiarizeForegroundService.loadInitialOrigins(ctx)
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Diarize Companion",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Local v1 HTTP API on http://127.0.0.1:${state.port} for DM Cockpit",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 1. Server Control
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (state.serverRunning) "Server: RUNNING" else "Server: STOPPED",
                            fontWeight = FontWeight.SemiBold,
                            color = if (state.serverRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        if (state.serverRunning) {
                            OutlinedButton(onClick = { DiarizeForegroundService.stopServer(ctx) }) {
                                Text("Stop")
                            }
                        } else {
                            Button(onClick = { DiarizeForegroundService.startServer(ctx) }) {
                                Text("Start Server")
                            }
                        }
                    }
                    state.errorText?.let { err ->
                        Text(text = err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.isRecording) {
                        Text(
                            text = "Recording: ${state.activeTitle ?: "Active session"}",
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.Medium,
                        )
                        LinearProgressIndicator(
                            progress = { state.micLevel.toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(8.dp),
                        )
                    }
                }
            }

            // 2. Permissions
            if (!micGranted || !notifGranted) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Permissions", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Mic: ${if (micGranted) "Granted" else "Needed"} • Notifications: ${if (notifGranted) "Granted" else "Needed"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            onClick = {
                                val perms = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                }.toTypedArray()
                                permLauncher.launch(perms)
                            },
                        ) {
                            Text("Grant Permissions")
                        }
                    }
                }
            }

            // 3. Pairing Code
            if (state.serverRunning) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pairing Code (single use)", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = state.pairingCode.ifEmpty { "---" },
                            fontSize = 32.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Expires in ${state.pairingExpiresInSec}s",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Diarize Pairing Code", state.pairingCode))
                                    copiedNotice = true
                                },
                            ) {
                                Text(if (copiedNotice) "Copied" else "Copy Code")
                            }
                            OutlinedButton(
                                onClick = {
                                    copiedNotice = false
                                    DiarizeForegroundService.regenerateCode(ctx)
                                },
                            ) {
                                Text("New Code")
                            }
                        }
                    }
                }
            }

            // 4. Allowed PWA Origins
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Allowed Browser Origins", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "Add the exact origin of your DM Cockpit PWA (e.g. https://dnd.your-tailnet.ts.net). No wildcards.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.allowedOrigins.forEach { origin ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = origin, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            TextButton(
                                onClick = {
                                    DiarizeForegroundService.saveOrigins(ctx, state.allowedOrigins.filter { it != origin })
                                },
                            ) {
                                Text("Remove")
                            }
                        }
                    }
                    OutlinedTextField(
                        value = newOriginText,
                        onValueChange = { newOriginText = it },
                        label = { Text("https://...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = newOriginText.trim().startsWith("http://") || newOriginText.trim().startsWith("https://"),
                        onClick = {
                            val clean = newOriginText.trim().trimEnd('/')
                            DiarizeForegroundService.saveOrigins(ctx, (state.allowedOrigins + clean).distinct())
                            newOriginText = ""
                        },
                    ) {
                        Text("Add Origin")
                    }
                }
            }

            // 5. Offline ML Models (Story 4: pyannote + 3D-Speaker + Whisper Base DE/EN)
            val modelState by remember { DiarizeForegroundService.sharedModelManager(ctx).state }.collectAsState()
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Offline ML Models", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = when {
                                modelState.downloading -> "DOWNLOADING"
                                modelState.ready -> "READY (${modelState.installedMb} MB)"
                                else -> "NOT INSTALLED"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (modelState.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "Pyannote 3.0 diarization + 3D-Speaker voice matching + Whisper Base (DE/EN). ~245 MB one-time download; 100% offline afterwards.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (modelState.downloading) {
                        Text(text = modelState.currentStep, style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(
                            progress = { modelState.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(8.dp),
                        )
                    }
                    modelState.error?.let { err ->
                        Text(text = err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!modelState.ready && !modelState.downloading) {
                            Button(onClick = { DiarizeForegroundService.downloadModels(ctx) }) {
                                Text("Download Models (~245 MB)")
                            }
                        }
                        if (modelState.installedMb > 0 && !modelState.downloading) {
                            OutlinedButton(onClick = { DiarizeForegroundService.deleteModels(ctx) }) {
                                Text("Delete Models")
                            }
                        }
                    }
                }
            }

            // 6. Paired Clients & Archive Footer
            PairedClientsCard(state = state, onRevokeAll = { DiarizeForegroundService.revokeAll(ctx) })

            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = String.format(
                    Locale.US,
                    "Archive: %d recordings • %.1f GiB free",
                    state.recordingCount,
                    state.freeGb,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PairedClientsCard(state: CompanionUiState, onRevokeAll: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Paired Clients (${state.pairedTokens.size})", fontWeight = FontWeight.SemiBold)
                if (state.pairedTokens.isNotEmpty()) {
                    TextButton(onClick = onRevokeAll) {
                        Text("Revoke All")
                    }
                }
            }
            if (state.pairedTokens.isEmpty()) {
                Text(
                    text = "No paired clients yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                state.pairedTokens.forEach { tok ->
                    Text(
                        text = "${tok.clientName} (${tok.origin ?: "non-browser"})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
