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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlin.math.abs
import kotlin.math.pow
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

private val PlumBg = Color(0xFF220E17)
private val PlumCard = Color(0xFF361725)
private val PlumCardElevated = Color(0xFF471F31)
private val PlumAccent = Color(0xFFF3B5C8)
private val PlumAccentSoft = Color(0xFF8F4E66)
private val PlumText = Color(0xFFFFEFF4)
private val PlumSubtext = Color(0xFFD5A8B7)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = PlumAccent,
                    onPrimary = Color(0xFF330C1B),
                    primaryContainer = Color(0xFF532236),
                    onPrimaryContainer = PlumText,
                    secondary = Color(0xFFE6C2CF),
                    secondaryContainer = PlumCardElevated,
                    onSecondaryContainer = PlumText,
                    background = PlumBg,
                    onBackground = PlumText,
                    surface = PlumBg,
                    onSurface = PlumText,
                    surfaceVariant = PlumCard,
                    onSurfaceVariant = PlumSubtext,
                    errorContainer = Color(0xFF631D2C),
                    onErrorContainer = Color(0xFFFFD9DF)
                )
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
    var showCustomEqEditor by remember { mutableStateOf(true) }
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
            liveStatus.isRunning && liveStatus.isAudioPlaying -> Color(0xFF5A253B)
            liveStatus.isRunning -> PlumCardElevated
            else -> PlumCard
        },
        animationSpec = tween(550),
        label = "statusCardColor"
    )

    val dotColor by animateColorAsState(
        targetValue = when {
            liveStatus.isRunning && liveStatus.isAudioPlaying -> Color(0xFFFFB4C8)
            liveStatus.isRunning -> Color(0xFFD88FA8)
            else -> Color(0xFF7B4D5E)
        },
        animationSpec = tween(450),
        label = "dotColor"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessLow))
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(modifier = Modifier.weight(1f)) {
                Text("OnePlus Ace 5 DSP", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = PlumText)
                Text("Плавні криві • 10-Band EQ • Auto-App", style = MaterialTheme.typography.bodySmall, color = PlumSubtext)
            }
            Box(modifier = Modifier.size(14.dp).clip(CircleShape).background(dotColor))
        }

        Spacer(modifier = Modifier.height(12.dp))

        Card(colors = CardDefaults.cardColors(containerColor = statusCardColor), shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().animateContentSize(spring(stiffness = Spring.StiffnessLow))) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (liveStatus.isRunning) (if (liveStatus.isAudioPlaying) "Аудіо відтворюється" else "Сервіс активний") else "DSP зупинено",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = PlumText
                    )
                    Text(liveStatus.activePresetName, style = MaterialTheme.typography.labelLarge, color = PlumAccent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text("Активний пакет: ${liveStatus.activePackage ?: "не визначено"}", style = MaterialTheme.typography.bodySmall, color = PlumSubtext)
            }
        }

        AnimatedVisibility(
            visible = !hasUsagePermission,
            enter = fadeIn(tween(350)) + expandVertically(spring(stiffness = Spring.StiffnessLow)),
            exit = fadeOut(tween(250)) + shrinkVertically()
        ) {
            Column {
                Spacer(modifier = Modifier.height(10.dp))
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer), shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Потрібен доступ до статистики використання для автоперемикання.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.weight(1f))
                        Button(onClick = { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }, shape = RoundedCornerShape(16.dp)) { Text("Дозволити") }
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
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (liveStatus.isRunning) "Зупинити DSP" else "Запустити DSP")
            }
            OutlinedButton(onClick = { showCustomEqEditor = !showCustomEqEditor }, shape = RoundedCornerShape(20.dp)) {
                Text(if (showCustomEqEditor) "Згорнути криві" else "Криві EQ")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(PlumCard).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            listOf("Пресети та криві", "Додатки (${installedApps.size})").forEachIndexed { idx, title ->
                val active = selectedTab == idx
                val tabBg by animateColorAsState(if (active) PlumCardElevated else Color.Transparent, tween(300), label = "tabBg")
                val tabFg by animateColorAsState(if (active) PlumAccent else PlumSubtext, tween(300), label = "tabFg")
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(tabBg)
                        .clickable {
                            if (idx == 1) hasUsagePermission = checkUsageStatsPermission(context)
                            selectedTab = idx
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, color = tabFg)
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (selectedTab == 0) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).animateContentSize(animationSpec = spring(stiffness = Spring.StiffnessLow)),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Пресет звучання", style = MaterialTheme.typography.titleMedium, color = PlumText)
                val allPresets = presetManager.allPresets()
                val currentDefault = remember(mappingVersion, customPreset) { presetManager.getDefaultPreset() }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(allPresets, key = { it.id }) { preset ->
                        val isSelected = preset.id == currentDefault.id
                        val chipBg by animateColorAsState(if (isSelected) PlumAccent else PlumCard, tween(300), label = "chipBg")
                        val chipText by animateColorAsState(if (isSelected) Color(0xFF2D0B18) else PlumText, tween(300), label = "chipText")
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(chipBg)
                                .clickable { presetManager.setDefaultPreset(preset.id) }
                                .padding(horizontal = 14.dp, vertical = 9.dp)
                        ) {
                            Text(preset.name, style = MaterialTheme.typography.labelLarge, fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal, color = chipText)
                        }
                    }
                }

                AnimatedVisibility(
                    visible = showCustomEqEditor,
                    enter = fadeIn(tween(350)) + expandVertically(spring(stiffness = Spring.StiffnessLow)),
                    exit = fadeOut(tween(250)) + shrinkVertically()
                ) {
                    SmoothCurvesEqualizerPanel(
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
                        if (liveStatus.activePackage == pkg) PlumCardElevated else PlumCard,
                        tween(350),
                        label = "appCardColor"
                    )

                    Card(colors = CardDefaults.cardColors(containerColor = cardColor), shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth().animateContentSize(spring(stiffness = Spring.StiffnessLow))) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(appName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = PlumText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(assigned.name, style = MaterialTheme.typography.bodySmall, color = PlumAccent)
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Box {
                                OutlinedButton(onClick = { expanded = true }, shape = RoundedCornerShape(16.dp)) { Text("Пресет", color = PlumText) }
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
fun SmoothCurvesEqualizerPanel(initialPreset: DspPreset, onSave: (DspPreset) -> Unit) {
    var draftBands by remember(initialPreset) { mutableStateOf(initialPreset.normalizedBands()) }
    var selectedBand by remember { mutableIntStateOf(1) }
    var limiterDb by remember(initialPreset) { mutableFloatStateOf(initialPreset.limiterThresholdDb) }
    var mbcRatio by remember(initialPreset) { mutableFloatStateOf(initialPreset.mbcCompressionRatio) }

    val animatedBands = draftBands.mapIndexed { idx, gain ->
        animateFloatAsState(gain, spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow), label = "anim_band_$idx").value
    }
    val animatedLimiter by animateFloatAsState(limiterDb, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), label = "anim_limiter")
    val animatedMbc by animateFloatAsState(mbcRatio, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), label = "anim_mbc")

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = PlumCard), modifier = Modifier.fillMaxWidth().animateContentSize(spring(stiffness = Spring.StiffnessLow))) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Крива 10-смугового EQ", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = PlumText)
                    val activeDb = ((animatedBands[selectedBand] * 10f).roundToInt() / 10f)
                    Text("${DefaultPresets.LABELS[selectedBand]} Hz • ${if (activeDb > 0f) "+" else ""}$activeDb dB", style = MaterialTheme.typography.labelLarge, color = PlumAccent)
                }

                EqSmoothCurveCanvas(
                    bands = animatedBands,
                    selectedIndex = selectedBand,
                    onSelectBand = { selectedBand = it },
                    onBandChange = { idx, newDb ->
                        selectedBand = idx
                        val snapped = ((newDb * 2f).roundToInt() / 2f).coerceIn(-12f, 12f)
                        draftBands = draftBands.toMutableList().also { it[idx] = snapped }
                    },
                    modifier = Modifier.fillMaxWidth().height(175.dp)
                )

                BandFineWaveControl(
                    bandLabel = "${DefaultPresets.LABELS[selectedBand]} Hz",
                    gainDb = draftBands[selectedBand],
                    onGainChange = { newDb ->
                        val snapped = ((newDb * 2f).roundToInt() / 2f).coerceIn(-12f, 12f)
                        draftBands = draftBands.toMutableList().also { it[selectedBand] = snapped }
                    }
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = PlumCard), modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Лімітер порогу", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = PlumText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${((animatedLimiter * 10f).roundToInt() / 10f)} dB", style = MaterialTheme.typography.labelMedium, color = PlumAccent)
                    }
                    LimiterCurveCanvas(
                        thresholdDb = animatedLimiter,
                        onThresholdChange = { newThresh -> limiterDb = ((newThresh * 10f).roundToInt() / 10f).coerceIn(-6f, 0f) },
                        modifier = Modifier.fillMaxWidth().height(115.dp)
                    )
                }
            }

            Card(shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = PlumCard), modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Компресія MBC", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = PlumText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${((animatedMbc * 10f).roundToInt() / 10f)}:1", style = MaterialTheme.typography.labelMedium, color = PlumAccent)
                    }
                    MbcCompressionCurveCanvas(
                        ratio = animatedMbc,
                        onRatioChange = { newRatio -> mbcRatio = ((newRatio * 10f).roundToInt() / 10f).coerceIn(1.0f, 4.0f) },
                        modifier = Modifier.fillMaxWidth().height(115.dp)
                    )
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = { draftBands = List(10) { 0f }; limiterDb = -0.5f; mbcRatio = 1.0f }, shape = RoundedCornerShape(20.dp), modifier = Modifier.weight(1f)) { Text("Скинути", color = PlumText) }
            Button(onClick = { onSave(initialPreset.copy(bandGainsDb = draftBands, limiterThresholdDb = limiterDb, mbcCompressionRatio = mbcRatio, isCustom = true)) }, shape = RoundedCornerShape(20.dp), modifier = Modifier.weight(1f)) { Text("Зберегти й увімкнути") }
        }
    }
}

@Composable
private fun EqSmoothCurveCanvas(bands: List<Float>, selectedIndex: Int, onSelectBand: (Int) -> Unit, onBandChange: (Int, Float) -> Unit, modifier: Modifier = Modifier) {
    fun yForDb(db: Float, top: Float, bottom: Float): Float = bottom - (((db + 12f) / 24f).coerceIn(0f, 1f)) * (bottom - top)
    fun dbForY(y: Float, top: Float, bottom: Float): Float = (((bottom - y) / (bottom - top).coerceAtLeast(1f)).coerceIn(0f, 1f)) * 24f - 12f

    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(PlumBg.copy(alpha = 0.65f))
            .pointerInput(bands.size) {
                detectTapGestures { offset ->
                    val padX = 18.dp.toPx()
                    val padY = 18.dp.toPx()
                    val stepX = ((size.width - padX * 2).coerceAtLeast(1f)) / (bands.size - 1).coerceAtLeast(1)
                    val idx = (((offset.x - padX) / stepX).roundToInt()).coerceIn(0, bands.lastIndex)
                    onSelectBand(idx)
                    onBandChange(idx, dbForY(offset.y, padY, size.height - padY))
                }
            }
            .pointerInput(bands.size) {
                var activeIdx = selectedIndex
                detectDragGestures(
                    onDragStart = { start ->
                        val padX = 18.dp.toPx()
                        val padY = 18.dp.toPx()
                        val stepX = ((size.width - padX * 2).coerceAtLeast(1f)) / (bands.size - 1).coerceAtLeast(1)
                        activeIdx = (((start.x - padX) / stepX).roundToInt()).coerceIn(0, bands.lastIndex)
                        onSelectBand(activeIdx)
                        onBandChange(activeIdx, dbForY(start.y, padY, size.height - padY))
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        onBandChange(activeIdx, dbForY(change.position.y, 18.dp.toPx(), size.height - 18.dp.toPx()))
                    }
                )
            }
    ) {
        val padX = 18.dp.toPx()
        val top = 18.dp.toPx()
        val bottom = size.height - top
        val left = padX
        val right = size.width - padX
        val stepX = ((right - left).coerceAtLeast(1f)) / (bands.size - 1).coerceAtLeast(1)

        listOf(-6f, 0f, 6f).forEach { level ->
            val y = yForDb(level, top, bottom)
            drawLine(color = if (level == 0f) PlumAccentSoft.copy(alpha = 0.45f) else PlumSubtext.copy(alpha = 0.14f), start = Offset(left, y), end = Offset(right, y), strokeWidth = if (level == 0f) 1.5.dp.toPx() else 1.dp.toPx())
        }

        val points = bands.mapIndexed { i, db -> Offset(left + i * stepX, yForDb(db, top, bottom)) }
        points.forEachIndexed { i, pt ->
            drawLine(color = if (i == selectedIndex) PlumAccent.copy(alpha = 0.35f) else PlumSubtext.copy(alpha = 0.12f), start = Offset(pt.x, top), end = Offset(pt.x, bottom), strokeWidth = 1.dp.toPx())
        }

        val curvePath = Path().apply {
            moveTo(points.first().x, points.first().y)
            for (i in 0 until points.lastIndex) {
                val p0 = points.getOrElse(i - 1) { points[i] }
                val p1 = points[i]
                val p2 = points[i + 1]
                val p3 = points.getOrElse(i + 2) { points[i + 1] }
                cubicTo(
                    p1.x + (p2.x - p0.x) / 6f,
                    (p1.y + (p2.y - p0.y) / 6f).coerceIn(top - 10.dp.toPx(), bottom + 10.dp.toPx()),
                    p2.x - (p3.x - p1.x) / 6f,
                    (p2.y - (p3.y - p1.y) / 6f).coerceIn(top - 10.dp.toPx(), bottom + 10.dp.toPx()),
                    p2.x,
                    p2.y
                )
            }
        }

        val fillPath = Path().apply {
            addPath(curvePath)
            lineTo(points.last().x, bottom)
            lineTo(points.first().x, bottom)
            close()
        }

        drawPath(path = fillPath, brush = Brush.verticalGradient(colors = listOf(PlumAccent.copy(alpha = 0.32f), Color.Transparent), startY = top, endY = bottom))
        drawPath(path = curvePath, color = PlumAccent, style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

        points.forEachIndexed { i, pt ->
            val isSel = i == selectedIndex
            drawCircle(color = if (isSel) Color(0xFFFFEFF4) else PlumAccent, radius = if (isSel) 6.dp.toPx() else 4.dp.toPx(), center = pt)
            if (isSel) drawCircle(color = PlumAccent.copy(alpha = 0.28f), radius = 12.dp.toPx(), center = pt)
        }
    }
}

@Composable
private fun BandFineWaveControl(bandLabel: String, gainDb: Float, onGainChange: (Float) -> Unit) {
    val norm = ((gainDb + 12f) / 24f).coerceIn(0f, 1f)
    val animatedNorm by animateFloatAsState(norm, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow), label = "band_wave_norm")

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Хвиля $bandLabel", style = MaterialTheme.typography.labelMedium, color = PlumSubtext)
            Text("${if (gainDb > 0f) "+" else ""}${((gainDb * 10f).roundToInt() / 10f)} dB", style = MaterialTheme.typography.labelMedium, color = PlumText)
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PlumBg.copy(alpha = 0.55f))
                .pointerInput(Unit) { detectTapGestures { pos -> onGainChange(((pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 24f - 12f) } }
                .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); onGainChange(((change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 24f - 12f) } }
        ) {
            val midY = size.height / 2f
            val waveAmp = (abs(animatedNorm - 0.5f) * 2f) * (size.height * 0.28f) + 2.dp.toPx()
            val path = Path()
            for (s in 0..48) {
                val frac = s / 48f
                val x = frac * size.width
                val y = midY + kotlin.math.sin(frac * Math.PI * 4.0).toFloat() * waveAmp
                if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path = path, color = PlumAccent.copy(alpha = 0.85f), style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round))
            drawCircle(color = Color(0xFFFFEFF4), radius = 6.dp.toPx(), center = Offset(animatedNorm * size.width, midY))
        }
    }
}

@Composable
private fun LimiterCurveCanvas(thresholdDb: Float, onThresholdChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(PlumBg.copy(alpha = 0.65f))
            .pointerInput(Unit) { detectTapGestures { pos -> onThresholdChange(((pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 6f - 6f) } }
            .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); onThresholdChange(((change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 6f - 6f) } }
    ) {
        val pad = 10.dp.toPx()
        val w = (size.width - pad * 2).coerceAtLeast(1f)
        val h = (size.height - pad * 2).coerceAtLeast(1f)
        val threshNorm = ((thresholdDb + 6f) / 6f).coerceIn(0f, 1f)
        val kneeX = pad + threshNorm * w
        val kneeY = size.height - pad - threshNorm * h
        val path = Path().apply {
            moveTo(pad, size.height - pad)
            cubicTo((kneeX - 10.dp.toPx()).coerceAtLeast(pad), (kneeY + 10.dp.toPx()).coerceAtMost(size.height - pad), kneeX, kneeY, kneeX, kneeY)
            cubicTo(kneeX + w * 0.15f, kneeY - 2.dp.toPx(), size.width - pad, kneeY, size.width - pad, kneeY)
        }
        drawPath(path = path, color = PlumAccent, style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round))
        drawCircle(color = Color(0xFFFFEFF4), radius = 5.dp.toPx(), center = Offset(kneeX, kneeY))
    }
}

@Composable
private fun MbcCompressionCurveCanvas(ratio: Float, onRatioChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(PlumBg.copy(alpha = 0.65f))
            .pointerInput(Unit) { detectTapGestures { pos -> onRatioChange(1f + ((pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 3f) } }
            .pointerInput(Unit) { detectDragGestures { change, _ -> change.consume(); onRatioChange(1f + ((change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)) * 3f) } }
    ) {
        val pad = 10.dp.toPx()
        val w = (size.width - pad * 2).coerceAtLeast(1f)
        val h = (size.height - pad * 2).coerceAtLeast(1f)
        val kneeFrac = 0.45f
        val kneeX = pad + w * kneeFrac
        val kneeY = size.height - pad - h * kneeFrac
        val safeRatio = ratio.coerceAtLeast(1f)
        val path = Path().apply {
            moveTo(pad, size.height - pad)
            lineTo(kneeX, kneeY)
            for (i in 1..24) {
                val t = i / 24f
                val inSpan = w * (1f - kneeFrac) * t
                val outSpan = (w * (1f - kneeFrac) * (t.toDouble().pow(1.0 / safeRatio))).toFloat().coerceAtMost(h * (1f - kneeFrac))
                lineTo(kneeX + inSpan, (kneeY - outSpan).coerceAtLeast(pad))
            }
        }
        drawPath(path = path, color = PlumAccent, style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(color = Color(0xFFFFEFF4), radius = 5.dp.toPx(), center = Offset(kneeX, kneeY))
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
