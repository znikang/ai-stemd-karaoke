package com.znikang.karaoke

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

private val Online = Color(0xFF30A46C)

/**
 * Mac tab: pair with StemDJ for Mac, hand new songs to it for separation,
 * and download songs it already separated (its own library).
 */
@Composable
fun MacTab(vm: KaraokeViewModel) {
    val found by vm.mac.found.collectAsStateWithLifecycle()
    var version by remember { mutableIntStateOf(0) }  // bump after pairing changes (prefs are not observable)
    val paired = remember(version) { vm.mac.pairedName }
    val useMac by vm.useMac.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf<MacService?>(null) }
    // Look for Macs only while this tab is open and on screen (multicast costs battery;
    // the tab stays "open" when the app goes to the background).
    LifecycleStartEffect(Unit) {
        vm.mac.startDiscovery()
        onStopOrDispose { vm.mac.stopDiscovery() }
    }
    val card = CardDefaults.cardColors(containerColor = Panel)
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(shape = RoundedCornerShape(16.dp), colors = card) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (paired != null) {
                    val online = found.any { it.name == paired }
                    Text("已配對：$paired", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (online) "● 在線上（同一個 Wi‑Fi）" else "○ 目前找不到（Mac 要開著 StemDJ、在同一個 Wi‑Fi）",
                        color = if (online) Online else TextDim, fontSize = 13.sp,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("新加入的歌交給 Mac 分離", color = TextMain, fontSize = 15.sp)
                            Text("Mac 分 6 軌再合成伴奏，比手機快；找不到 Mac 時自動改用手機。", color = TextDim, fontSize = 12.sp)
                        }
                        Switch(checked = useMac, onCheckedChange = vm::setUseMac)
                    }
                    TextButton(onClick = { vm.mac.forget(); vm.setUseMac(false); version++ }) { Text("取消配對") }
                } else {
                    Text("配對 Mac", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text("Mac 打開 StemDJ → 工具列的「手機連線」會顯示 4 位數字。", color = TextDim, fontSize = 13.sp)
                    if (found.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("正在找同一個 Wi‑Fi 上的 Mac…", color = TextDim, fontSize = 13.sp)
                        }
                    }
                    for (m in found) {
                        OutlinedButton(onClick = { pairing = m }, modifier = Modifier.fillMaxWidth()) { Text("配對「${m.name}」") }
                    }
                }
            }
        }
        if (paired != null) MacLibrary(vm, online = found.any { it.name == paired })
    }
    pairing?.let { m ->
        var code by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text("配對「${m.name}」") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("輸入 Mac 上顯示的 4 位數字")
                    OutlinedTextField(
                        code, { code = it.filter(Char::isDigit).take(4) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    )
                    err?.let { Text(it, color = Color(0xFFFF6B6B)) }
                }
            },
            confirmButton = {
                TextButton(enabled = code.length == 4 && !busy, onClick = {
                    busy = true
                    scope.launch {
                        err = vm.pairMac(m, code)
                        busy = false
                        if (err == null) { pairing = null; version++ }
                    }
                }) { Text(if (busy) "配對中…" else "配對") }
            },
            dismissButton = { TextButton(onClick = { pairing = null }) { Text("取消") } },
        )
    }
}

/** Songs in StemDJ for Mac's library: separated ones download straight into the 曲庫 (nothing uploaded). */
@Composable
private fun MacLibrary(vm: KaraokeViewModel, online: Boolean) {
    val songs by vm.macSongs.collectAsStateWithLifecycle()
    val status by vm.macStatus.collectAsStateWithLifecycle()
    val local by vm.songs.collectAsStateWithLifecycle()
    val sep by SeparationStatus.states.collectAsStateWithLifecycle()
    val onPhone = remember(local) { vm.macOnPhone() }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(online) { if (online) vm.refreshMacSongs() }
    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Mac 曲庫", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.refreshMacSongs() }, enabled = online) { Text("重新整理") }
            }
            Text("Mac 上分好的歌按「下載」：拿分軌和歌詞回來合成伴奏，不用上傳。", color = TextDim, fontSize = 12.sp)
            if (!online) Text("Mac 不在線上（要開著 StemDJ、在同一個 Wi‑Fi）", color = TextDim, fontSize = 13.sp)
            if (status.isNotEmpty()) Text(status, color = TextDim, fontSize = 13.sp)
            if (songs.size > 8) {
                OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("搜尋") }, modifier = Modifier.fillMaxWidth())
            }
            for (s in songs.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }) {
                val running = sep["mac-" + s.id] as? SepState.Running
                Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.title, color = TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val info = listOfNotNull(
                            if (s.duration > 0) "%d:%02d".format(s.duration.toInt() / 60, s.duration.toInt() % 60) else null,
                            when (s.status) {
                                "done" -> "分好了" + if (s.lyrics == "ready") " · 有歌詞" else ""
                                "separating" -> "Mac 分軌中 ${(s.progress * 100).toInt()}%"
                                "queued" -> "Mac 排隊中"
                                "failed" -> "分軌失敗"
                                else -> "還沒分"
                            },
                        ).joinToString(" · ")
                        Text(info, color = TextDim, fontSize = 12.sp, maxLines = 1)
                    }
                    when {
                        running != null -> Text("${running.stage} ${(running.progress * 100).toInt()}%", color = TextDim, fontSize = 12.sp)
                        s.id in onPhone -> Text("✓ 在曲庫", color = Online, fontSize = 13.sp)
                        s.done -> Button(onClick = { vm.downloadFromMac(s) }, enabled = online) { Text("下載") }
                        s.status == "queued" || s.status == "separating" -> {}
                        else -> OutlinedButton(onClick = { vm.requestMacSeparate(s) }, enabled = online) {
                            Text(if (s.status == "failed") "重分" else "請 Mac 分")
                        }
                    }
                }
            }
        }
    }
}
