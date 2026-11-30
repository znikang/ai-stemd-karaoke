package com.znikang.karaoke

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** 歌單 (to sing) / 曲庫 / 分離 (separation queue) tabs. [controls] (portrait only) is a first tab. */
@Composable
fun SongPanel(
    vm: KaraokeViewModel,
    onAddFiles: () -> Unit,
    modifier: Modifier = Modifier,
    controls: (@Composable () -> Unit)? = null,
) {
    val queue by vm.queue.collectAsStateWithLifecycle()
    val sep by SeparationStatus.states.collectAsStateWithLifecycle()
    val separating = sep.values.count { it is SepState.Running }
    val tabs = listOfNotNull(
        if (controls != null) "控制" else null,
        "歌單（${queue.size}）",
        "曲庫",
        if (separating > 0) "分離（$separating）" else "分離",
    )
    var tab by rememberSaveable { mutableIntStateOf(0) }
    if (tab >= tabs.size) tab = 0
    Column(modifier) {
        TabRow(selectedTabIndex = tab, containerColor = Bg, contentColor = Accent) {
            tabs.forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
        }
        val name = tabs[tab]
        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
            when {
                name == "控制" -> controls?.invoke()
                name.startsWith("歌單") -> QueueList(vm)
                name == "曲庫" -> Library(vm, onAddFiles)
                else -> SeparationList(vm)
            }
        }
    }
}

@Composable
private fun QueueList(vm: KaraokeViewModel) {
    val queue by vm.queue.collectAsStateWithLifecycle()
    val songs by vm.songs.collectAsStateWithLifecycle()
    val sep by SeparationStatus.states.collectAsStateWithLifecycle()
    val byKey = songs.associateBy { it.key }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(
                if (queue.isEmpty()) "還沒有人點歌：到「曲庫」按「點歌」" else "接下來唱 ${queue.size} 首",
                color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f),
            )
            Button(onClick = vm::next, enabled = queue.isNotEmpty()) { Text("下一首") }
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(queue) { i, key ->
                val song = byKey[key]
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Text("${i + 1}", color = TextDim, fontSize = 14.sp, modifier = Modifier.width(28.dp))
                    Column(Modifier.weight(1f)) {
                        Text(song?.title ?: key, color = TextMain, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        SepLabel(song, sep[key])
                    }
                    // 置頂 = 插播: sung right after the current song.
                    if (i > 0) TextButton(onClick = { vm.insertNext(key) }) { Text("置頂") }
                    if (i > 1) TextButton(onClick = { vm.moveUp(i) }) { Text("上移") }
                    TextButton(onClick = { vm.removeFromQueue(i) }) { Text("移除") }
                }
                HorizontalDivider(color = Panel)
            }
        }
    }
}

@Composable
private fun Library(vm: KaraokeViewModel, onAddFiles: () -> Unit) {
    val songs by vm.songs.collectAsStateWithLifecycle()
    val sep by SeparationStatus.states.collectAsStateWithLifecycle()
    val adding by vm.adding.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var phoneSheet by remember { mutableStateOf(false) }
    if (phoneSheet) PhoneMusicSheet(vm) { phoneSheet = false }
    val shown = if (query.isBlank()) songs else songs.filter { it.title.contains(query.trim(), ignoreCase = true) }
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("搜尋歌名、歌手") }, modifier = Modifier.weight(1f),
            )
            Button(onClick = { phoneSheet = true }, enabled = adding == null) { Text("手機音樂") }
            TextButton(onClick = onAddFiles, enabled = adding == null) { Text("選檔案") }
        }
        adding?.let { Text(it, color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(16.dp, 6.dp)) }
        if (songs.isEmpty() && adding == null) {
            Text("曲庫是空的。按「手機音樂」選手機裡的歌（可以一次選好幾首），加進來就會找歌詞、排隊分離人聲；要唱的歌按「點歌」加到歌單。",
                color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            itemsIndexed(shown, key = { _, s -> s.key }) { _, song ->
                var menu by remember { mutableStateOf(false) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { vm.request(song.key) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(song.title, color = TextMain, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        SepLabel(song, sep[song.key])
                    }
                    TextButton(onClick = { vm.request(song.key) }) { Text("點歌", fontWeight = FontWeight.Bold) }
                    Box {
                        TextButton(onClick = { menu = true }) { Text("⋯") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("插播（排到最前面）") }, onClick = { vm.insertNext(song.key); menu = false })
                            if (!song.separated && sep[song.key] !is SepState.Running) {
                                DropdownMenuItem(text = { Text("重新分離人聲") }, onClick = { vm.separate(song.key); menu = false })
                            }
                            if (song.separated) {
                                DropdownMenuItem(text = { Text("重新抓歌詞") }, onClick = { vm.remakeLyrics(song.key); menu = false })
                            }
                            DropdownMenuItem(text = { Text("從曲庫刪除") }, onClick = { vm.deleteSong(song.key); menu = false })
                        }
                    }
                }
                HorizontalDivider(color = Panel)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 分離: the song being separated first, then the ones waiting, in order. */
@Composable
private fun SeparationList(vm: KaraokeViewModel) {
    val sep by SeparationStatus.states.collectAsStateWithLifecycle()
    val songs by vm.songs.collectAsStateWithLifecycle()
    val byKey = songs.associateBy { it.key }
    val running = sep.entries.filter { it.value is SepState.Running }
        .sortedBy { if ((it.value as SepState.Running).stage == "排隊中") 1 else 0 }  // stable: keeps queue order
    if (running.isEmpty()) {
        Text("沒有歌在分離。加入曲庫的歌會自動排隊分離人聲。", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
        return
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        itemsIndexed(running, key = { _, e -> e.key }) { i, e ->
            val st = e.value as SepState.Running
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text("${i + 1}", color = TextDim, fontSize = 14.sp, modifier = Modifier.width(28.dp))
                Column(Modifier.weight(1f)) {
                    Text(byKey[e.key]?.title ?: e.key, color = TextMain, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (st.stage == "排隊中") "等分離" else "${st.stage} ${(st.progress * 100).toInt()}%",
                        color = TextDim, fontSize = 12.sp,
                    )
                }
                TextButton(onClick = { vm.stopSeparation(e.key) }) { Text("停止") }
            }
            HorizontalDivider(color = Panel)
        }
    }
}

/** 已分好 / 分離中 37% / 等分離 / 分離失敗. */
@Composable
private fun SepLabel(song: Song?, st: SepState?) {
    val (text, color) = when {
        song?.separated == true || st is SepState.Done -> "伴唱可用" to Color(0xFF4CC38A)
        st is SepState.Running -> (if (st.stage == "排隊中") "等分離" else "${st.stage} ${(st.progress * 100).toInt()}%") to TextDim
        st is SepState.Failed -> (if (st.message == "已取消") "沒有分離（只有原唱）" else "分離失敗") to Color(0xFFFF6B6B)
        else -> "只有原唱" to TextDim
    }
    Text(text, color = color, fontSize = 12.sp)
}
