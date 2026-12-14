package dev.stahlnecker.diarize.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import dev.stahlnecker.diarize.app.models.ModelManagerState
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
    val modelState by remember { DiarizeForegroundService.sharedModelManager(ctx).state }.collectAsState()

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
        DiarizeForegroundService.loadInitialOrigins(ctx)
        batteryIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    Scaffold { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
        ) {
            val wide = maxWidth >= 680.dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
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

                if (wide) {
                    // DeX / Tablet 2-column layout
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ServerStatusCard(state = state, ctx = ctx)
                            if (!micGranted || !notifGranted || !batteryIgnored) {
                                PermissionsAndBatteryCard(
                                    micGranted = micGranted,
                                    notifGranted = notifGranted,
                                    batteryIgnored = batteryIgnored,
                                    onRequestPermissions = {
                                        val perms = buildList {
                                            add(Manifest.permission.RECORD_AUDIO)
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                add(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        }.toTypedArray()
                                        permLauncher.launch(perms)
                                    },
                                    onRequestBatteryExemption = {
                                        runCatching {
                                            val intent = Intent(
                                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                                Uri.parse("package:${ctx.packageName}"),
                                            )
                                            ctx.startActivity(intent)
                                        }
                                        batteryIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName)
                                    },
                                )
                            }
                            if (state.serverRunning) {
                                PairingCodeCard(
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
                            AudioInputsCard(state = state)
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OfflineModelsCard(
                                modelState = modelState,
                                onDownload = { DiarizeForegroundService.downloadModels(ctx) },
                                onDelete = { DiarizeForegroundService.deleteModels(ctx) },
                            )
                            AllowedOriginsCard(
                                state = state,
                                newOriginText = newOriginText,
                                onOriginTextChange = { newOriginText = it },
                                onAddOrigin = {
                                    val clean = newOriginText.trim().trimEnd('/')
                                    DiarizeForegroundService.saveOrigins(ctx, (state.allowedOrigins + clean).distinct())
                                    newOriginText = ""
                                },
                                onRemoveOrigin = { origin ->
                                    DiarizeForegroundService.saveOrigins(ctx, state.allowedOrigins.filter { it != origin })
                                },
                            )
                            PairedClientsCard(state = state, onRevokeAll = { DiarizeForegroundService.revokeAll(ctx) })
                        }
                    }
                } else {
                    // Phone portrait single-column layout
                    ServerStatusCard(state = state, ctx = ctx)
                    if (!micGranted || !notifGranted || !batteryIgnored) {
                        PermissionsAndBatteryCard(
                            micGranted = micGranted,
                            notifGranted = notifGranted,
                            batteryIgnored = batteryIgnored,
                            onRequestPermissions = {
                                val perms = buildList {
                                    add(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                }.toTypedArray()
                                permLauncher.launch(perms)
                            },
                            onRequestBatteryExemption = {
                                runCatching {
                                    val intent = Intent(
                                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                        Uri.parse("package:${ctx.packageName}"),
                                    )
                                    ctx.startActivity(intent)
                                }
                                batteryIgnored = pm.isIgnoringBatteryOptimizations(ctx.packageName)
                            },
                        )
                    }
                    if (state.serverRunning) {
                        PairingCodeCard(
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
                    OfflineModelsCard(
                        modelState = modelState,
                        onDownload = { DiarizeForegroundService.downloadModels(ctx) },
                        onDelete = { DiarizeForegroundService.deleteModels(ctx) },
                    )
                    AllowedOriginsCard(
                        state = state,
                        newOriginText = newOriginText,
                        onOriginTextChange = { newOriginText = it },
                        onAddOrigin = {
                            val clean = newOriginText.trim().trimEnd('/')
                            DiarizeForegroundService.saveOrigins(ctx, (state.allowedOrigins + clean).distinct())
                            newOriginText = ""
                        },
                        onRemoveOrigin = { origin ->
                            DiarizeForegroundService.saveOrigins(ctx, state.allowedOrigins.filter { it != origin })
                        },
                    )
                    AudioInputsCard(state = state)
                    PairedClientsCard(state = state, onRevokeAll = { DiarizeForegroundService.revokeAll(ctx) })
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
    }
}

@Composable
private fun ServerStatusCard(state: CompanionUiState, ctx: Context) {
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
            state.analyzingStep?.let { step ->
                Text(
                    text = "Analyzing: $step",
                    color = MaterialTheme.colorScheme.secondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                val frac = state.analyzingFraction
                if (frac != null) {
                    LinearProgressIndicator(
                        progress = { frac.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(8.dp),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun PermissionsAndBatteryCard(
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
                    Button(onClick = onRequestPermissions) {
                        Text("Grant Permissions")
                    }
                }
                if (!batteryIgnored) {
                    OutlinedButton(onClick = onRequestBatteryExemption) {
                        Text("Allow Unrestricted Battery")
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingCodeCard(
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
                Button(onClick = onCopy) {
                    Text(if (copiedNotice) "Copied" else "Copy Code")
                }
                OutlinedButton(onClick = onRegen) {
                    Text("New Code")
                }
            }
        }
    }
}

@Composable
private fun OfflineModelsCard(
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
                    Button(onClick = onDownload) {
                        Text("Download Models (~245 MB)")
                    }
                }
                if (modelState.installedMb > 0 && !modelState.downloading) {
                    OutlinedButton(onClick = onDelete) {
                        Text("Delete Models")
                    }
                }
            }
        }
    }
}

@Composable
private fun AllowedOriginsCard(
    state: CompanionUiState,
    newOriginText: String,
    onOriginTextChange: (String) -> Unit,
    onAddOrigin: () -> Unit,
    onRemoveOrigin: (String) -> Unit,
) {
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
                    TextButton(onClick = { onRemoveOrigin(origin) }) {
                        Text("Remove")
                    }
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
                onClick = onAddOrigin,
            ) {
                Text("Add Origin")
            }
        }
    }
}

@Composable
private fun AudioInputsCard(state: CompanionUiState) {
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
