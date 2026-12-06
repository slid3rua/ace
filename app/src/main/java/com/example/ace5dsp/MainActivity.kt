package com.example.ace5dsp

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

data class DspPreset(
    val id: String,
    val name: String,
    val preGainDb: Float,
    val bandGainsDb: List<Float>,
    val limiterThresholdDb: Float,
    val mbcCompressionRatio: Float,
    val isCustom: Boolean = false
) {
    fun normalizedBands(): List<Float> {
        val base = if (bandGainsDb.size == 10) bandGainsDb else List(10) { i -> bandGainsDb.getOrElse(i) { 0f } }
        return base.map { it.coerceIn(-12f, 12f) }
    }
}

object DefaultPresets {
    val FREQUENCIES = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    val LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

    val FLAT = DspPreset("flat", "Чистий (Flat)", 0f, List(10) { 0f }, -0.5f, 1.0f)
    val ACE5_MUSIC_BOOST = DspPreset("music_boost", "Ace 5 Бас + Деталі", -1.5f, listOf(4.5f, 3.5f, 1.5f, -1.5f, -1.0f, 0.5f, 2.0f, 1.5f, 3.0f, 4.0f), -1.0f, 1.8f)
    val VOICE_CLARITY = DspPreset("voice_clarity", "Чіткий Голос (YT / TG)", 1.0f, listOf(-4.0f, -2.0f, 0f, 1.5f, 2.5f, 3.5f, 4.0f, 2.0f, -1.0f, -2.0f), -1.5f, 2.5f)
    val GAMING_FOOTSTEPS = DspPreset("gaming", "Ігри (Кроки / Позиція)", 0f, listOf(-3.0f, -2.5f, -1.0f, 0f, 1.0f, 2.5f, 4.5f, 5.0f, 2.0f, 0f), -1.0f, 2.2f)

    val BUILT_IN = listOf(FLAT, ACE5_MUSIC_BOOST, VOICE_CLARITY, GAMING_FOOTSTEPS)
}

data class DspLiveStatus(
    val isRunning: Boolean = false,
    val isAudioPlaying: Boolean = false,
    val activePackage: String? = null,
    val activePresetName: String = DefaultPresets.ACE5_MUSIC_BOOST.name,
    val dspReady: Boolean = false
)

class AceDspEngine {
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var currentPreset: DspPreset = DefaultPresets.ACE5_MUSIC_BOOST
    private var dspReady: Boolean = false

    fun init(audioSessionId: Int = 0): Boolean {
        release()
        return try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, 10, true, 3, false, 0, true
            ).build()
            dynamicsProcessing = DynamicsProcessing(Int.MAX_VALUE, audioSessionId, config).apply { enabled = true }
            dspReady = true
            applyPreset(currentPreset)
            true
        } catch (e: Exception) {
            Log.e("AceDspEngine", "Init error: ${e.message}")
            dspReady = false
            false
        }
    }

    fun isReady(): Boolean = dspReady && dynamicsProcessing != null

    fun applyPreset(preset: DspPreset) {
        currentPreset = preset
        val dp = dynamicsProcessing ?: return
        val bands = preset.normalizedBands()
        try {
            dp.setInputGainAllChannelsTo(preset.preGainDb.coerceIn(-12f, 12f))
            for (i in 0 until 10) {
                dp.setPreEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, DefaultPresets.FREQUENCIES[i], bands[i]))
            }
            val mbcSplits = floatArrayOf(250f, 4000f, 20000f)
            val ratio = preset.mbcCompressionRatio.coerceIn(1.0f, 8.0f)
            for (i in 0 until 3) {
                dp.setMbcBandAllChannelsTo(i, DynamicsProcessing.MbcBand(true, mbcSplits[i], 3.0f, 50.0f, ratio, -24.0f, 6.0f, -60.0f, 1.0f, 0.0f, 1.5f))
            }
            dp.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1.0f, 40.0f, 10.0f, preset.limiterThresholdDb.coerceIn(-12f, 0f), 0.0f))
        } catch (e: Exception) {
            Log.e("AceDspEngine", "Apply preset error: ${e.message}")
        }
    }

    fun release() {
        dspReady = false
        try {
            dynamicsProcessing?.enabled = false
            dynamicsProcessing?.release()
        } catch (_: Exception) {
        }
        dynamicsProcessing = null
    }
}

class AppPresetManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("ace5_dsp_app_profiles", Context.MODE_PRIVATE)
    private val defaultMappings = mapOf(
        "com.spotify.music" to "music_boost",
        "com.google.android.apps.youtube.music" to "music_boost",
        "com.google.android.youtube" to "voice_clarity",
        "org.telegram.messenger" to "voice_clarity",
        "com.tencent.ig" to "gaming",
        "com.activision.callofduty.shooter" to "gaming"
    )

    private val _customPreset = MutableStateFlow(loadCustomPreset())
    val customPreset: StateFlow<DspPreset> = _customPreset.asStateFlow()

    private val _mappingVersion = MutableStateFlow(0)
    val mappingVersion: StateFlow<Int> = _mappingVersion.asStateFlow()

    private fun loadCustomPreset(): DspPreset {
        val rawBands = prefs.getString("custom_bands", null)
            ?.split(",")
            ?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 10 }
            ?: listOf(3f, 2f, 0.5f, 0f, 0f, 1f, 2f, 1.5f, 2f, 2.5f)
        return DspPreset(
            id = "custom",
            name = prefs.getString("custom_name", "Мій Пресет (Custom)") ?: "Мій Пресет (Custom)",
            preGainDb = prefs.getFloat("custom_pre_gain", 0f),
            bandGainsDb = rawBands,
            limiterThresholdDb = prefs.getFloat("custom_limiter", -1.0f),
            mbcCompressionRatio = prefs.getFloat("custom_mbc", 1.8f),
            isCustom = true
        )
    }

    fun saveCustomPreset(preset: DspPreset) {
        val normalized = preset.copy(id = "custom", bandGainsDb = preset.normalizedBands(), isCustom = true)
        prefs.edit {
            putString("custom_name", normalized.name)
            putFloat("custom_pre_gain", normalized.preGainDb)
            putString("custom_bands", normalized.bandGainsDb.joinToString(","))
            putFloat("custom_limiter", normalized.limiterThresholdDb)
            putFloat("custom_mbc", normalized.mbcCompressionRatio)
        }
        _customPreset.value = normalized
        _mappingVersion.value += 1
        appContext.sendBroadcast(Intent(DspForegroundService.ACTION_REFRESH_PRESET).setPackage(appContext.packageName))
    }

    fun allPresets(): List<DspPreset> = DefaultPresets.BUILT_IN + _customPreset.value

    fun getPresetForPackage(packageName: String?): DspPreset {
        val savedId = if (packageName != null) prefs.getString("pkg_$packageName", null) ?: defaultMappings[packageName] else null
        val targetId = savedId ?: prefs.getString("default_preset_id", "music_boost") ?: "music_boost"
        return allPresets().find { it.id == targetId } ?: DefaultPresets.ACE5_MUSIC_BOOST
    }

    fun setPresetForPackage(packageName: String, presetId: String) {
        prefs.edit { putString("pkg_$packageName", presetId) }
        _mappingVersion.value += 1
        appContext.sendBroadcast(Intent(DspForegroundService.ACTION_REFRESH_PRESET).setPackage(appContext.packageName))
    }

    fun setDefaultPreset(presetId: String) {
        prefs.edit { putString("default_preset_id", presetId) }
        _mappingVersion.value += 1
        appContext.sendBroadcast(Intent(DspForegroundService.ACTION_REFRESH_PRESET).setPackage(appContext.packageName))
    }

    fun getDefaultPreset(): DspPreset {
        val id = prefs.getString("default_preset_id", "music_boost") ?: "music_boost"
        return allPresets().find { it.id == id } ?: DefaultPresets.ACE5_MUSIC_BOOST
    }
}

object DspStatusBus {
    private val _status = MutableStateFlow(DspLiveStatus())
    val status: StateFlow<DspLiveStatus> = _status.asStateFlow()
    fun update(block: (DspLiveStatus) -> DspLiveStatus) { _status.value = block(_status.value) }
}

class DspForegroundService : Service() {
    companion object {
        const val ACTION_REFRESH_PRESET = "com.example.ace5dsp.ACTION_REFRESH_PRESET"
        private const val CHANNEL_ID = "ace5_dsp_channel"
        private const val NOTIF_ID = 101
    }

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private lateinit var dspEngine: AceDspEngine
    private lateinit var appPresetManager: AppPresetManager
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastDetectedPackage: String? = null
    private var lastAppliedPresetId: String = ""
    private var isAudioPlayingNow: Boolean = false

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            isAudioPlayingNow = configs?.any { cfg ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) cfg.playerState == AudioPlaybackConfiguration.PLAYER_STATE_STARTED else true
            } ?: false
            DspStatusBus.update { it.copy(isAudioPlaying = isAudioPlayingNow) }
            evaluateAndApplyPreset(force = false)
        }
    }

    private val refreshReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_REFRESH_PRESET) evaluateAndApplyPreset(force = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(CHANNEL_ID, "Ace 5 DSP Сервіс", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        startForeground(NOTIF_ID, buildNotification("Запуск DSP...", playing = false))

        appPresetManager = AppPresetManager(this)
        dspEngine = AceDspEngine()
        val ready = dspEngine.init(0)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        isAudioPlayingNow = audioManager.isMusicActive

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(refreshReceiver, android.content.IntentFilter(ACTION_REFRESH_PRESET), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(refreshReceiver, android.content.IntentFilter(ACTION_REFRESH_PRESET))
        }

        DspStatusBus.update { it.copy(isRunning = true, isAudioPlaying = isAudioPlayingNow, dspReady = ready, activePresetName = appPresetManager.getDefaultPreset().name) }

        serviceScope.launch {
            while (isActive) {
                if (!dspEngine.isReady()) {
                    val ok = dspEngine.init(0)
                    DspStatusBus.update { it.copy(dspReady = ok) }
                }
                val foregroundApp = getForegroundPackageName()
                val playing = try { audioManager.isMusicActive || isAudioPlayingNow } catch (_: Exception) { isAudioPlayingNow }
                isAudioPlayingNow = playing
                if (foregroundApp != null && foregroundApp != packageName) lastDetectedPackage = foregroundApp
                evaluateAndApplyPreset(force = false)
                delay(900)
            }
        }
    }

    @Synchronized
    private fun evaluateAndApplyPreset(force: Boolean) {
        val pkg = lastDetectedPackage
        val preset = if (pkg != null) appPresetManager.getPresetForPackage(pkg) else appPresetManager.getDefaultPreset()
        if (force || preset.id != lastAppliedPresetId || preset.isCustom) {
            lastAppliedPresetId = preset.id
            dspEngine.applyPreset(preset)
        }
        val shortApp = pkg?.substringAfterLast('.') ?: "Глобально"
        DspStatusBus.update {
            it.copy(isRunning = true, isAudioPlaying = isAudioPlayingNow, activePackage = pkg, activePresetName = preset.name, dspReady = dspEngine.isReady())
        }
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification("$shortApp • ${preset.name}", isAudioPlayingNow))
        } catch (_: Exception) {
        }
    }

    private fun getForegroundPackageName(): String? {
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(now - 10_000, now) ?: return null
            val event = UsageEvents.Event()
            var currentApp: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED || event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    currentApp = event.packageName
                }
            }
            currentApp
        } catch (_: Exception) {
            null
        }
    }

    private fun buildNotification(text: String, playing: Boolean): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Ace 5 DSP Audio Engine")
        .setContentText("${if (playing) "▶ " else "⏸ "}$text")
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setOngoing(true)
        .build()

    override fun onDestroy() {
        serviceScope.cancel()
        try { audioManager.unregisterAudioPlaybackCallback(playbackCallback) } catch (_: Exception) {}
        try { unregisterReceiver(refreshReceiver) } catch (_: Exception) {}
        dspEngine.release()
        DspStatusBus.update { DspLiveStatus(isRunning = false, activePresetName = appPresetManager.getDefaultPreset().name) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(primary = Color(0xFF4FD8EB), secondary = Color(0xFF82B1FF), tertiary = Color(0xFF69F0AE))
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Ace5DspScreen()
                }
            }
        }
    }
}

@Composable
fun Ace5DspScreen() {
    val context = LocalContext.current
    val presetManager = remember { AppPresetManager(context) }
    val liveStatus by DspStatusBus.status.collectAsState()
    val customPreset by presetManager.customPreset.collectAsState()
    val mappingVersion by presetManager.mappingVersion.collectAsState()

    var hasUsagePermission by remember { mutableStateOf(checkUsageStatsPermission(context)) }
    var showCustomEqEditor by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) }

    val installedApps = remember {
        val pm = context.packageManager
        try {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedBy { it.second.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    val statusCardColor by animateColorAsState(
        targetValue = when {
            liveStatus.isRunning && liveStatus.isAudioPlaying -> MaterialTheme.colorScheme.primaryContainer
            liveStatus.isRunning -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        animationSpec = tween(450),
        label = "statusCardColor"
    )

    val dotColor by animateColorAsState(
        targetValue = when {
            liveStatus.isRunning && liveStatus.isAudioPlaying -> Color(0xFF00E676)
            liveStatus.isRunning -> Color(0xFF40C4FF)
            else -> Color(0xFF9E9E9E)
        },
        animationSpec = tween(350),
        label = "dotColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow))
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text("OnePlus Ace 5 DSP", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("DynamicsProcessing • 10-Band EQ • Auto-App", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box(modifier = Modifier.size(14.dp).clip(CircleShape).background(dotColor))
        }

        Spacer(modifier = Modifier.height(12.dp))

        Card(colors = CardDefaults.cardColors(containerColor = statusCardColor), shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth().animateContentSize()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (liveStatus.isRunning) (if (liveStatus.isAudioPlaying) "Аудіо відтворюється" else "Сервіс активний") else "DSP зупинено",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(liveStatus.activePresetName, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text("Активний пакет: ${liveStatus.activePackage ?: "не визначено"}", style = MaterialTheme.typography.bodySmall)
            }
        }

        AnimatedVisibility(
            visible = !hasUsagePermission,
            enter = fadeIn(tween(300)) + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut(tween(250)) + shrinkVertically()
        ) {
            Column {
                Spacer(modifier = Modifier.height(10.dp))
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Потрібен доступ до статистики використання для автоперемикання.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Button(onClick = { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }) { Text("Дозволити") }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    hasUsagePermission = checkUsageStatsPermission(context)
                    val intent = Intent(context, DspForegroundService::class.java)
                    if (!liveStatus.isRunning) context.startForegroundService(intent) else context.stopService(intent)
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (liveStatus.isRunning) "Зупинити DSP" else "Запустити DSP")
            }
            OutlinedButton(onClick = { showCustomEqEditor = !showCustomEqEditor }, shape = RoundedCornerShape(14.dp)) {
                Text(if (showCustomEqEditor) "Сховати EQ" else "Ручний EQ")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Пресети та EQ") })
            Tab(selected = selectedTab == 1, onClick = { hasUsagePermission = checkUsageStatsPermission(context); selectedTab = 1 }, text = { Text("Додатки (${installedApps.size})") })
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (selectedTab == 0) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessMediumLow)),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Глобальний / базовий пресет", style = MaterialTheme.typography.titleMedium)
                val allPresets = presetManager.allPresets()
                val currentDefault = remember(mappingVersion, customPreset) { presetManager.getDefaultPreset() }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(allPresets, key = { it.id }) { preset ->
                        val isSelected = preset.id == currentDefault.id
                        val chipBg by animateColorAsState(if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant, tween(250), label = "chipBg")
                        val chipText by animateColorAsState(if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant, tween(250), label = "chipText")
                        FilterChip(
                            selected = isSelected,
                            onClick = { presetManager.setDefaultPreset(preset.id) },
                            label = { Text(preset.name, color = chipText) },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = chipBg, containerColor = chipBg)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = showCustomEqEditor,
                    enter = fadeIn(tween(300)) + expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
                    exit = fadeOut(tween(250)) + shrinkVertically()
                ) {
                    CustomEqualizerCard(
                        initialPreset = customPreset,
                        onSave = { updated ->
                            presetManager.saveCustomPreset(updated)
                            presetManager.setDefaultPreset("custom")
                        }
                    )
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(installedApps, key = { it.first }) { (pkg, appName) ->
                    val assigned = remember(mappingVersion, customPreset) { presetManager.getPresetForPackage(pkg) }
                    var expanded by remember { mutableStateOf(false) }
                    val cardColor by animateColorAsState(
                        if (liveStatus.activePackage == pkg) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        tween(300),
                        label = "appCardColor"
                    )

                    Card(colors = CardDefaults.cardColors(containerColor = cardColor), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().animateContentSize(spring(stiffness = Spring.StiffnessLow))) {
                        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(appName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(assigned.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Box {
                                OutlinedButton(onClick = { expanded = true }, shape = RoundedCornerShape(12.dp)) { Text("Пресет") }
                                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                    presetManager.allPresets().forEach { preset ->
                                        DropdownMenuItem(text = { Text(preset.name) }, onClick = { presetManager.setPresetForPackage(pkg, preset.id); expanded = false })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CustomEqualizerCard(initialPreset: DspPreset, onSave: (DspPreset) -> Unit) {
    var draftBands by remember(initialPreset) { mutableStateOf(initialPreset.normalizedBands()) }
    var limiterDb by remember(initialPreset) { mutableFloatStateOf(initialPreset.limiterThresholdDb) }
    var mbcRatio by remember(initialPreset) { mutableFloatStateOf(initialPreset.mbcCompressionRatio) }

    val animatedLimiter by animateFloatAsState(limiterDb, spring(stiffness = Spring.StiffnessMediumLow), label = "animLimiter")
    val animatedMbc by animateFloatAsState(mbcRatio, spring(stiffness = Spring.StiffnessMediumLow), label = "animMbc")

    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Ручний 10-смуговий еквалайзер", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            draftBands.forEachIndexed { index, gain ->
                val animatedGain by animateFloatAsState(gain, spring(stiffness = Spring.StiffnessMedium), label = "band_$index")
                val db = ((animatedGain * 10f).roundToInt() / 10f)
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${DefaultPresets.LABELS[index]} Hz", style = MaterialTheme.typography.labelLarge)
                        Text("${if (db > 0f) "+" else ""}$db dB", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = gain,
                        onValueChange = { v ->
                            val snapped = ((v * 2f).roundToInt() / 2f).coerceIn(-12f, 12f)
                            draftBands = draftBands.toMutableList().also { it[index] = snapped }
                        },
                        valueRange = -12f..12f
                    )
                }
            }
            HorizontalDivider()
            Text("Лімітер порогу: ${((animatedLimiter * 10f).roundToInt() / 10f)} dB", style = MaterialTheme.typography.labelLarge)
            Slider(value = limiterDb, onValueChange = { limiterDb = ((it * 10f).roundToInt() / 10f).coerceIn(-6f, 0f) }, valueRange = -6f..0f)
            Text("Компресія MBC: ${((animatedMbc * 10f).roundToInt() / 10f)}:1", style = MaterialTheme.typography.labelLarge)
            Slider(value = mbcRatio, onValueChange = { mbcRatio = ((it * 10f).roundToInt() / 10f).coerceIn(1.0f, 4.0f) }, valueRange = 1.0f..4.0f)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { draftBands = List(10) { 0f }; limiterDb = -0.5f; mbcRatio = 1.0f }, modifier = Modifier.weight(1f)) { Text("Скинути") }
                Button(onClick = { onSave(initialPreset.copy(bandGainsDb = draftBands, limiterThresholdDb = limiterDb, mbcCompressionRatio = mbcRatio, isCustom = true)) }, modifier = Modifier.weight(1f)) { Text("Зберегти й увімкнути") }
            }
        }
    }
}

fun checkUsageStatsPermission(context: Context): Boolean {
    return try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }
}
