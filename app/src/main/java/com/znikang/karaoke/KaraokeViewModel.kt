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
    val vocalsOn: Boolean = true,   // 原唱 (true) / 伴唱 (false)
    val separation: SepState? = null,
) {
    enum class Status { Empty, Loading, Ready, Error }
}

/** 設定 → NPU. */
data class NpuSettings(val hasPlan: Boolean = false, val useNpu: Boolean = true, val summary: String? = null)

class KaraokeViewModel(app: Application) : AndroidViewModel(app) {
    private val handle = App.instance.native
    private var streamOpen = false
    private var songKey: String? = null
    private val _state = MutableStateFlow(KaraokeState())
    val state: StateFlow<KaraokeState> = _state

    val npuTest = NpuTester(app, viewModelScope)
    private val _npu = MutableStateFlow(NpuSettings())
    val npu: StateFlow<NpuSettings> = _npu

    init {
        refreshNpu()
        viewModelScope.launch {
            var wasRunning = false
            npuTest.state.collect { if (wasRunning && !it.running) refreshNpu(); wasRunning = it.running }
        }
        // Engine state for the UI, and freeing tracks the audio thread let go of.
        viewModelScope.launch {
            val v = FloatArray(5)
            var tick = 0
            while (isActive) {
                NativeBridge.getState(handle, v)
                if (v[4] > 0.5f) {
                    _state.update {
                        it.copy(position = v[0], duration = v[1], playing = v[2] > 0.5f, level = v[3].coerceIn(0f, 1f))
                    }
                }
                if (++tick % 20 == 0) NativeBridge.collectGarbage(handle)
                delay(if (_state.value.playing) 33L else 200L)
            }
        }
        // Separation of the current song: progress, and switch to 伴奏 + 人聲 when it is done.
        viewModelScope.launch {
            SeparationStatus.states.collect { all ->
                val key = songKey ?: return@collect
                val sep = all[key]
                val was = _state.value.separation
                _state.update { it.copy(separation = sep) }
                if (sep is SepState.Done && was !is SepState.Done && !_state.value.hasVocalStem) loadSeparated(key, keepPlace = true)
            }
        }
    }

    /** 點歌: decode the file (kept per song), play the original, separate in the background. */
    fun import(uri: Uri) {
        val app = getApplication<Application>()
        val (name, size) = nameAndSize(uri)
        val title = name.substringBeforeLast('.')
        val key = songKey(name, size)
        songKey = key
        _state.update {
            it.copy(status = KaraokeState.Status.Loading, title = title, message = "讀取中…", progress = 0f,
                    hasVocalStem = false, separation = SeparationStatus.states.value[key])
        }
        viewModelScope.launch {
            if (Songs.isSeparated(app, key)) {
                loadSeparated(key, keepPlace = false)
                return@launch
            }
            val err = withContext(Dispatchers.IO) {
                try {
                    val wav = Songs.original(app, key)
                    if (wav.length() < 1024) {
                        val tmp = File(wav.parentFile, "original.wav.part")
                        AudioDecoder.decodeToWav(app, uri, tmp) { p -> _state.update { it.copy(progress = p) } }
                        if (!tmp.renameTo(wav)) error("無法寫入")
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
            startPlaying(0f, true)
            _state.update { it.copy(status = KaraokeState.Status.Ready, message = "", progress = 1f, hasVocalStem = false, vocalsOn = true) }
            if (SeparationStatus.states.value[key] !is SepState.Running) SeparationService.enqueue(app, key, title)
        }
    }

    /**
     * 伴奏 (stem 0) + 人聲 (stem 1). [keepPlace]: separation finished while the
     * original was playing, so carry on from the same spot with 原唱 still on.
     */
    private fun loadSeparated(key: String, keepPlace: Boolean) {
        val app = getApplication<Application>()
        val pos = if (keepPlace) _state.value.position else 0f
        val wasPlaying = if (keepPlace) _state.value.playing else true
        val vocalsOn = keepPlace  // a song that is ready from the start begins as 伴唱
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) {
                NativeBridge.loadStems(handle, arrayOf(Songs.instrumental(app, key).path, Songs.vocals(app, key).path))
            }
            if (songKey != key) return@launch
            if (err != null) {
                _state.update { it.copy(status = KaraokeState.Status.Error, message = "讀不了分離後的檔：$err") }
                return@launch
            }
            NativeBridge.setStemMute(handle, VOCALS, !vocalsOn)
            startPlaying(pos, wasPlaying)
            _state.update {
                it.copy(status = KaraokeState.Status.Ready, message = "", progress = 1f, hasVocalStem = true, vocalsOn = vocalsOn)
            }
        }
    }

    private fun startPlaying(at: Float, play: Boolean) {
        if (!streamOpen) streamOpen = NativeBridge.start(handle)
        NativeBridge.seek(handle, at.toDouble())
        NativeBridge.setPlaying(handle, play)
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

    /** 原唱／伴唱: the vocals stem on or off. */
    fun setVocals(on: Boolean) {
        if (!_state.value.hasVocalStem) return
        NativeBridge.setStemMute(handle, VOCALS, !on)
        _state.update { it.copy(vocalsOn = on) }
    }

    fun stopSeparation() {
        songKey?.let { SeparationService.cancel(getApplication(), it) }
    }

    fun retrySeparation() {
        val key = songKey ?: return
        SeparationService.enqueue(getApplication(), key, _state.value.title)
    }

    fun refreshNpu() {
        val c = getApplication<Application>()
        _npu.value = NpuSettings(Settings.npuConfig(c) != null, Settings.useNpu(c), Settings.npuSummary(c))
    }

    fun setUseNpu(on: Boolean) {
        Settings.setUseNpu(getApplication(), on)
        refreshNpu()
    }

    override fun onCleared() {
        // The engine belongs to the process (App); just stop the song.
        NativeBridge.setPlaying(handle, false)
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
