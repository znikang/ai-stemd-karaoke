package com.znikang.karaoke

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** 手機音樂: pick songs from the phone's media library (tags already read by Android). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneMusicSheet(vm: KaraokeViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val tracks by vm.phone.collectAsStateWithLifecycle()
    val songs by vm.songs.collectAsStateWithLifecycle()
    var allowed by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, PhoneMusic.permission) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (ok) vm.scanPhone()
    }
    LaunchedEffect(Unit) { if (allowed) vm.scanPhone() else ask.launch(PhoneMusic.permission) }

    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<String>()) }
    val inLibrary = songs.map { it.key }.toSet()
    val shown = tracks.orEmpty().filter {
        query.isBlank() || it.title.contains(query.trim(), true) || it.artist.contains(query.trim(), true) ||
            it.fileName.contains(query.trim(), true)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.85f).padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text("搜尋歌名、歌手") }, modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        vm.addTracks(tracks.orEmpty().filter { it.uri.toString() in picked })
                        onDismiss()
                    },
                    enabled = picked.isNotEmpty(),
                ) { Text(if (picked.isEmpty()) "加入" else "加入 ${picked.size} 首") }
            }
            when {
                !allowed -> Text("需要「音樂和音訊」權限才能列出手機裡的歌。也可以在曲庫按「選檔案」一首首加。",
                    color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                tracks == null -> Text("讀取手機音樂…", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                tracks!!.isEmpty() -> Text("手機裡沒有找到音樂。", color = TextDim, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(shown, key = { it.uri.toString() }) { t ->
                    val id = t.uri.toString()
                    val have = t.key in inLibrary
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .clickable(enabled = !have) { picked = if (id in picked) picked - id else picked + id }
                            .padding(vertical = 6.dp),
                    ) {
                        Checkbox(checked = have || id in picked, onCheckedChange = null, enabled = !have)
                        Column(Modifier.weight(1f).padding(start = 8.dp)) {
                            Text(t.title, color = if (have) TextDim else TextMain, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sub = listOf(t.artist, if (have) "已在曲庫" else "", fmtDuration(t.durationSec)).filter { it.isNotEmpty() }
                            Text(sub.joinToString(" · "), color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    HorizontalDivider(color = Panel)
                }
            }
        }
    }
}

private fun fmtDuration(sec: Double): String {
    if (sec <= 0) return ""
    val t = sec.toInt()
    return "%d:%02d".format(t / 60, t % 60)
}
