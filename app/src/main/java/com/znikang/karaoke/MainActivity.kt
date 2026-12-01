package com.znikang.karaoke

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { KaraokeApp() }
    }

    override fun onStart() {
        super.onStart()
        App.visible = true
    }

    override fun onStop() {
        App.visible = false
        super.onStop()
    }
}

private val Colors = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    background = Bg,
    surface = Panel,
    onBackground = TextMain,
    onSurface = TextMain,
)

@Composable
fun KaraokeApp(vm: KaraokeViewModel = viewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    // 加入歌曲 (several at once): into the library and the queue.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addFiles(uris)
    }
    val onPick = { pick.launch(arrayOf("audio/*")) }

    // Android 13+: the separation progress notification needs permission (it runs either way).
    val context = LocalContext.current
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    var settings by remember { mutableStateOf(false) }
    val onSettings = { settings = true }
    var songList by remember { mutableStateOf(false) }  // 歌單 sheet on the wide stage
    val onSongList = { songList = true }
    var lyricsSheet by remember { mutableStateOf(false) }  // 歌詞: search / timing
    val onLyrics = { lyricsSheet = true }

    val subtitle by vm.subtitle.collectAsStateWithLifecycle()

    // 接電視: the stage goes to the TV, the phone keeps the controls.
    val tv = rememberTvDisplay()
    if (tv != null) TvPresentation(tv, vm)

    KeepScreenOn(s.playing)
    CompositionLocalProvider(LocalSubtitle provides subtitle) {
    MaterialTheme(colorScheme = Colors) {
        // Decided by the window we actually get, not the Configuration: on a
        // Fold the Configuration was not updated when folding back to the cover
        // screen. Landscape, or a Fold opened up: the whole screen is the stage.
        BoxWithConstraints(Modifier.fillMaxSize().background(Bg)) {
            // With a TV the phone is the remote: the controls layout, whatever its shape.
            val wide = tv == null && (maxWidth > maxHeight || maxWidth >= 600.dp)
            Immersive(wide)
            if (wide) WideLayout(s, vm, onSongList, onSettings, onLyrics) else PortraitLayout(s, vm, onPick, onSettings, onLyrics, tv)
        }
        // Kept out of the floating controls, which hide themselves while singing.
        if (settings) SettingsSheet(vm) { settings = false }
        if (songList) SongListSheet(vm, onPick) { songList = false }
        if (lyricsSheet) LyricsSheet(vm) { lyricsSheet = false }
    }
    }
}

/** 手機直式: stage on top, controls below. */
@Composable
private fun PortraitLayout(
    s: KaraokeState, vm: KaraokeViewModel, onPick: () -> Unit, onSettings: () -> Unit, onLyrics: () -> Unit,
    tv: android.view.Display? = null,
) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        if (tv != null) TvBanner(tv, s, Modifier.fillMaxWidth().height(120.dp))
        else Stage(s, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
        Spacer(Modifier.height(16.dp))
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(
                s.title.ifEmpty { "還沒點歌" },
                color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
            StatusLine(s, vm)
            Spacer(Modifier.height(12.dp))
            Transport(s, vm)
            Spacer(Modifier.height(8.dp))
            TransportButtons(s, vm)
        }
        Spacer(Modifier.height(8.dp))
        SongPanel(vm, onPick, Modifier.weight(1f)) {
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SongButtons(s, vm, "加入歌曲", onPick, onSettings, onLyrics)
                KeyTempo(s, vm)
                GuideSlider(s, vm)
                BgButton(s, vm)
            }
        }
    }
}

/** 橫式／折疊機打開: full-screen stage, controls float on top (tap to show / hide). */
@Composable
private fun WideLayout(s: KaraokeState, vm: KaraokeViewModel, onSongList: () -> Unit, onSettings: () -> Unit, onLyrics: () -> Unit) {
    var controls by remember { mutableStateOf(true) }
    // Hide the controls a few seconds after the last tap while singing.
    LaunchedEffect(controls, s.playing) {
        if (controls && s.playing) {
            delay(4000)
            controls = false
        }
    }
    Box(
        Modifier.fillMaxSize().clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
        ) { controls = !controls },
    ) {
        Stage(s, Modifier.fillMaxSize())
        AnimatedVisibility(
            visible = controls || s.status != KaraokeState.Status.Ready,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Bg.copy(alpha = 0.92f))))
                    .navigationBarsPadding()
                    .padding(horizontal = 32.dp, vertical = 20.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        s.title.ifEmpty { "還沒點歌" },
                        color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    StatusLine(s, vm)
                }
                Transport(s, vm)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TransportButtons(s, vm)
                    Spacer(Modifier.weight(1f))
                    SongButtons(s, vm, "歌單", onSongList, onSettings, onLyrics)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    KeyTempo(s, vm)
                    Spacer(Modifier.width(12.dp))
                    BgButton(s, vm)
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.weight(1f)) { GuideSlider(s, vm) }
                }
            }
        }
    }
}

/** 歌單 on the wide stage: the same 排隊 / 曲庫 as in portrait. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SongListSheet(vm: KaraokeViewModel, onAddFiles: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg) {
        SongPanel(vm, onAddFiles, Modifier.fillMaxWidth().fillMaxHeight(0.85f))
    }
}

@Composable
private fun StatusLine(s: KaraokeState, vm: KaraokeViewModel) {
    when (s.status) {
        KaraokeState.Status.Loading -> Column {
            Text(s.message, color = TextDim, fontSize = 13.sp)
            LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.width(200.dp).padding(top = 4.dp))
        }
        KaraokeState.Status.Error -> Text(s.message, color = Color(0xFFFF6B6B), fontSize = 13.sp)
        KaraokeState.Status.Ready -> when (val sep = s.separation) {
            is SepState.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("${sep.stage} ${(sep.progress * 100).toInt()}%（先放原曲）", color = TextDim, fontSize = 13.sp)
                    LinearProgressIndicator(progress = { sep.progress }, modifier = Modifier.width(200.dp).padding(top = 4.dp))
                }
                TextButton(onClick = { vm.stopSeparation() }) { Text("停止") }
            }
            is SepState.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (sep.message == "已取消") "已停止分離人聲" else "分離失敗：${sep.message}",
                    color = TextDim, fontSize = 13.sp, maxLines = 2,
                )
                TextButton(onClick = vm::retrySeparation) { Text("重新分離") }
            }
            is SepState.Done -> if (s.hasVocalStem) {
                Text("人聲／伴奏已分好（${sep.seconds.toInt()} 秒${if (sep.npu) "，NPU" else ""}）", color = TextDim, fontSize = 13.sp)
            }
            null -> {}
        }
        else -> {}
    }
}

@Composable
private fun Transport(s: KaraokeState, vm: KaraokeViewModel) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val enabled = s.status == KaraokeState.Status.Ready && s.duration > 0f
    Slider(
        value = dragging ?: s.position.coerceIn(0f, s.duration.coerceAtLeast(0.01f)),
        onValueChange = { dragging = it },
        onValueChangeFinished = { dragging?.let(vm::seekTo); dragging = null },
        valueRange = 0f..s.duration.coerceAtLeast(0.01f),
        enabled = enabled,
        colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
    )
    Row(Modifier.fillMaxWidth()) {
        Text(fmt(dragging ?: s.position), color = TextDim, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))
        Text(fmt(s.duration), color = TextDim, fontSize = 12.sp)
    }
}

/** 升降 Key and 速度. */
@Composable
private fun KeyTempo(s: KaraokeState, vm: KaraokeViewModel) {
    val ready = s.status == KaraokeState.Status.Ready
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Key", color = TextDim, fontSize = 13.sp)
        StepButton("♭", ready && s.key > -6) { vm.setKey(s.key - 1) }
        Text(
            if (s.key == 0) "原調" else "%+d".format(s.key),
            color = if (s.key == 0) TextMain else Accent, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.width(40.dp), textAlign = TextAlign.Center,
        )
        StepButton("♯", ready && s.key < 6) { vm.setKey(s.key + 1) }
        Spacer(Modifier.width(12.dp))
        Text("速度", color = TextDim, fontSize = 13.sp)
        StepButton("−", ready && s.tempo > 0.8f) { vm.setTempo(s.tempo - 0.05f) }
        Text(
            "${Math.round(s.tempo * 100)}%",
            color = if (s.tempo == 1f) TextMain else Accent, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.width(48.dp), textAlign = TextAlign.Center,
        )
        StepButton("+", ready && s.tempo < 1.2f) { vm.setTempo(s.tempo + 0.05f) }
    }
}

/** 換背景, with what is on now. */
@Composable
private fun BgButton(s: KaraokeState, vm: KaraokeViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("背景", color = TextDim, fontSize = 13.sp)
        FilledTonalButton(onClick = vm::nextBg) { Text(if (s.bg == BgTheme.AUTO) "輪播 · 換下一個" else "${s.bg.label} · 換") }
    }
}

/** Small square button for Key / 速度 steps (fits a phone's width). */
@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick, enabled = enabled,
        contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp),
    ) { Text(label, fontSize = 18.sp) }
}

/** 導唱音量: only in 伴唱. */
@Composable
private fun GuideSlider(s: KaraokeState, vm: KaraokeViewModel) {
    if (!s.hasVocalStem || s.vocalsOn) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("導唱", color = TextDim, fontSize = 13.sp)
        Slider(
            value = s.guide, onValueChange = vm::setGuide, valueRange = 0f..1f,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
        )
        Text(if (s.guide == 0f) "關" else "${Math.round(s.guide * 100)}%", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(40.dp))
    }
}

/** −10 秒, 播放／暫停, +10 秒. */
@Composable
private fun TransportButtons(s: KaraokeState, vm: KaraokeViewModel) {
    val ready = s.status == KaraokeState.Status.Ready
    val queue by vm.queue.collectAsStateWithLifecycle()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(onClick = { vm.skip(-10f) }, enabled = ready) { Text("−10 秒") }
        Button(
            onClick = vm::togglePlay, enabled = ready || queue.isNotEmpty(),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Accent),
            modifier = Modifier.height(52.dp).width(120.dp),
        ) { Text(if (s.playing) "暫停" else "播放", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
        FilledTonalButton(onClick = { vm.skip(10f) }, enabled = ready) { Text("+10 秒") }
    }
}

/** 原唱／伴唱, 加入歌曲 (portrait) or 歌單 (wide stage), 設定. */
@Composable
private fun SongButtons(
    s: KaraokeState, vm: KaraokeViewModel, songLabel: String, onSongs: () -> Unit, onSettings: () -> Unit, onLyrics: () -> Unit,
) {
    val ready = s.status == KaraokeState.Status.Ready
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        // 原唱／伴唱 needs the vocals stem (after separation).
        FilledTonalButton(onClick = { vm.setVocals(!s.vocalsOn) }, enabled = ready && s.hasVocalStem) {
            Text(
                when {
                    s.hasVocalStem -> if (s.vocalsOn) "原唱" else "伴唱"
                    s.separation is SepState.Running -> "原唱（分離中）"
                    else -> "原唱"
                },
            )
        }
        Button(onClick = onSongs) { Text(songLabel) }
        TextButton(onClick = onLyrics, enabled = s.status != KaraokeState.Status.Empty) { Text("歌詞") }
        TextButton(onClick = onSettings) { Text("設定") }
    }
}

private fun fmt(sec: Float): String {
    val t = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(t / 60, t % 60)
}

@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

/** Full screen (bars hidden, swipe to peek) on the wide stage. */
@Composable
private fun Immersive(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(on) {
        val window = (view.context as? Activity)?.window
        if (window != null) {
            val c = WindowCompat.getInsetsController(window, view)
            if (on) {
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                c.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {}
    }
}
