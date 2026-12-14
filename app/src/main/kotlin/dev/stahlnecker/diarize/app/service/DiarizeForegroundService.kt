package dev.stahlnecker.diarize.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.stahlnecker.diarize.app.audio.AndroidAudioDeviceProvider
import dev.stahlnecker.diarize.app.audio.WavAudioCapture
import dev.stahlnecker.diarize.app.ml.SherpaOnnxDiarizationEngine
import dev.stahlnecker.diarize.app.models.ModelManager
import dev.stahlnecker.diarize.app.models.ModelManagerState
import dev.stahlnecker.diarize.app.storage.SqliteArchiveStore
import dev.stahlnecker.diarize.app.ui.MainActivity
import dev.stahlnecker.diarize.core.events.SseEventBus
import dev.stahlnecker.diarize.core.http.DEFAULT_PORT
import dev.stahlnecker.diarize.core.http.DiarizeHttpServer
import dev.stahlnecker.diarize.core.model.InputDeviceInfo
import dev.stahlnecker.diarize.core.model.StoredToken
import dev.stahlnecker.diarize.core.ports.SystemClock
import dev.stahlnecker.diarize.core.security.SecurityManager
import dev.stahlnecker.diarize.core.service.DiarizeCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class CompanionUiState(
    val serverRunning: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val pairingCode: String = "",
    val pairingExpiresInSec: Int = 0,
    val allowedOrigins: List<String> = emptyList(),
    val pairedTokens: List<StoredToken> = emptyList(),
    val isRecording: Boolean = false,
    val activeTitle: String? = null,
    val micLevel: Double = 0.0,
    val analyzingStep: String? = null,
    val analyzingFraction: Float? = null,
    val inputDevices: List<InputDeviceInfo> = emptyList(),
    val recordingCount: Int = 0,
    val speakerCount: Int = 0,
    val freeGb: Double = 0.0,
    val models: ModelManagerState = ModelManagerState(),
    val errorText: String? = null,
)

class DiarizeForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var store: SqliteArchiveStore
    private lateinit var security: SecurityManager
    private lateinit var coordinator: DiarizeCoordinator
    private lateinit var httpServer: DiarizeHttpServer
    private lateinit var capture: WavAudioCapture
    private lateinit var devices: AndroidAudioDeviceProvider
    private lateinit var modelManager: ModelManager
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        store = SqliteArchiveStore(applicationContext)
        security = SecurityManager(store, SystemClock)
        modelManager = sharedModelManager(applicationContext)
        devices = AndroidAudioDeviceProvider(applicationContext)
        val bus = SseEventBus()
        capture = WavAudioCapture(
            context = applicationContext,
            store = store,
            clock = SystemClock,
            onActiveChanged = { active -> promoteForeground(active) },
        )
        coordinator = DiarizeCoordinator(
            store = store,
            capture = capture,
            engine = SherpaOnnxDiarizationEngine(modelManager),
            devices = devices,
            clock = SystemClock,
            events = bus,
        )
        httpServer = DiarizeHttpServer(coordinator, security, DEFAULT_PORT)
        activeInstance = this

        serviceScope.launch {
            modelManager.state.collect { ms ->
                _uiState.value = _uiState.value.copy(models = ms)
            }
        }

        // Observe SSE levels/progress/state for live Compose UI
        serviceScope.launch {
            bus.events.collect { frame ->
                when (frame.event) {
                    "levels" -> {
                        val micMatch = Regex("\"mic\":([0-9.]+)").find(frame.dataJson)?.groupValues?.get(1)?.toDoubleOrNull()
                        if (micMatch != null) {
                            _uiState.value = _uiState.value.copy(micLevel = micMatch)
                        }
                    }
                    "progress" -> {
                        val step = Regex("\"step\":\"([^\"]+)\"").find(frame.dataJson)?.groupValues?.get(1)
                        val frac = Regex("\"fraction\":([0-9.]+)").find(frame.dataJson)?.groupValues?.get(1)?.toFloatOrNull()
                        _uiState.value = _uiState.value.copy(analyzingStep = step, analyzingFraction = frac)
                    }
                    "ready", "error" -> {
                        _uiState.value = _uiState.value.copy(analyzingStep = null, analyzingFraction = null)
                        refreshState()
                    }
                    else -> refreshState()
                }
            }
        }
        serviceScope.launch {
            while (isActive) {
                refreshState()
                delay(1000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REGEN_CODE -> {
                security.regeneratePairingCode()
                refreshState()
                return START_STICKY
            }
            ACTION_REVOKE_ALL -> {
                store.revokeAllTokens()
                refreshState()
                return START_STICKY
            }
            ACTION_SET_ORIGINS -> {
                val list = intent.getStringArrayListExtra(EXTRA_ORIGINS).orEmpty()
                store.setAllowedOrigins(list.toSet())
                refreshState()
                return START_STICKY
            }
        }

        promoteForeground(isRecording = capture.activeRecordingId() != null)
        try {
            if (!httpServer.isRunning()) {
                httpServer.start(wait = false)
            }
            _uiState.value = _uiState.value.copy(errorText = null)
        } catch (t: Throwable) {
            _uiState.value = _uiState.value.copy(errorText = "Failed to bind 127.0.0.1:$DEFAULT_PORT: ${t.message}")
        }
        refreshState()
        return START_STICKY
    }

    override fun onDestroy() {
        httpServer.stop()
        releaseWakeLock()
        serviceScope.cancel()
        activeInstance = null
        _uiState.value = _uiState.value.copy(serverRunning = false, isRecording = false, micLevel = 0.0)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteForeground(isRecording: Boolean) {
        if (isRecording) acquireWakeLock() else releaseWakeLock()
        val notif = buildNotification(isRecording)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (isRecording) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    private fun refreshState() {
        val codeState = security.currentPairingCode()
        val expiresIn = ((codeState.expiresAtMs - SystemClock.nowMs()) / 1000L).toInt().coerceAtLeast(0)
        val activeId = capture.activeRecordingId()
        val activeRec = activeId?.let { store.getRecording(it) }
        val recs = store.listRecordings(limit = 200)
        _uiState.value = _uiState.value.copy(
            serverRunning = httpServer.isRunning(),
            port = httpServer.port,
            pairingCode = codeState.code,
            pairingExpiresInSec = expiresIn,
            allowedOrigins = store.allowedOrigins().sorted(),
            pairedTokens = store.listTokens(),
            isRecording = activeId != null,
            activeTitle = activeRec?.title,
            micLevel = if (activeId == null) 0.0 else _uiState.value.micLevel,
            inputDevices = devices.listInputDevices(),
            recordingCount = recs.size,
            speakerCount = store.listStoredSpeakers().size,
            freeGb = store.freeBytes() / (1024.0 * 1024.0 * 1024.0),
        )
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Diarize Local Server", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Keeps the local DM Cockpit diarization server and microphone capture alive."
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(isRecording: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = if (isRecording) {
            "Recording microphone to local archive (127.0.0.1:$DEFAULT_PORT)"
        } else {
            "Listening on 127.0.0.1:$DEFAULT_PORT for DM Cockpit"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (isRecording) "Diarize — Recording" else "Diarize Companion Active")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "diarize:capture").apply {
            acquire(6 * 60 * 60 * 1000L) // 6h safety cap
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        const val CHANNEL_ID = "diarize_companion_service"
        const val NOTIF_ID = 47653
        const val ACTION_START = "dev.stahlnecker.diarize.START"
        const val ACTION_STOP = "dev.stahlnecker.diarize.STOP"
        const val ACTION_REGEN_CODE = "dev.stahlnecker.diarize.REGEN_CODE"
        const val ACTION_REVOKE_ALL = "dev.stahlnecker.diarize.REVOKE_ALL"
        const val ACTION_SET_ORIGINS = "dev.stahlnecker.diarize.SET_ORIGINS"
        const val EXTRA_ORIGINS = "origins"

        @Volatile
        private var activeInstance: DiarizeForegroundService? = null

        @Volatile
        private var modelManagerSingleton: ModelManager? = null

        fun sharedModelManager(ctx: Context): ModelManager =
            modelManagerSingleton ?: synchronized(this) {
                modelManagerSingleton ?: ModelManager(ctx.applicationContext).also { modelManagerSingleton = it }
            }

        private val _uiState = MutableStateFlow(CompanionUiState())
        val uiState: StateFlow<CompanionUiState> = _uiState.asStateFlow()

        fun startServer(ctx: Context) {
            val intent = Intent(ctx, DiarizeForegroundService::class.java).setAction(ACTION_START)
            ctx.startForegroundService(intent)
        }

        fun stopServer(ctx: Context) {
            ctx.startService(Intent(ctx, DiarizeForegroundService::class.java).setAction(ACTION_STOP))
        }

        fun regenerateCode(ctx: Context) {
            ctx.startService(Intent(ctx, DiarizeForegroundService::class.java).setAction(ACTION_REGEN_CODE))
        }

        fun revokeAll(ctx: Context) {
            ctx.startService(Intent(ctx, DiarizeForegroundService::class.java).setAction(ACTION_REVOKE_ALL))
        }

        fun downloadModels(ctx: Context) {
            sharedModelManager(ctx).startDownload()
        }

        fun deleteModels(ctx: Context) {
            sharedModelManager(ctx).deleteAllModels()
            _uiState.value = _uiState.value.copy(models = sharedModelManager(ctx).state.value)
        }

        fun saveOrigins(ctx: Context, origins: List<String>) {
            if (activeInstance != null) {
                ctx.startService(
                    Intent(ctx, DiarizeForegroundService::class.java)
                        .setAction(ACTION_SET_ORIGINS)
                        .putStringArrayListExtra(EXTRA_ORIGINS, ArrayList(origins)),
                )
            } else {
                SqliteArchiveStore(ctx.applicationContext).setAllowedOrigins(origins.toSet())
                _uiState.value = _uiState.value.copy(allowedOrigins = origins.sorted())
            }
        }

        fun loadInitialOrigins(ctx: Context) {
            val mm = sharedModelManager(ctx)
            mm.refresh()
            if (activeInstance == null) {
                val store = SqliteArchiveStore(ctx.applicationContext)
                _uiState.value = _uiState.value.copy(
                    allowedOrigins = store.allowedOrigins().sorted(),
                    pairedTokens = store.listTokens(),
                    recordingCount = store.listRecordings(limit = 200).size,
                    freeGb = store.freeBytes() / (1024.0 * 1024.0 * 1024.0),
                    models = mm.state.value,
                )
            }
        }
    }
}
