package com.myvideorecorder

import android.os.Bundle
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.media.projection.MediaProjectionManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Bg = Color(0xFF09090C)
private val Panel = Color(0xFF17171D)
private val Panel2 = Color(0xFF22212A)
private val Muted = Color(0xFFA6A2AD)
private val Pink = Color(0xFFE92D78)
private val Purple = Color(0xFF9B72E8)
private val Accent = Brush.horizontalGradient(listOf(Color(0xFFE52E78), Color(0xFFFF7043)))

private data class Destination(val title: String, val detail: String, val icon: ImageVector, val route: String)

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_VOICE_STUDIO = "com.myvideorecorder.extra.OPEN_VOICE_STUDIO"
    }

    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_START
                putExtra("resultCode", result.resultCode)
                putExtra("projectionData", result.data)
                putExtra("micEnabled", getSharedPreferences("recorder_settings", MODE_PRIVATE).getBoolean("mic_enabled", true))
                putExtra("voiceEffect", getSharedPreferences("recorder_settings", MODE_PRIVATE).getString("voice_effect", "Обычный голос") ?: "Обычный голос")
                putExtra("noiseReductionEnabled", getSharedPreferences("recorder_settings", MODE_PRIVATE).getBoolean("noise_reduction_enabled", true))
                putExtra("voiceIsolationEnabled", getSharedPreferences("recorder_settings", MODE_PRIVATE).getBoolean("voice_lock_enabled", false))
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        } else {
            Toast.makeText(this, "Запись экрана не разрешена", Toast.LENGTH_SHORT).show()
        }
    }

    private val microphonePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestScreenCapture()
        else Toast.makeText(this, "Для записи голоса нужно разрешить доступ к микрофону", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                RecorderDesignApp(
                    initialPage = if (intent.getBooleanExtra(EXTRA_OPEN_VOICE_STUDIO, false)) "Voice Studio" else "Главная",
                    onStartRecording = { beginRecording() }
                )
            }
        }
    }

    private fun beginRecording() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разреши MyVideoRecorder показываться поверх других приложений, затем нажми «Начать запись» ещё раз", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val micEnabled = getSharedPreferences("recorder_settings", MODE_PRIVATE).getBoolean("mic_enabled", true)
        if (micEnabled && ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            microphonePermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
        } else {
            requestScreenCapture()
        }
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }
}

@Composable
private fun RecorderDesignApp(initialPage: String, onStartRecording: () -> Unit) {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("recorder_settings", android.content.Context.MODE_PRIVATE) }
    var page by remember { mutableStateOf(initialPage) }
    var pageHistory by remember { mutableStateOf(listOf<String>()) }
    fun navigateTo(destination: String) {
        if (destination != page) {
            pageHistory = pageHistory + page
            page = destination
        }
    }
    fun navigateBack() {
        val previousPage = pageHistory.lastOrNull() ?: "Главная"
        pageHistory = if (pageHistory.isNotEmpty()) pageHistory.dropLast(1) else emptyList()
        page = previousPage
    }
    var selectedEffect by remember { mutableStateOf(preferences.getString("voice_effect", "Обычный голос") ?: "Обычный голос") }
    var noiseReductionEnabled by remember { mutableStateOf(preferences.getBoolean("noise_reduction_enabled", true)) }
    var voiceLockEnrolled by remember { mutableStateOf(VoiceLockEmbeddingStore.isEnrolled(context)) }
    var voiceLockEnabled by remember { mutableStateOf(preferences.getBoolean("voice_lock_enabled", false) && voiceLockEnrolled) }
    var voiceLockBusy by remember { mutableStateOf(false) }
    var voiceLockStatus by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val destinations = listOf(
        Destination("Галерея", "Записи и скриншоты", Icons.Rounded.Collections, "Галерея"),
        Destination("Voice Studio", "Эффекты и обработка голоса", Icons.Rounded.GraphicEq, "Voice Studio"),
        Destination("Видеоредактор", "Монтаж и оформление", Icons.Rounded.Movie, "Видеоредактор"),
        Destination("Звуковая панель", "Звуки и быстрые эффекты", Icons.Rounded.Mic, "Звуковая панель"),
        Destination("Facecam", "Камера поверх записи", Icons.Rounded.CameraAlt, "Facecam"),
        Destination("Плавающая панель", "Управление поверх приложений", Icons.Rounded.VideoCameraBack, "Плавающая панель"),
        Destination("Рисование", "Инструменты аннотаций", Icons.Rounded.Brush, "Рисование"),
        Destination("Субтитры", "Текст и оформление", Icons.Rounded.Subtitles, "Субтитры"),
        Destination("Обложки", "Создание обложки видео", Icons.Rounded.Image, "Обложки"),
        Destination("Приватность", "Защита и видимость записей", Icons.Rounded.Shield, "Приватность"),
        Destination("Настройки", "Качество записи и приложение", Icons.Rounded.Settings, "Настройки")
    )
    Surface(Modifier.fillMaxSize(), color = Bg) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            if (page == "Главная") {
                TopBar(page) { navigateTo("Настройки") }
            } else {
                Row(
                    Modifier.fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(48.dp).clickable { navigateBack() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.ArrowBack, "Назад", tint = Color.White,
                            modifier = Modifier.size(25.dp))
                    }
                    Text(page, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 14.dp))
                    Spacer(Modifier.weight(1f))
                    if (page in listOf("Галерея", "Инструменты", "Профиль")) {
                        Icon(Icons.Rounded.Settings, "Настройки", tint = Color.White,
                            modifier = Modifier.clickable { navigateTo("Настройки") }.size(24.dp))
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (page) {
                    "Главная" -> HomeScreen(destinations, onStartRecording) { navigateTo(it) }
                    "Галерея" -> GalleryScreen()
                    "Инструменты" -> ToolsScreen(destinations) { navigateTo(it) }
                    "Профиль" -> PremiumScreen()
                    "Voice Studio" -> VoiceStudioScreen(
                        selectedEffect,
                        noiseReductionEnabled,
                        voiceLockEnabled,
                        voiceLockEnrolled,
                        voiceLockBusy,
                        voiceLockStatus,
                        selectEffect = {
                            selectedEffect = it
                            preferences.edit().putString("voice_effect", it).apply()
                            context.startService(Intent(context, RecordingService::class.java).apply {
                                action = RecordingService.ACTION_SET_VOICE_EFFECT
                                putExtra("voiceEffect", it)
                            })
                        },
                        setNoiseReduction = {
                            noiseReductionEnabled = it
                            preferences.edit().putBoolean("noise_reduction_enabled", it).apply()
                            context.startService(Intent(context, RecordingService::class.java).apply {
                                action = RecordingService.ACTION_SET_NOISE_REDUCTION
                                putExtra("noiseReductionEnabled", it)
                            })
                        },
                        setVoiceLockEnabled = {
                            voiceLockEnabled = it
                            preferences.edit().putBoolean("voice_lock_enabled", it).apply()
                        },
                        enrollVoice = {
                            if (!voiceLockBusy) {
                                voiceLockBusy = true
                                voiceLockStatus = "Подготовка записи образца..."
                                scope.launch {
                                    try {
                                        val enrollmentModel = withContext(Dispatchers.IO) {
                                            VoiceLockModels.ensureEnrollmentModel(context)
                                        }
                                        voiceLockStatus = "Говори обычным голосом примерно 5 секунд, без музыки и телевизора."
                                        val embedding = withContext(Dispatchers.IO) {
                                            VoiceLockEnrollment.recordAndEmbed(context, enrollmentModel)
                                        }
                                        VoiceLockEmbeddingStore.save(context, embedding)
                                        voiceLockEnrolled = true
                                        voiceLockEnabled = true
                                        preferences.edit().putBoolean("voice_lock_enabled", true).apply()
                                        voiceLockStatus = "Образец сохранён только на этом устройстве."
                                    } catch (error: Exception) {
                                        voiceLockStatus = error.message ?: "Не удалось записать образец голоса."
                                    } finally {
                                        voiceLockBusy = false
                                    }
                                }
                            }
                        },
                        clearVoice = {
                            VoiceLockEmbeddingStore.clear(context)
                            voiceLockEnrolled = false
                            voiceLockEnabled = false
                            voiceLockStatus = "Образец удалён с устройства."
                        }
                    )
                    "Видеоредактор" -> EditorScreen()
                    "Звуковая панель" -> SoundboardScreen()
                    "Facecam" -> FacecamScreen()
                    "Плавающая панель" -> FloatingPanelScreen()
                    "Рисование" -> DrawingScreen()
                    "Субтитры" -> SubtitlesScreen()
                    "Обложки" -> ThumbnailScreen()
                    "Приватность" -> PrivacyScreen()
                    "Настройки" -> SettingsScreen()
                    else -> HomeScreen(destinations, onStartRecording) { navigateTo(it) }
                }
            }
            if (page in listOf("Главная", "Галерея", "Инструменты", "Профиль")) {
                BottomNavigation(page) { navigateTo(it) }
            }
        }
    }
}

@Composable
private fun TopBar(title: String, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 13.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
        Icon(Icons.Rounded.Settings, "Настройки", tint = Color.White, modifier = Modifier.size(24.dp).clickable { onSettings() })
    }
}

@Composable
private fun HomeScreen(destinations: List<Destination>, onStartRecording: () -> Unit, open: (String) -> Unit) {
    val homeItems = destinations.filter { it.title in listOf("Галерея", "Voice Studio", "Видеоредактор", "Звуковая панель") }
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("♛", color = Color(0xFFFFB33D), fontSize = 23.sp)
                    Icon(Icons.Rounded.Settings, "Настройки", tint = Color.White, modifier = Modifier.clickable { open("Настройки") }.size(23.dp))
                }
                Box(Modifier.padding(top = 4.dp).size(70.dp).background(Accent, RoundedCornerShape(22.dp)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Videocam, null, tint = Color.White, modifier = Modifier.size(42.dp))
                }
                Text("MyVideoRecorder", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
                Text("Записывай. Редактируй. Делись.", color = Muted, fontSize = 12.sp)
            }
        }
        item {
            Box(Modifier.fillMaxWidth().height(58.dp).background(Accent, RoundedCornerShape(30.dp)) .clickable { onStartRecording() }, contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.FiberManualRecord, null, tint = Color.White)
                    Text("  Начать запись", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        }
        item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { homeItems.take(2).forEach { d -> FeatureTile(d, Modifier.weight(1f).height(104.dp)) { open(d.route) } } } }
        item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { homeItems.drop(2).forEach { d -> FeatureTile(d, Modifier.weight(1f).height(104.dp)) { open(d.route) } } } }
        item {
            Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(20.dp)).padding(16.dp)) {
                Text("Полезные функции", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    QuickAction("Качество звука", Icons.Rounded.Mic, Modifier.weight(1f)) { open("Настройки") }
                    QuickAction("Приватность", Icons.Rounded.Shield, Modifier.weight(1f)) { open("Приватность") }
                }
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    QuickAction("Производительность", Icons.Rounded.Bolt, Modifier.weight(1f)) { open("Настройки") }
                    QuickAction("Облачное хранилище", Icons.Rounded.Cloud, Modifier.weight(1f)) { open("Профиль") }
                }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(20.dp)).clickable { open("Профиль") }.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("♛", color = Color(0xFFFFB33D), fontSize = 28.sp)
                Text("Премиум-доступ", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Text("Откройте все возможности MyVideoRecorder", color = Muted, fontSize = 12.sp)
                Text("Подробнее →", color = Pink, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@Composable private fun SectionTitle(text: String) {
    Text(text, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun QuickAction(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.background(Panel, RoundedCornerShape(18.dp)).clickable { onClick() }.padding(13.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = Purple, modifier = Modifier.size(24.dp))
        Text(label, color = Color.White, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun FeatureTile(d: Destination, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.fillMaxWidth().height(112.dp).background(Panel, RoundedCornerShape(18.dp))
        .clickable { onClick() }.padding(14.dp), verticalArrangement = Arrangement.Center) {
        Icon(d.icon, null, tint = Purple, modifier = Modifier.size(23.dp))
        Spacer(Modifier.height(8.dp))
        Text(d.title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        Text(d.detail, color = Muted, fontSize = 10.sp, maxLines = 1)
    }
}

@Composable
private fun ToolsScreen(destinations: List<Destination>, open: (String) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Инструменты для записи, звука и оформления видео.", color = Muted, fontSize = 13.sp) }
        items(items = destinations) { d -> FeatureTile(d, Modifier.fillMaxWidth().height(84.dp)) { open(d.route) } }
    }
}

@Composable
private fun GalleryScreen() {
    var tab by remember { mutableStateOf("Все") }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Галерея", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Row {
                Icon(Icons.Rounded.Search, "Поиск", tint = Color.White, modifier = Modifier.padding(7.dp))
                Icon(Icons.Rounded.MoreVert, "Ещё", tint = Color.White, modifier = Modifier.padding(7.dp))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            listOf("Все", "Видео", "Скриншоты").forEach { label ->
                Column(Modifier.clickable { tab = label }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, color = if (tab == label) Pink else Muted, fontSize = 13.sp)
                    if (tab == label) Box(Modifier.padding(top = 6.dp).width(28.dp).height(2.dp).background(Pink))
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxSize().background(Panel, RoundedCornerShape(20.dp)), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.VideoLibrary, null, tint = Purple, modifier = Modifier.size(48.dp))
                Text("Здесь появятся ваши записи", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                Text("Пока нет материалов в разделе «$tab».", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun VoiceStudioScreen(
    effect: String,
    noiseReductionEnabled: Boolean,
    voiceLockEnabled: Boolean,
    voiceLockEnrolled: Boolean,
    voiceLockBusy: Boolean,
    voiceLockStatus: String,
    selectEffect: (String) -> Unit,
    setNoiseReduction: (Boolean) -> Unit,
    setVoiceLockEnabled: (Boolean) -> Unit,
    enrollVoice: () -> Unit,
    clearVoice: () -> Unit
) {
    val context = LocalContext.current
    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) enrollVoice()
        else Toast.makeText(context, "Для образца голоса нужен доступ к микрофону", Toast.LENGTH_LONG).show()
    }
    val effects = listOf("Обычный голос", "Робот", "Мультяшный", "Анонимный", "Взрослый голос", "Низкий", "Высокий", "Инопланетянин", "Радио")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        Box(Modifier.fillMaxWidth().height(110.dp).background(Panel, RoundedCornerShape(22.dp)), contentAlignment = Alignment.Center) {
            Text("〰  〰〰〰〰  〰〰〰  〰", color = Pink, fontSize = 24.sp)
        }
        Text("Шумоподавление", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 15.dp, bottom = 8.dp))
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp).background(Panel, RoundedCornerShape(15.dp)).clickable { setNoiseReduction(!noiseReductionEnabled) }.padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Очищать голос от фонового шума", color = Color.White, fontSize = 13.sp)
                Text(if (noiseReductionEnabled) "Включено" else "Выключено", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp))
            }
            Switch(checked = noiseReductionEnabled, onCheckedChange = setNoiseReduction)
        }
        Text("Работа базового шумоподавления зависит от поддержки аудиоэффекта на устройстве.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(bottom = 10.dp))

        Text("AI-изоляция моего голоса", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 5.dp, bottom = 8.dp))
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp).background(Panel, RoundedCornerShape(15.dp)).padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Оставлять мой голос, подавлять чужую речь", color = Color.White, fontSize = 13.sp)
                Text(
                    if (voiceLockEnrolled) "Образец голоса готов" else "Сначала запиши образец голоса",
                    color = Muted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
            Switch(
                checked = voiceLockEnabled,
                enabled = voiceLockEnrolled && !voiceLockBusy,
                onCheckedChange = setVoiceLockEnabled
            )
        }
        Button(
            onClick = {
                if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    enrollVoice()
                } else {
                    microphonePermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                }
            },
            enabled = !voiceLockBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (voiceLockEnrolled) "Перезаписать образец голоса" else "Записать образец голоса · 5 секунд")
        }
        if (voiceLockBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        if (voiceLockStatus.isNotBlank()) {
            Text(voiceLockStatus, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
        }
        if (voiceLockEnrolled) {
            TextButton(
                onClick = clearVoice,
                enabled = !voiceLockBusy,
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Удалить образец голоса", color = Muted)
            }
        }
        Text(
            "Образец и обработка остаются на устройстве. Во время записи модель пытается выделять именно твой голос; полное удаление всех посторонних звуков не гарантируется.",
            color = Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
        )

        Text("Изменение голоса", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp))
        effects.forEachIndexed { index, name ->
            val selected = effect == name
            Row(Modifier.fillMaxWidth().padding(bottom = 7.dp).background(if (selected) Pink.copy(alpha = 0.13f) else Panel, RoundedCornerShape(15.dp))
                .clickable { selectEffect(name) }.padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (name) {
                        "Обычный голос" -> "🎙"
                        "Робот" -> "🤖"
                        "Мультяшный" -> "🐱"
                        "Анонимный" -> "◈"
                        "Взрослый голос" -> "▾"
                        "Низкий" -> "〰"
                        "Высокий" -> "↑"
                        "Инопланетянин" -> "👽"
                        else -> "▣"
                    },
                    fontSize = 20.sp,
                    modifier = Modifier.width(38.dp)
                )
                Text(name, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                if (selected) Icon(Icons.Rounded.Check, null, tint = Pink)
            }
        }
        Text(
            "Выбранный эффект применяется к микрофону во время записи. Его можно переключать прямо во время записи.",
            color = Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 14.dp, bottom = 16.dp)
        )
    }
}

@Composable
private fun EditorScreen() {
    var tool by remember { mutableStateOf("Обрезка") }
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Редактор", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Text("Экспорт", color = Color.White, modifier = Modifier.background(Accent, RoundedCornerShape(20.dp)).clickable { }.padding(horizontal = 18.dp, vertical = 9.dp), fontSize = 13.sp)
        }
        Box(Modifier.fillMaxWidth().weight(1f).padding(top = 14.dp).background(Panel, RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.Movie, null, tint = Purple, modifier = Modifier.size(48.dp))
                Text("Предпросмотр видео", color = Color.White, modifier = Modifier.padding(top = 10.dp))
                Text("Выберите запись из галереи", color = Muted, fontSize = 12.sp)
            }
        }
        Text("00:00  /  00:00", color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(top = 12.dp))
        Row(Modifier.fillMaxWidth().height(56.dp).padding(top = 8.dp).background(Panel2, RoundedCornerShape(12.dp)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Text("▶     ━━━━━━━━━━━━━━━━━━━━━", color = Pink)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            listOf("Обрезка", "Музыка", "Текст", "Стикеры", "Фильтры").forEach { Chip(it, tool == it) { tool = it } }
        }
        Text("Выбрано: $tool · Инструменты монтажа пока демонстрационные.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
    }
}

@Composable
private fun SoundboardScreen() {
    val sounds = listOf("Аплодисменты", "Фанфары", "Смешной звук", "Уведомление", "Переход", "Эхо")
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text("Звуки для быстрого добавления в ролик", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(16.dp))
        sounds.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                row.forEach { s ->
                    Column(Modifier.weight(1f).height(105.dp).background(Panel, RoundedCornerShape(18.dp))
                        .clickable { }.padding(14.dp), verticalArrangement = Arrangement.Center) {
                        Icon(Icons.Rounded.GraphicEq, null, tint = Purple)
                        Text(s, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
        Text("Звуковая библиотека и воспроизведение будут подключены позже.", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun FacecamScreen() {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        PreviewPanel("Facecam", "Предпросмотр камеры")
        SettingRow("Круглая рамка", "Оформление окна камеры")
        SettingRow("Положение", "Перетаскивание во время записи")
        SettingRow("Размер окна", "Настройка размера Facecam")
        Text("Камера не запускается в режиме макета.", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun FloatingPanelScreen() {
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Text("Предпросмотр плавающей панели", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(18.dp))
        Box(Modifier.fillMaxWidth().height(390.dp).background(Brush.linearGradient(listOf(Color(0xFF242638), Color(0xFF16151D), Color(0xFF34212E))), RoundedCornerShape(26.dp)), contentAlignment = Alignment.Center) {
            Column(Modifier.padding(18.dp).background(Color(0xFF09090D), RoundedCornerShape(26.dp)).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.width(38.dp).height(4.dp).background(Muted, RoundedCornerShape(4.dp)))
                Row(Modifier.padding(top = 16.dp).background(Panel, RoundedCornerShape(30.dp)).padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.FiberManualRecord, null, tint = Pink, modifier = Modifier.size(12.dp))
                    Text("  00:00:24", color = Color.White, fontSize = 13.sp)
                    Icon(Icons.Rounded.ExpandMore, null, tint = Muted)
                }
                val controls = listOf(
                    Triple(Icons.Rounded.Pause, "Пауза", Pink), Triple(Icons.Rounded.PlayArrow, "Продолжить", Purple), Triple(Icons.Rounded.Stop, "Стоп", Pink),
                    Triple(Icons.Rounded.CameraAlt, "Скриншот", Purple), Triple(Icons.Rounded.Mic, "Микрофон", Purple), Triple(Icons.Rounded.GraphicEq, "Голос", Pink),
                    Triple(Icons.Rounded.Brush, "Рисование", Purple), Triple(Icons.Rounded.VisibilityOff, "Скрыть", Purple), Triple(Icons.Rounded.Settings, "Настройки", Pink)
                )
                controls.chunked(3).forEach { line ->
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.SpaceAround) {
                        line.forEach { (ic, label, tint) ->
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(46.dp).background(Panel, CircleShape), contentAlignment = Alignment.Center) {
                                    Icon(ic, null, tint = tint, modifier = Modifier.size(23.dp))
                                }
                                Text(label, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                    }
                }
            }
        }
        Text("Это макет. Для работы поверх других приложений позже понадобится отдельное разрешение Android.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 14.dp))
    }
}

@Composable private fun RoundControl(icon: ImageVector, color: Color) {
    Box(Modifier.size(42.dp).background(color, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White)
    }
}

@Composable
private fun DrawingScreen() {
    var colorName by remember { mutableStateOf("Розовый") }
    var thickness by remember { mutableStateOf(0.45f) }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Panel, RoundedCornerShape(20.dp)),
            contentAlignment = Alignment.Center) {
            Text("Область для рисования поверх экрана", color = Muted, fontSize = 13.sp)
        }
        Text("Цвет кисти", color = Color.White, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 16.dp, bottom = 10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Розовый", "Фиолетовый", "Белый", "Жёлтый").forEach { Chip(it, colorName == it) { colorName = it } }
        }
        Text("Толщина линии", color = Color.White, modifier = Modifier.padding(top = 12.dp))
        Slider(value = thickness, onValueChange = { thickness = it })
    }
}

@Composable
private fun SubtitlesScreen() {
    var style by remember { mutableStateOf("Минимализм") }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        PreviewPanel("Пример субтитров", "Текст появится здесь")
        Text("Стиль субтитров", color = Color.White, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 18.dp, bottom = 12.dp))
        listOf("Минимализм", "Выделенный", "Кинематографичный").forEach {
            SettingRow(it, if (style == it) "Выбранный стиль" else "Нажмите для выбора",
                trailing = if (style == it) "✓" else "›") { style = it }
        }
        Text("Автоматическое распознавание речи будет отдельной функцией.", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun ThumbnailScreen() {
    var template by remember { mutableStateOf("Градиент") }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Box(Modifier.fillMaxWidth().height(190.dp).background(Accent, RoundedCornerShape(22.dp)),
            contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.Image, null, tint = Color.White, modifier = Modifier.size(42.dp))
                Text("МОЯ ОБЛОЖКА", color = Color.White, fontWeight = FontWeight.Black, fontSize = 23.sp)
            }
        }
        Text("Шаблоны", color = Color.White, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 20.dp, bottom = 10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Градиент", "Тёмный", "Яркий").forEach { Chip(it, template == it) { template = it } }
        }
        SettingRow("Добавить текст", "Заголовок обложки")
        SettingRow("Выбрать кадр", "Использовать кадр из видео")
        Text("Редактирование и экспорт будут добавлены позднее.", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun PrivacyScreen() {
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        SettingRow("Локальное хранение", "Записи сохраняются на устройстве")
        SettingRow("Скрывать уведомления", "Только если это поддерживает Android")
        SettingRow("Папка сохранения", "Выбор расположения файлов")
        SettingRow("Защита приватных записей", "Экран блокировки приложения")
        Text("Доступность функций зависит от версии Android и разрешений системы.",
            color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 12.dp))
    }
}

@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val preferences = remember { context.getSharedPreferences("recorder_settings", android.content.Context.MODE_PRIVATE) }
    var mic by remember { mutableStateOf(preferences.getBoolean("mic_enabled", true)) }
    var systemAudio by remember { mutableStateOf(true) }
    var hideNotifications by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 24.dp)) {
        Text("Видео", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
        SettingRow("Разрешение", "1080p", "›")
        SettingRow("FPS", "60 FPS", "›")
        SettingRow("Битрейт", "Высокий", "›")
        Text("Аудио", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp, bottom = 8.dp))
        ToggleRow("Микрофон", mic) {
            mic = it
            preferences.edit().putBoolean("mic_enabled", it).apply()
        }
        ToggleRow("Системный звук", systemAudio) { systemAudio = it }
        SettingRow("Голосовой эффект", "Робот", "›")
        Text("Дополнительно", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 14.dp, bottom = 8.dp))
        SettingRow("Таймер записи", "3 сек.", "›")
        SettingRow("Ориентация", "Авто", "›")
        ToggleRow("Скрывать уведомления", hideNotifications) { hideNotifications = it }
        Text("Системный звук и дополнительные параметры пока не подключены.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 12.dp))
    }
}

@Composable
private fun PremiumScreen() {
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(26.dp))
        Text("♛", color = Color(0xFFFFB33D), fontSize = 58.sp)
        Text("Премиум-доступ", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Откройте все возможности MyVideoRecorder", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Column(Modifier.fillMaxWidth().padding(top = 24.dp).background(Panel, RoundedCornerShape(22.dp)).padding(18.dp)) {
            listOf("Без рекламы", "Расширенные эффекты голоса", "Больше инструментов", "Высокое качество записи").forEach {
                Row(Modifier.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = Pink, modifier = Modifier.size(18.dp))
                    Text(it, color = Color.White, fontSize = 13.sp, modifier = Modifier.padding(start = 10.dp))
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.fillMaxWidth().height(54.dp).background(Accent, RoundedCornerShape(28.dp)).clickable { }, contentAlignment = Alignment.Center) {
            Text("Оформить подписку", color = Color.White, fontWeight = FontWeight.Bold)
        }
        Text("Узнать больше", color = Pink, fontSize = 13.sp, modifier = Modifier.padding(18.dp))
        Text("Экран демонстрационный. Подписка и платежи не подключены.", color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun PreviewPanel(title: String, subtitle: String) {
    Box(Modifier.fillMaxWidth().height(190.dp).background(Panel, RoundedCornerShape(22.dp)),
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.CameraAlt, null, tint = Purple, modifier = Modifier.size(40.dp))
            Text(title, color = Color.White, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 10.dp))
            Text(subtitle, color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun SettingRow(title: String, detail: String, trailing: String = "›", onClick: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp).background(Panel, RoundedCornerShape(15.dp))
        .clickable { onClick() }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp))
        }
        Text(trailing, color = Purple, fontSize = 17.sp)
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Panel, RoundedCornerShape(15.dp))
        .padding(horizontal = 14.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier.background(if (selected) Purple.copy(alpha = 0.24f) else Panel, RoundedCornerShape(14.dp))
        .clickable { onClick() }.padding(horizontal = 13.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(text, color = if (selected) Color.White else Muted, fontSize = 12.sp)
    }
}

@Composable
private fun BottomNavigation(current: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.CenterVertically) {
        val navItems = listOf(
            Triple("Главная", Icons.Rounded.Home, "Главная"),
            Triple("Галерея", Icons.Rounded.Collections, "Галерея"),
            Triple("Инструменты", Icons.Rounded.Tune, "Инструменты"),
            Triple("Профиль", Icons.Rounded.Shield, "Профиль")
        )
        navItems.forEach { (label, icon, route) ->
            Column(Modifier.clickable { onSelect(route) }.padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icon, null, tint = if (current == route) Pink else Muted, modifier = Modifier.size(21.dp))
                Text(label, color = if (current == route) Pink else Muted, fontSize = 10.sp)
            }
        }
    }
}
