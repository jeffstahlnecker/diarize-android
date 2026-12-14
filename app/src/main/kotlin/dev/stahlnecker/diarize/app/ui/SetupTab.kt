package dev.stahlnecker.diarize.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.stahlnecker.diarize.app.models.ModelManagerState
import dev.stahlnecker.diarize.app.service.CompanionUiState
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService
import java.util.Locale

@Composable
fun SetupTab(
    state: CompanionUiState,
    modelState: ModelManagerState,
    wide: Boolean,
    ctx: Context,
) {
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
    val pm = remember { ctx.getSystemService(Context.POWER_SERVICE) as PowerManager }
    var batteryIgnored by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }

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
        batteryIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    val requestPermissions = {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permLauncher.launch(perms)
    }
    val requestBatteryExemption = {
        runCatching {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${ctx.packageName}"),
            )
            ctx.startActivity(intent)
        }
        batteryIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Setup & Local Server",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Loopback HTTP v1 API on http://127.0.0.1:${state.port} for DM Cockpit",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (wide) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ServerControlCard(state = state, ctx = ctx)
                    if (!micGranted || !notifGranted || !batteryIgnored) {
                        PermissionsCard(micGranted, notifGranted, batteryIgnored, requestPermissions, requestBatteryExemption)
                    }
                    if (state.serverRunning) {
                        PairingCard(
                            state = state,
                            copiedNotice = copiedNotice,
                            onCopy = {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Diarize Pairing Code", state.pairingCode))
                                copiedNotice = true
                            },
                            onRegen = {
                                copiedNotice = false
                                DiarizeForegroundService.regenerateCode(ctx)
                            },
                        )
                    }
                    AudioInputsSetupCard(state = state)
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ModelsSetupCard(
                        modelState = modelState,
                        onDownload = { DiarizeForegroundService.downloadModels(ctx) },
                        onDelete = { DiarizeForegroundService.deleteModels(ctx) },
                    )
                    OriginsSetupCard(
                        state = state,
                        newOriginText = newOriginText,
                        onOriginTextChange = { newOriginText = it },
                        onAdd = {
                            val clean = newOriginText.trim().trimEnd('/')
                            DiarizeForegroundService.saveOrigins(ctx, (state.allowedOrigins + clean).distinct())
                            newOriginText = ""
                        },
                        onRemove = { o ->
                            DiarizeForegroundService.saveOrigins(ctx, state.allowedOrigins.filter { it != o })
                        },
                    )
                    PairedSetupCard(state = state, onRevokeAll = { DiarizeForegroundService.revokeAll(ctx) })
                }
            }
        } else {
            ServerControlCard(state = state, ctx = ctx)
            if (!micGranted || !notifGranted || !batteryIgnored) {
                PermissionsCard(micGranted, notifGranted, batteryIgnored, requestPermissions, requestBatteryExemption)
            }
            if (state.serverRunning) {
                PairingCard(
                    state = state,
                    copiedNotice = copiedNotice,
                    onCopy = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Diarize Pairing Code", state.pairingCode))
                        copiedNotice = true
                    },
                    onRegen = {
                        copiedNotice = false
                        DiarizeForegroundService.regenerateCode(ctx)
                    },
                )
            }
            ModelsSetupCard(
                modelState = modelState,
                onDownload = { DiarizeForegroundService.downloadModels(ctx) },
                onDelete = { DiarizeForegroundService.deleteModels(ctx) },
            )
            OriginsSetupCard(
                state = state,
                newOriginText = newOriginText,
                onOriginTextChange = { newOriginText = it },
                onAdd = {
                    val clean = newOriginText.trim().trimEnd('/')
                    DiarizeForegroundService.saveOrigins(ctx, (state.allowedOrigins + clean).distinct())
                    newOriginText = ""
                },
                onRemove = { o ->
                    DiarizeForegroundService.saveOrigins(ctx, state.allowedOrigins.filter { it != o })
                },
            )
            AudioInputsSetupCard(state = state)
            PairedSetupCard(state = state, onRevokeAll = { DiarizeForegroundService.revokeAll(ctx) })
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = String.format(
                Locale.US,
                "Archive: %d recordings • %d speakers • %.1f GiB free",
                state.recordingCount,
                state.speakerCount,
                state.freeGb,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ServerControlCard(state: CompanionUiState, ctx: Context) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = if (state.serverRunning) "Server: RUNNING" else "Server: STOPPED",
                    fontWeight = FontWeight.SemiBold,
                    color = if (state.serverRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                Text(
                    text = "http://127.0.0.1:${state.port}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.serverRunning) {
                OutlinedButton(onClick = { DiarizeForegroundService.stopServer(ctx) }) { Text("Stop") }
            } else {
                Button(onClick = { DiarizeForegroundService.startServer(ctx) }) { Text("Start Server") }
            }
        }
    }
}

@Composable
private fun PermissionsCard(
    micGranted: Boolean,
    notifGranted: Boolean,
    batteryIgnored: Boolean,
    onRequestPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Permissions & Background Reliability", fontWeight = FontWeight.SemiBold)
            Text(
                text = "Mic: ${if (micGranted) "OK" else "Needed"} • Notifications: ${if (notifGranted) "OK" else "Needed"} • Battery Unrestricted: ${if (batteryIgnored) "OK" else "Recommended"}",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!micGranted || !notifGranted) {
                    Button(onClick = onRequestPermissions) { Text("Grant Permissions") }
                }
                if (!batteryIgnored) {
                    OutlinedButton(onClick = onRequestBatteryExemption) { Text("Allow Unrestricted Battery") }
                }
            }
        }
    }
}

@Composable
private fun PairingCard(
    state: CompanionUiState,
    copiedNotice: Boolean,
    onCopy: () -> Unit,
    onRegen: () -> Unit,
) {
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
                Button(onClick = onCopy) { Text(if (copiedNotice) "Copied" else "Copy Code") }
                OutlinedButton(onClick = onRegen) { Text("New Code") }
            }
        }
    }
}

@Composable
private fun ModelsSetupCard(
    modelState: ModelManagerState,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
) {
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
                        else -> "UPDATE NEEDED"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (modelState.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                )
            }
            Text(
                text = "Silero VAD (live cuts) + Pyannote 3.0 + 3D-Speaker voice matching + Whisper Base (DE/EN). ~245 MB total; 100% offline afterwards.",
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
                    Button(onClick = onDownload) {
                        Text(if (modelState.installedMb > 100) "Fetch Missing Models" else "Download Models (~245 MB)")
                    }
                }
                if (modelState.installedMb > 0 && !modelState.downloading) {
                    OutlinedButton(onClick = onDelete) { Text("Delete Models") }
                }
            }
        }
    }
}

@Composable
private fun OriginsSetupCard(
    state: CompanionUiState,
    newOriginText: String,
    onOriginTextChange: (String) -> Unit,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Allowed Browser Origins", fontWeight = FontWeight.SemiBold)
            Text(
                text = "Exact origin of your DM Cockpit PWA (e.g. https://dnd.your-tailnet.ts.net). No wildcards.",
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
                    TextButton(onClick = { onRemove(origin) }) { Text("Remove") }
                }
            }
            OutlinedTextField(
                value = newOriginText,
                onValueChange = onOriginTextChange,
                label = { Text("https://...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = newOriginText.trim().startsWith("http://") || newOriginText.trim().startsWith("https://"),
                onClick = onAdd,
            ) {
                Text("Add Origin")
            }
        }
    }
}

@Composable
private fun AudioInputsSetupCard(state: CompanionUiState) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Audio Inputs (${state.inputDevices.size})", fontWeight = FontWeight.SemiBold)
            if (state.inputDevices.isEmpty()) {
                Text(
                    text = "Start server to enumerate built-in and USB-C microphones.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                state.inputDevices.forEach { d ->
                    Text(
                        text = "${d.name} (${d.channels}ch · ${d.nominalSampleRate / 1000} kHz${if (d.isDefault) " · default" else ""})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun PairedSetupCard(state: CompanionUiState, onRevokeAll: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Paired Clients (${state.pairedTokens.size})", fontWeight = FontWeight.SemiBold)
                if (state.pairedTokens.isNotEmpty()) {
                    TextButton(onClick = onRevokeAll) { Text("Revoke All") }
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
