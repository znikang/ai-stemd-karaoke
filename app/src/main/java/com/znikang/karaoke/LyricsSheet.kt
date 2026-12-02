package com.znikang.karaoke

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/**
 * 歌詞 of the song being sung: 搜尋 (LRCLIB, pick the right version) and 校時
 * (earlier / later, tap a line to jump there, hold a line = "this line starts now").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsSheet(vm: KaraokeViewModel, onDismiss: () -> Unit) {
    val s by vm.state.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(if (s.lyrics?.hasSync == true) 1 else 0) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f)) {
            TabRow(selectedTabIndex = tab, containerColor = Bg, contentColor = Accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("搜尋歌詞") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("校時") })
            }
            if (tab == 0) LyricsSearch(vm, s) { tab = 1 } else LyricsTiming(vm, s)
        }
    }
}

@Composable
private fun LyricsSearch(vm: KaraokeViewModel, s: KaraokeState, onPicked: () -> Unit) {
    val start = remember { vm.lyricsQuery() }
    var title by remember { mutableStateOf(start.title) }
    var artist by remember { mutableStateOf(start.artist) }
    var hits by remember { mutableStateOf<List<LrcLib.Hit>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        s.lyrics?.let { l ->
            Text("目前：${l.trackName.ifEmpty { "?" }} · ${l.artistName}（${l.source}${if (l.hasWords) "，逐字" else ""}）",
                color = TextDim, fontSize = 13.sp)
        }
        OutlinedTextField(value = title, onValueChange = { title = it }, singleLine = true, label = { Text("歌名") }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = artist, onValueChange = { artist = it }, singleLine = true, label = { Text("歌手（可空白）") }, modifier = Modifier.weight(1f))
            Button(
                onClick = { busy = true; scope.launch { hits = vm.searchLyrics(title, artist); busy = false } },
                enabled = title.isNotBlank() && !busy,
            ) { Text(if (busy) "搜尋中…" else "搜尋") }
        }
        var pasting by remember { mutableStateOf(false) }
        var pasted by remember { mutableStateOf("") }
        TextButton(onClick = { pasting = !pasting }) {
            Text(if (pasting) "收起貼上歌詞" else "找不到？貼上歌詞（新歌網站常常還沒有）")
        }
        if (pasting) {
            OutlinedTextField(
                value = pasted, onValueChange = { pasted = it },
                label = { Text("一行一句，從別的地方複製貼上") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 260.dp),
            )
            Button(onClick = { vm.pasteLyrics(pasted); onPicked() }, enabled = pasted.isNotBlank()) {
                Text("用這段歌詞，聽人聲自動對時間")
            }
            return@Column
        }
        val list = hits
        if (list != null && list.isEmpty()) Text("沒找到。試試只填歌名、改成原文歌名，或在上面貼上歌詞。", color = TextDim, fontSize = 13.sp)
        if (list != null) {
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(list, key = { it.id }) { h ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("${h.trackName} · ${h.artistName}", color = TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val len = fmt(h.durationSec) + if (s.duration > 0) "（這首 ${fmt(s.duration.toDouble())}）" else ""
                            Text(len + if (h.synced != null) " · 有時間軸" else " · 純文字（分好人聲後對時間）",
                                color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(onClick = { vm.pickLyrics(h); onPicked() }) { Text("用這個") }
                    }
                    HorizontalDivider(color = Panel)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LyricsTiming(vm: KaraokeViewModel, s: KaraokeState) {
    val l = s.lyrics
    if (l == null || !l.hasSync) {
        Text("還沒有帶時間的歌詞：先到「搜尋歌詞」挑一個。", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
        return
    }
    val now = (s.position * 1000).toLong()
    val cur = l.lineAt(now)
    Column(Modifier.padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(vertical = 8.dp)) {
            Text("%+.1f 秒".format(l.offsetMs / 1000f), color = TextMain, fontSize = 15.sp, modifier = Modifier.width(64.dp))
            FilledTonalButton(onClick = { vm.shiftLyrics(-500) }) { Text("早 0.5") }
            FilledTonalButton(onClick = { vm.shiftLyrics(500) }) { Text("晚 0.5") }
            if (l.offsetMs != 0L || l.anchors.isNotEmpty()) TextButton(onClick = vm::clearTiming) { Text("清除") }
        }
        if (s.hasVocalStem) {
            val model = LyricsModel.of(Settings.lyricsModel(LocalContext.current))
            TextButton(onClick = { vm.currentKey()?.let(vm::retimeLyrics) }) {
                Text("重新對時間（用 ${model.label} 聽人聲）")
            }
        }
        Text("點一行跳到那裡；長按一行 = 這行從現在開始（可以標好幾行，中間自動拉伸）。",
            color = TextDim, fontSize = 12.sp)
        Text(if (s.latencyMs > 0) "喇叭延遲 ${s.latencyMs} ms：已自動補償" else "喇叭延遲：播放中才量得到",
            color = TextDim, fontSize = 12.sp)
        val pinned = l.anchors.map { it.first }.toSet()
        LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
            itemsIndexed(l.synced) { i, line ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                        .combinedClickable(onClick = { vm.seekTo(l.timeOf(i) / 1000f) }, onLongClick = { vm.anchorLine(i) })
                        .padding(vertical = 6.dp),
                ) {
                    Text(fmt(l.timeOf(i) / 1000.0), color = TextDim, fontSize = 12.sp, modifier = Modifier.width(48.dp))
                    Text(
                        line.text.ifEmpty { "♪" }, fontSize = 16.sp, modifier = Modifier.weight(1f),
                        color = if (i == cur) Accent else TextMain, fontWeight = if (i == cur) FontWeight.Bold else FontWeight.Normal,
                    )
                    if (i in pinned) Text("📌", fontSize = 12.sp)
                }
            }
        }
    }
}

private fun fmt(sec: Double): String {
    val t = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(t / 60, t % 60)
}
