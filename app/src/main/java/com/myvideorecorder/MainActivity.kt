package com.myvideorecorder

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Audio波
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VideoCameraBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Canvas = Color(0xFF101014)
private val Panel = Color(0xFF1B1A20)
private val Muted = Color(0xFFA6A2AD)
private val AccentStart = Color(0xFFFF456F)
private val AccentEnd = Color(0xFF8B55FF)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MyVideoRecorderApp()
            }
        }
    }
}

private data class Feature(
    val title: String,
    val subtitle: String,
    val icon: ImageVector
)

@Composable
private fun MyVideoRecorderApp() {
    val features = listOf(
        Feature("Мои записи", "Видео и скриншоты", Icons.Rounded.Collections),
        Feature("Изменение голоса", "Voice Studio", Icons.Rounded.Mic),
        Feature("Видеоредактор", "Монтаж видео", Icons.Rounded.Movie),
        Feature("Инструменты", "Звуки и эффекты", Icons.Rounded.Edit),
        Feature("Facecam", "Камера поверх экрана", Icons.Rounded.VideoCameraBack),
        Feature("Настройки", "Качество и управление", Icons.Rounded.Settings)
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Canvas
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 22.dp, vertical = 18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "MyVideoRecorder",
                    color = Color.White,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "Настройки",
                    tint = Muted
                )
            }

            Spacer(Modifier.height(28.dp))

            Text(
                text = "Записывай. Редактируй. Делись.",
                color = Muted,
                fontSize = 14.sp
            )

            Spacer(Modifier.height(20.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Panel, RoundedCornerShape(24.dp))
                    .padding(20.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .background(
                                Brush.linearGradient(listOf(AccentStart, AccentEnd)),
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VideoCameraBack,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Column(Modifier.padding(start = 16.dp)) {
                        Text("Готово к записи", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("Экран устройства", color = Muted, fontSize = 13.sp)
                    }
                }

                Spacer(Modifier.height(22.dp))

                Button(
                    onClick = { /* MediaProjection flow will be added in the recording milestone. */ },
                    modifier = Modifier.fillMaxWidth().height(54.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Brush.horizontalGradient(listOf(AccentStart, AccentEnd))),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("●  Начать запись", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Spacer(Modifier.height(22.dp))

            Text("Инструменты", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(12.dp))

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(features) { feature ->
                    FeatureTile(feature)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.SpaceAround
            ) {
                Text("Главная", color = AccentStart, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text("Галерея", color = Muted, fontSize = 12.sp)
                Text("Инструменты", color = Muted, fontSize = 12.sp)
                Text("Профиль", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun FeatureTile(feature: Feature) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(112.dp)
            .background(Panel, RoundedCornerShape(20.dp))
            .clickable { /* Feature destinations will be wired in later milestones. */ }
            .padding(16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = feature.icon,
            contentDescription = null,
            tint = AccentEnd,
            modifier = Modifier.size(25.dp)
        )
        Spacer(Modifier.height(10.dp))
        Text(feature.title, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 14.sp)
        Text(feature.subtitle, color = Muted, fontSize = 11.sp)
    }
}
