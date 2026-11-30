package com.znikang.karaoke

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the screen shows. */
data class KaraokeState(
    val status: Status = Status.Empty,
    val title: String = "",
    val message: String = "",
    val progress: Float = 0f,       // decoding 0..1
    val playing: Boolean = false,
    val position: Float = 0f,       // seconds
    val duration: Float = 0f,
    val level: Float = 0f,          // output peak 0..1, drives the background
    val hasVocalStem: Boolean = false,
    val vocalsOn: Boolean = false,  // 原唱 (true) / 伴唱 (false)
) {
    enum class Status { Empty, Loading, Ready, Error }
}

class KaraokeViewModel(app: Application) : AndroidViewModel(app) {
    private val handle = NativeBridge.create()
    private var streamOpen = false
    private val _state = MutableStateFlow(KaraokeState())
    val state: StateFlow<KaraokeState> = _state

    private val songsDir = File(app.filesDir, "songs").apply { mkdirs() }

    init {
        // Engine state for the UI, and freeing tracks the audio thread let go of.
        viewModelScope.launch {
            val v = FloatArray(5)
            var tick = 0
            while (isActive) {
                NativeBridge.getState(handle, v)
                val loaded = v[4] > 0.5f
                if (loaded) {
                    _state.update {
                        it.copy(position = v[0], duration = v[1], playing = v[2] > 0.5f, level = v[3].coerceIn(0f, 1f))
                    }
                }
                if (++tick % 20 == 0) NativeBridge.collectGarbage(handle)
                delay(if (_state.value.playing) 33L else 200L)
            }
        }
    }

    /** 點歌: decode the file to WAV (kept, so the same song loads at once next time) and play it. */
    fun import(uri: Uri) {
        val app = getApplication<Application>()
        val (name, size) = nameAndSize(uri)
        val title = name.substringBeforeLast('.')
        _state.update { it.copy(status = KaraokeState.Status.Loading, title = title, message = "讀取中…", progress = 0f) }
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    val dir = File(songsDir, songKey(name, size)).apply { mkdirs() }
                    val wav = File(dir, "original.wav")
                    if (!wav.exists() || wav.length() < 1024) {
                        val tmp = File(dir, "original.wav.part")
                        AudioDecoder.decodeToWav(app, uri, tmp) { p -> _state.update { it.copy(progress = p) } }
                        tmp.renameTo(wav)
                    }
                    NativeBridge.setPlaying(handle, false)
                    NativeBridge.loadStems(handle, arrayOf(wav.absolutePath))
                } catch (e: Exception) {
                    e.message ?: e.toString()
                }
            }
            if (err != null) {
                _state.update { it.copy(status = KaraokeState.Status.Error, message = "讀不了這首：$err") }
                return@launch
            }
            if (!streamOpen) streamOpen = NativeBridge.start(handle)
            NativeBridge.seek(handle, 0.0)
            NativeBridge.setPlaying(handle, true)
            _state.update {
                it.copy(status = KaraokeState.Status.Ready, message = "", progress = 1f,
                        hasVocalStem = false, vocalsOn = true)
            }
        }
    }

    fun togglePlay() {
        if (_state.value.status != KaraokeState.Status.Ready) return
        NativeBridge.setPlaying(handle, !_state.value.playing)
    }

    fun seekTo(seconds: Float) {
        NativeBridge.seek(handle, seconds.toDouble().coerceAtLeast(0.0))
        _state.update { it.copy(position = seconds) }
    }

    fun skip(seconds: Float) = seekTo((_state.value.position + seconds).coerceIn(0f, _state.value.duration))

    /** 原唱／伴唱: the vocals stem on or off (after separation, #2). */
    fun setVocals(on: Boolean) {
        if (!_state.value.hasVocalStem) return
        NativeBridge.setStemMute(handle, VOCALS, !on)
        _state.update { it.copy(vocalsOn = on) }
    }

    override fun onCleared() {
        NativeBridge.destroy(handle)
    }

    private fun nameAndSize(uri: Uri): Pair<String, Long> {
        val cr = getApplication<Application>().contentResolver
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0) ?: "song"
                val s = if (c.isNull(1)) 0L else c.getLong(1)
                return n to s
            }
        }
        return (uri.lastPathSegment ?: "song") to 0L
    }

    private fun songKey(name: String, size: Long): String =
        name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]+"), "_").take(60) + "_" + size

    companion object {
        const val ACCOMPANIMENT = 0
        const val VOCALS = 1
    }
}
