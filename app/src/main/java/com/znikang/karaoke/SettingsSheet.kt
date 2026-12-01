package com.znikang.karaoke

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** 設定: NPU acceleration for separating vocals. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(vm: KaraokeViewModel, onDismiss: () -> Unit) {
    val npu by vm.npu.collectAsStateWithLifecycle()
    val test by vm.npuTest.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshNpu() }  // the CPU fallback may have switched it off

    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Panel) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BackgroundSettings(vm)
            HorizontalDivider(color = Bg, modifier = Modifier.padding(vertical = 8.dp))
            SubtitleSettings(vm)
            HorizontalDivider(color = Bg, modifier = Modifier.padding(vertical = 8.dp))
            ScoringSettings(vm)
            HorizontalDivider(color = Bg, modifier = Modifier.padding(vertical = 8.dp))
            LyricsModelSettings()
            HorizontalDivider(color = Bg, modifier = Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("診斷報告", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text("耗電、卡住時按一下，存到「下載」資料夾的 karaoke-log.txt，傳給開發者。", color = TextDim, fontSize = 13.sp)
                }
                TextButton(onClick = vm::exportDiagnostics) { Text("存報告") }
            }
            HorizontalDivider(color = Bg, modifier = Modifier.padding(vertical = 8.dp))
            Text("分離人聲：NPU 加速", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(
                "用手機的 NPU 分離人聲，點歌後能更快唱伴唱。第一次要先測試（約 5～20 分鐘，"
                    + "測試在另一個程序裡跑，就算 NPU 出錯也不會影響播放）。NPU 分離中途出錯會自動改用 CPU。",
                color = TextDim, fontSize = 13.sp,
            )
            if (!NpuTester.supported()) {
                Text("這支手機沒有支援的 NPU（需要 Qualcomm Snapdragon），用 CPU 分離。", color = TextMain, fontSize = 14.sp)
                Text("版本：$version", color = TextDim, fontSize = 12.sp)
                Spacer(Modifier.height(24.dp))
                return@Column
            }
            Text(npu.summary ?: "還沒測試", color = TextMain, fontSize = 14.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("用 NPU 分離", color = TextMain, modifier = Modifier.weight(1f))
                Switch(checked = npu.hasPlan && npu.useNpu, onCheckedChange = vm::setUseNpu, enabled = npu.hasPlan)
            }
            if (test.running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp).width(20.dp).height(20.dp), strokeWidth = 2.dp)
                    Text(test.step, color = TextDim, fontSize = 13.sp)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.npuTest.run() }) { Text(if (npu.summary == null) "測試 NPU" else "重新測試") }
                    TextButton(onClick = { vm.npuTest.run(fullScan = true) }) { Text("逐塊重測（很慢）") }
                }
            }
            for (l in test.lines) Text("・$l", color = TextDim, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            Text("版本：$version", color = TextDim, fontSize = 12.sp)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 字幕: size and colour, with a sample line (half sung) to see it. */
@Composable
private fun SubtitleSettings(vm: KaraokeViewModel) {
    val sub by vm.subtitle.collectAsStateWithLifecycle()
    Text("字幕", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    Box(Modifier.fillMaxWidth().background(Color.Black, RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = sub.theme.sung)) { append("● 唱到這裡") }
                withStyle(SpanStyle(color = sub.theme.rest)) { append("還沒唱") }
            },
            fontSize = (20 * sub.scale).sp, fontWeight = FontWeight.Bold, maxLines = 1,
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("大小", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(40.dp))
        for ((label, v) in SUBTITLE_SIZES) {
            FilterChip(selected = sub.scale == v, onClick = { vm.setSubtitleScale(v) }, label = { Text(label) })
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("顏色", color = TextDim, fontSize = 13.sp, modifier = Modifier.width(40.dp))
        SUBTITLE_THEMES.forEachIndexed { i, t ->
            val chosen = sub.theme == t
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { vm.setSubtitleTheme(i) }) {
                Box(
                    Modifier.size(30.dp)
                        .border(if (chosen) 3.dp else 1.dp, if (chosen) TextMain else TextDim, CircleShape)
                        .padding(4.dp)
                        .background(t.sung, CircleShape),
                )
                Text(t.name, color = if (chosen) TextMain else TextDim, fontSize = 11.sp)
            }
        }
    }
    Text("字幕會盡量放大；選「大」「特大」時，太長的句子還是會縮到塞得下。", color = TextDim, fontSize = 12.sp)
}

/** 背景: this song's theme (remembered for it) and the default for the others. */
@Composable
private fun BackgroundSettings(vm: KaraokeViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var default by remember { mutableStateOf(Settings.bgTheme(context)) }
    Text("背景", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    if (s.status != KaraokeState.Status.Empty) {
        Text("這首：${s.title}", color = TextDim, fontSize = 13.sp, maxLines = 1)
        ThemeChips(s.bg) { vm.setSongBg(it) }
    }
    Text("其他歌預設", color = TextDim, fontSize = 13.sp)
    ThemeChips(default) { vm.setDefaultBg(it); default = it }
    Text("隨音樂動（拍點脈動、鼓點閃光、段落換背景）", color = TextDim, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((label, v) in listOf("關" to 0f, "柔和" to 0.5f, "熱鬧" to 1f))
            FilterChip(selected = s.bgMusic == v, onClick = { vm.setBgMusic(v) }, label = { Text(label) })
    }
}

/**
 * 歌詞辨識模型: what 對歌詞時間 listens with, to compare on real songs (曲庫 ⋯ →
 * 重新對時間 with another model; 歌詞 → 目前 says which, how long and how much matched).
 */
@Composable
private fun LyricsModelSettings() {
    val context = LocalContext.current
    var chosen by remember { mutableStateOf(LyricsModel.of(Settings.lyricsModel(context))) }
    var version by remember { mutableIntStateOf(0) }
    val downloaded by produceState(emptySet<LyricsModel>(), version) {
        value = withContext(Dispatchers.IO) { LyricsModel.entries.filter { it.downloaded(context) }.toSet() }
    }
    val scope = rememberCoroutineScope()
    Text("歌詞辨識模型", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    Text("對歌詞時間時聽人聲用的模型。換了之後，到曲庫的歌「⋯ → 重新對時間」就會用新的；" +
        "歌詞 → 上方「目前」會寫用了哪個、聽了幾秒、對上多少。第一次用會先下載。", color = TextDim, fontSize = 13.sp)
    for (m in LyricsModel.entries) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable {
            chosen = m
            Settings.setLyricsModel(context, m.name)
        }) {
            RadioButton(selected = chosen == m, onClick = { chosen = m; Settings.setLyricsModel(context, m.name) })
            Column(Modifier.weight(1f)) {
                Text(m.label, color = TextMain, fontSize = 15.sp)
                Text(m.note + if (m in downloaded) " · 已下載" else " · 要下載約 ${m.sizeMb} MB", color = TextDim, fontSize = 12.sp)
            }
            if (m in downloaded && m != chosen) TextButton(onClick = {
                scope.launch { withContext(Dispatchers.IO) { m.delete(context) }; version++ }
            }) { Text("刪除") }
        }
    }
}

/** 音準評分: on / off; turning it on asks for the mic first. */
@Composable
private fun ScoringSettings(vm: KaraokeViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        denied = !ok
        if (ok) vm.setScoring(true)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("音準評分", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Switch(checked = s.scoring, onCheckedChange = { on ->
            if (!on) vm.setScoring(false)
            else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.setScoring(true)
            else ask.launch(Manifest.permission.RECORD_AUDIO)
        })
    }
    Text(
        "用手機的麥克風聽房間裡的歌聲，跟原唱的音高比，畫面上方顯示音符和分數，唱完給總分。"
            + "只聽音高：不錄音、不存檔、不會從喇叭放出來。分離過人聲的歌、唱伴唱時才評分；手機要放在唱歌的人附近。",
        color = TextDim, fontSize = 13.sp,
    )
    if (denied) Text("沒有麥克風權限，無法評分（可到系統設定 → 應用程式 → 權限打開）", color = Color(0xFFFF8A80), fontSize = 13.sp)
}

@Composable
private fun ThemeChips(selected: BgTheme, onPick: (BgTheme) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (t in BgTheme.entries) FilterChip(selected = selected == t, onClick = { onPick(t) }, label = { Text(t.label) })
    }
}
