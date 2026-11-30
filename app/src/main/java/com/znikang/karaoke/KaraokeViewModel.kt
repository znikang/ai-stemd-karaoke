package com.znikang.karaoke

import android.app.Application
import android.content.Context
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.widget.Toast
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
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
    val guide: Float = 0f,          // 導唱: vocals level while 伴唱 (0 = none)
    val key: Int = 0,               // 升降 Key, semitones
    val tempo: Float = 1f,          // 速度
    val separation: SepState? = null,
    val lyrics: SongLyrics? = null,
    val lyricsStatus: String = "",  // "Whisper 聽寫人聲中…", "找不到歌詞…", "" when shown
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

    private val prefs = app.getSharedPreferences("songs", Context.MODE_PRIVATE)
    private val lyricsStore = LyricsStore(app)
    private var vocalGain = 1f       // what the vocals stem is set to now (for the fade)
    private var fade: Job? = null

    /** Headset / Bluetooth remote: play-pause, next = 原唱／伴唱, previous = from the top. */
    private val session = MediaSession(app, "Karaoke").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (!_state.value.playing) togglePlay() }
            override fun onPause() { if (_state.value.playing) togglePlay() }
            override fun onSkipToNext() = setVocals(!_state.value.vocalsOn)
            override fun onSkipToPrevious() = seekTo(0f)
        })
        isActive = true
    }

    /** 曲庫 and 排隊 (song keys, next first). */
    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs
    private val _queue = MutableStateFlow<List<String>>(emptyList())
    val queue: StateFlow<List<String>> = _queue
    /** "讀取 2/5：title" while songs are being added, else null. */
    private val _adding = MutableStateFlow<String?>(null)
    val adding: StateFlow<String?> = _adding
    val currentKey: String? get() = songKey

    val npuTest = NpuTester(app, viewModelScope)
    private val _npu = MutableStateFlow(NpuSettings())
    val npu: StateFlow<NpuSettings> = _npu

    init {
        refreshNpu()
        refreshSongs()
        _queue.value = prefs.getString("queue", "")!!.split("\n").filter { it.isNotEmpty() && Songs.original(app, it).length() > 1024 }
        // Songs waiting in the queue get separated (again) after a restart.
        for (k in _queue.value) if (!Songs.isSeparated(app, k)) SeparationService.enqueue(app, k, k.substringBeforeLast('_'))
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
                    val wasPlaying = _state.value.playing
                    _state.update {
                        it.copy(position = v[0], duration = v[1], playing = v[2] > 0.5f, level = v[3].coerceIn(0f, 1f))
                    }
                    if (wasPlaying != _state.value.playing) {
                        publishSession()
                        // The engine stops by itself at the end: next song in the queue.
                        val st = _state.value
                        if (!st.playing && st.status == KaraokeState.Status.Ready && st.duration > 0 && st.position >= st.duration - 0.5f) next()
                    }
                }
                if (++tick % 20 == 0) NativeBridge.collectGarbage(handle)
                delay(if (_state.value.playing) 33L else 200L)
            }
        }
        // Lyrics of the current song: progress text, and load them when they are made.
        viewModelScope.launch {
            SeparationStatus.lyrics.collect { all ->
                val key = songKey ?: return@collect
                val msg = all[key] ?: return@collect
                if (msg == SeparationStatus.LYRICS_DONE) loadLyrics(key) else _state.update { it.copy(lyricsStatus = msg) }
            }
        }
        // Separation of the current song: progress, and switch to 伴奏 + 人聲 when it is done.
        viewModelScope.launch {
            var doneKeys = emptySet<String>()
            SeparationStatus.states.collect { all ->
                val done = all.filterValues { it is SepState.Done }.keys
                if (done != doneKeys) { doneKeys = done; refreshSongs() }
                val key = songKey ?: return@collect
                val sep = all[key]
                val was = _state.value.separation
                _state.update { it.copy(separation = sep) }
                if (sep is SepState.Done && was !is SepState.Done && !_state.value.hasVocalStem) loadSeparated(key, keepPlace = true)
            }
        }
    }

    /**
     * 加入歌曲: decode each file into the 曲庫 (kept) and put it in the 分離
     * queue. Singing is separate: 點歌 puts a song on the 歌單.
     */
    fun addFiles(uris: List<Uri>, toQueue: Boolean = false) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            for ((i, uri) in uris.withIndex()) {
                val (name, size) = nameAndSize(uri)
                val title = name.substringBeforeLast('.')
                val key = songKey(name, size)
                _adding.value = "讀取 ${i + 1}/${uris.size}：$title"
                val err = withContext(Dispatchers.IO) {
                    try {
                        val wav = Songs.original(app, key)
                        if (wav.length() < 1024) {
                            val tmp = File(wav.parentFile, "original.wav.part")
                            AudioDecoder.decodeToWav(app, uri, tmp)
                            if (!tmp.renameTo(wav)) error("無法寫入")
                        }
                        Songs.saveMeta(app, key, title)
                        // Title / artist from the file's tags (or "Artist - Title"), for LRCLIB.
                        if (lyricsStore.loadTags(key) == null) lyricsStore.saveTags(key, readSongTags(app, uri, name))
                        null
                    } catch (e: Exception) {
                        e.message ?: e.toString()
                    }
                }
                if (err != null) {
                    _state.update { it.copy(message = "讀不了 $title：$err") }
                    continue
                }
                refreshSongs()
                if (!Songs.isSeparated(app, key) && SeparationStatus.states.value[key] !is SepState.Running) {
                    SeparationService.enqueue(app, key, title)
                }
                if (toQueue) request(key)
            }
            _adding.value = null
        }
    }

    /** 點歌: plays at once if nothing is playing, else goes to the end of the 歌單. */
    fun request(key: String) {
        val st = _state.value
        val ended = !st.playing && st.duration > 0 && st.position >= st.duration - 0.5f
        val idle = st.status == KaraokeState.Status.Empty || st.status == KaraokeState.Status.Error || ended
        // The same song only once: already waiting, or being sung now.
        val at = _queue.value.indexOf(key)
        if (at >= 0) return toast("已經在排隊（第 ${at + 1} 首）")
        if (key == songKey && !idle) return toast("正在唱這首")
        if (idle && _queue.value.isEmpty()) play(key) else setQueue(_queue.value + key)
    }

    private fun toast(msg: String) = Toast.makeText(getApplication(), msg, Toast.LENGTH_SHORT).show()

    /** 插播: to the top of the queue. */
    fun insertNext(key: String) = setQueue(listOf(key) + (_queue.value - key))

    fun moveUp(index: Int) {
        val q = _queue.value.toMutableList()
        if (index <= 0 || index >= q.size) return
        q.add(index - 1, q.removeAt(index))
        setQueue(q)
    }

    fun removeFromQueue(index: Int) = setQueue(_queue.value.filterIndexed { i, _ -> i != index })

    /** 重新分離 a song that was stopped or failed. */
    fun separate(key: String) {
        val title = _songs.value.firstOrNull { it.key == key }?.title ?: key
        SeparationService.enqueue(getApplication(), key, title)
    }

    /** 下一首 (切歌), or when a song ends. */
    fun next() {
        val q = _queue.value
        if (q.isEmpty()) {
            NativeBridge.setPlaying(handle, false)
            return
        }
        setQueue(q.drop(1))
        play(q.first())
    }

    /** 刪除 from the library (and the queue); a song still separating is stopped. */
    fun deleteSong(key: String) {
        val app = getApplication<Application>()
        if (SeparationStatus.states.value[key] is SepState.Running) SeparationService.cancel(app, key)
        setQueue(_queue.value.filter { it != key })
        if (key == songKey) {
            NativeBridge.setPlaying(handle, false)
            songKey = null
            _state.value = KaraokeState()
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Songs.delete(app, key) }
            refreshSongs()
        }
    }

    private fun setQueue(q: List<String>) {
        _queue.value = q
        prefs.edit().putString("queue", q.joinToString("\n")).apply()
    }

    private fun refreshSongs() {
        val app = getApplication<Application>()
        viewModelScope.launch { _songs.value = withContext(Dispatchers.IO) { Songs.list(app) } }
    }

    /**
     * lyrics.json of [key] into the state. A separated song without lyrics
     * gets them made (LRCLIB + Whisper on its vocals, in the separation process).
     */
    private fun loadLyrics(key: String) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val (l, none) = withContext(Dispatchers.IO) { lyricsStore.load(key) to Songs.noLyricsMark(app, key).exists() }
            if (songKey != key) return@launch
            _state.update {
                it.copy(lyrics = l, lyricsStatus = when {
                    l != null -> ""
                    none -> SeparationService.NO_LYRICS
                    else -> it.lyricsStatus
                })
            }
            val pending = SeparationStatus.lyrics.value[key]
            if (l == null && !none && pending == null && Songs.isSeparated(app, key)) {
                SeparationService.enqueueLyrics(app, key, _state.value.title)
            }
        }
    }

    /** 抓歌詞 again (from the 曲庫). */
    fun remakeLyrics(key: String) {
        val app = getApplication<Application>()
        val title = _songs.value.firstOrNull { it.key == key }?.title ?: key
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                lyricsStore.clear(key)
                Songs.noLyricsMark(app, key).delete()
            }
            if (key == songKey) _state.update { it.copy(lyrics = null, lyricsStatus = SeparationService.LYRICS_WAITING) }
            SeparationService.enqueueLyrics(app, key, title)
        }
    }

    /** Loads a song from the library: 伴奏 + 人聲 if separated, else the original (separating meanwhile). */
    private fun play(key: String) {
        val app = getApplication<Application>()
        val title = _songs.value.firstOrNull { it.key == key }?.title ?: key.substringBeforeLast('_')
        songKey = key
        val keyShift = prefs.getInt("key_$key", 0)    // the key this song was sung in last time
        val guide = prefs.getFloat("guide_$key", 0f)
        _state.update {
            it.copy(status = KaraokeState.Status.Loading, title = title, message = "讀取中…", progress = 0f,
                    hasVocalStem = false, separation = SeparationStatus.states.value[key],
                    key = keyShift, tempo = 1f, guide = guide, position = 0f,
                    lyrics = null, lyricsStatus = "")
        }
        loadLyrics(key)
        NativeBridge.setTranspose(handle, keyShift.toFloat())
        NativeBridge.setTempo(handle, 1f)
        viewModelScope.launch {
            if (Songs.isSeparated(app, key)) {
                loadSeparated(key, keepPlace = false)
                return@launch
            }
            val err = withContext(Dispatchers.IO) {
                NativeBridge.setPlaying(handle, false)
                NativeBridge.loadStems(handle, arrayOf(Songs.original(app, key).absolutePath))
            }
            if (songKey != key) return@launch
            if (err != null) {
                _state.update { it.copy(status = KaraokeState.Status.Error, message = "讀不了這首：$err") }
                return@launch
            }
            setVocalGain(1f, fadeMs = 0)
            startPlaying(0f, true)
            _state.update { it.copy(status = KaraokeState.Status.Ready, message = "", progress = 1f, hasVocalStem = false, vocalsOn = true) }
            // The song being sung goes ahead of the others waiting to be separated.
            SeparationService.enqueue(app, key, title, first = true)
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
            setVocalGain(if (vocalsOn) 1f else _state.value.guide, fadeMs = 0)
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
        val st = _state.value
        val ended = !st.playing && st.duration > 0 && st.position >= st.duration - 0.5f
        // Nothing loaded yet (e.g. after a restart) or the song is over: start the 歌單.
        if ((st.status != KaraokeState.Status.Ready || ended) && _queue.value.isNotEmpty()) return next()
        if (st.status != KaraokeState.Status.Ready) return
        NativeBridge.setPlaying(handle, !st.playing)
    }

    /** Stops separating [key] (running or waiting). */
    fun stopSeparation(key: String) = SeparationService.cancel(getApplication(), key)

    fun seekTo(seconds: Float) {
        NativeBridge.seek(handle, seconds.toDouble().coerceAtLeast(0.0))
        _state.update { it.copy(position = seconds) }
    }

    fun skip(seconds: Float) = seekTo((_state.value.position + seconds).coerceIn(0f, _state.value.duration))

    /** 原唱／伴唱: the vocals stem up or down to the 導唱 level, with a short fade. */
    fun setVocals(on: Boolean) {
        if (!_state.value.hasVocalStem) return
        _state.update { it.copy(vocalsOn = on) }
        setVocalGain(if (on) 1f else _state.value.guide, fadeMs = 300)
        publishSession()
    }

    /** 導唱音量 (0..1): how much of the original singer stays in 伴唱. */
    fun setGuide(level: Float) {
        _state.update { it.copy(guide = level) }
        songKey?.let { prefs.edit().putFloat("guide_$it", level).apply() }
        if (!_state.value.vocalsOn) setVocalGain(level, fadeMs = 0)
    }

    /** 升降 Key, -6..+6 semitones; remembered per song. */
    fun setKey(semitones: Int) {
        val k = semitones.coerceIn(-6, 6)
        _state.update { it.copy(key = k) }
        NativeBridge.setTranspose(handle, k.toFloat())
        songKey?.let { prefs.edit().putInt("key_$it", k).apply() }
    }

    /** 速度 0.8..1.2, key unchanged. */
    fun setTempo(rate: Float) {
        val r = (Math.round(rate.coerceIn(0.8f, 1.2f) * 20) / 20f)
        _state.update { it.copy(tempo = r) }
        NativeBridge.setTempo(handle, r)
    }

    /** The engine smooths every change over 5 ms; steps every 20 ms make a gentle fade. */
    private fun setVocalGain(target: Float, fadeMs: Int) {
        fade?.cancel()
        if (fadeMs <= 0) {
            vocalGain = target
            NativeBridge.setStemGain(handle, VOCALS, target)
            return
        }
        val from = vocalGain
        fade = viewModelScope.launch {
            val steps = (fadeMs / 20).coerceAtLeast(1)
            for (i in 1..steps) {
                vocalGain = from + (target - from) * i / steps
                NativeBridge.setStemGain(handle, VOCALS, vocalGain)
                delay(20)
            }
        }
    }

    private fun publishSession() {
        val st = if (_state.value.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS,
                )
                .setState(st, (_state.value.position * 1000).toLong(), _state.value.tempo)
                .build(),
        )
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
        session.release()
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
