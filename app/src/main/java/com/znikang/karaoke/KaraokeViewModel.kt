package com.znikang.karaoke

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import android.os.Bundle
import android.os.SystemClock
import android.media.MediaMetadata
import android.content.Intent
import android.util.Log
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.widget.Toast
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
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
    val vocal: BooleanArray? = null,  // singing per 0.1 s in the vocals (間奏, line ends)
    val bg: BgTheme = BgTheme.AUTO,  // 背景 of this song
    val bgSkip: Int = 0,             // 換背景 presses (輪播 jumps ahead)
    val bgMusic: Float = 1f,         // 隨音樂 0..1
    val music: MusicMap? = null,     // beats, stem levels, sections of this song
    val lyricsStatus: String = "",  // "SenseVoice 聽寫人聲中…", "找不到歌詞…", "" when shown
    val scoring: Boolean = false,    // 音準評分 on (設定)
    val latencyMs: Int = 0,          // speaker / Bluetooth delay, taken off `position` (0 = unknown)
    val pitch: ShortArray? = null,   // the original singer's pitch per 20 ms (RefPitch)
    val score: ScoreView? = null,    // the score so far and the singer's pitch, while scoring
    val scoreResult: ScoreResult? = null,  // shown for a few seconds when a song ends
) {
    enum class Status { Empty, Loading, Ready, Error }
}

/** 設定 → NPU. */
data class NpuSettings(val hasPlan: Boolean = false, val useNpu: Boolean = true, val summary: String? = null)

class KaraokeViewModel(app: Application) : AndroidViewModel(app) {
    private val handle = App.instance.native
    private var streamOpen = false
    private var songKey: String? = null
    private val _state = MutableStateFlow(KaraokeState(bgMusic = Settings.bgMusic(app), bg = Settings.bgTheme(app), scoring = Settings.scoring(app)))
    val state: StateFlow<KaraokeState> = _state

    // 音準評分 (declared before init: the poll loop starts there)
    @Volatile private var scorer: PitchScorer? = null
    /** The song whose paused lyrics work was queued again (once, not on every status). */
    private var lastPausedRequeue: String? = null
    private var wasVisible = true
    /** Songs whose timing was started by itself in this run: once each (never in a loop). */
    private val autoLyrics = java.util.Collections.synchronizedSet(HashSet<String>())
    /** Song position as last polled, when (nanoTime), and how fast it moves: the mic frames' song time. */
    @Volatile private var posAt = 0f
    @Volatile private var posNanos = 0L
    @Volatile private var posRate = 0f
    private val mic = PitchMic { nanos, midi, rms ->
        val sc = scorer
        val st = _state.value
        if (sc != null && posRate > 0f && !st.vocalsOn) {
            val pos = posAt + (nanos - posNanos) / 1e9f * posRate
            sc.feed(pos, midi, rms, st.key)
        }
    }


    private val prefs = app.getSharedPreferences("songs", Context.MODE_PRIVATE)
    private val lyricsStore = LyricsStore(app)
    private var vocalGain = 1f       // what the vocals stem is set to now (for the fade)
    private var fade: Job? = null

    /**
     * The notification shade / lock screen (PlaybackService): play-pause, previous = from the top,
     * next = 下一首, and a 原唱／伴唱 button. A headset's or Bluetooth remote's next key
     * still switches 原唱／伴唱 (the handiest thing mid-song).
     */
    private val session = MediaSession(app, "Karaoke").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (!_state.value.playing) togglePlay() }
            override fun onPause() { if (_state.value.playing) togglePlay() }
            override fun onSkipToNext() = next()
            override fun onSkipToPrevious() = seekTo(0f)
            override fun onSeekTo(pos: Long) = seekTo(pos / 1000f)
            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == PlaybackService.CUSTOM_VOCALS) setVocals(!_state.value.vocalsOn)
            }
            override fun onMediaButtonEvent(intent: Intent): Boolean {
                @Suppress("DEPRECATION")
                val key = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (key?.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
                    if (key.action == KeyEvent.ACTION_DOWN) setVocals(!_state.value.vocalsOn)
                    return true
                }
                return super.onMediaButtonEvent(intent)
            }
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

    /** 手機音樂 (needs the music permission). */
    private val _phone = MutableStateFlow<List<PhoneTrack>?>(null)
    val phone: StateFlow<List<PhoneTrack>?> = _phone


    private val _subtitle = MutableStateFlow(
        SubtitleStyle(Settings.subtitleScale(app), SUBTITLE_THEMES.getOrElse(Settings.subtitleTheme(app)) { SUBTITLE_THEMES[0] }),
    )
    val subtitle: StateFlow<SubtitleStyle> = _subtitle

    /** 背景: this song's own choice, else the default from 設定. */
    private fun bgFor(key: String): BgTheme =
        prefs.getString("bg_$key", null)?.let { n -> BgTheme.entries.firstOrNull { it.name == n } } ?: Settings.bgTheme(getApplication())

    /** 背景 for the song being sung (remembered for it). */
    fun setSongBg(t: BgTheme) {
        songKey?.let { prefs.edit().putString("bg_$it", t.name).apply() }
        _state.update { it.copy(bg = t) }
    }

    /** 換背景: 輪播 moves on to the next theme now; a fixed theme becomes the next one (remembered). */
    fun nextBg() {
        val cur = _state.value.bg
        if (cur == BgTheme.AUTO) {
            _state.update { it.copy(bgSkip = it.bgSkip + 1) }
        } else {
            val fixed = BgTheme.entries.filter { it != BgTheme.AUTO }
            setSongBg(fixed[(fixed.indexOf(cur) + 1) % fixed.size])
        }
    }

    /** 隨音樂 (設定). */
    fun setBgMusic(v: Float) {
        Settings.setBgMusic(getApplication(), v)
        _state.update { it.copy(bgMusic = v) }
    }

    /**
     * After a song is loaded: its music map (made now from the WAVs just read
     * when it has none, or only one from before separation) and where the
     * singing is, into the state; then the WAVs decoded for the load are deleted.
     */
    private fun afterLoad(key: String, mix: Songs.Wav, vocals: Songs.Wav?) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val (mapVocal, pitch) = withContext(Dispatchers.Default) {
                try {
                    val f = MusicMap.file(Songs.dir(app, key))
                    val map = MusicMap.load(f)?.takeIf { it.withVocals || vocals == null } ?: run {
                        val err = NativeBridge.buildMusicMap(mix.file.path, vocals?.file?.path ?: "", f.path)
                        if (err != null) Log.w("Karaoke", "music map: $err")
                        MusicMap.load(f)
                    }
                    val vocal = vocals?.let { VocalActivity.load(app, key, it.file) }
                    // 音準評分: the original's pitch (worked out once, a few seconds, then cached).
                    val pitch = vocals?.let { runCatching { RefPitch.load(app, key, it.file) }.getOrNull() }
                    (map to vocal) to pitch
                } finally {
                    mix.done()
                    vocals?.done()
                }
            }
            val (map, vocal) = mapVocal
            if (songKey != key) return@launch
            if (pitch != null && pitch.isNotEmpty()) scorer = PitchScorer(pitch)
            _state.update { it.copy(music = map, vocal = vocal ?: it.vocal, pitch = pitch ?: it.pitch) }
        }
    }

    /**
     * Songs from before compressed storage (or left over by an interrupted separation):
     * their WAVs encoded to AAC and deleted, one at a time in the background,
     * skipping songs being worked on.
     */
    private fun compressOldSongs() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            Songs.cleanCache(app)
            delay(20_000)  // let the app settle first
            val dirs = Songs.root(app).listFiles()?.filter { it.isDirectory }.orEmpty()
            var done = 0
            for (d in dirs) {
                val key = d.name
                val hasWav = listOf("original.wav", "instrumental.wav", "vocals.wav").any { File(d, it).length() > 44 }
                if (!hasWav) continue
                val busy = SeparationStatus.states.value[key] is SepState.Running || key in MacSeparation.active ||
                    SeparationStatus.lyrics.value[key]?.let { it.isNotEmpty() && !SeparationService.lyricsFinished(it) } == true
                if (busy) continue
                runCatching { Songs.compress(app, key) }.onFailure { Log.w("Karaoke", "compress $key", it) }.onSuccess { done++ }
            }
            if (done > 0) {
                refreshSongs()
                withContext(Dispatchers.Main) { toast("已把 $done 首歌轉成 AAC 存（省空間）") }
            }
        }
    }

    /** 預設背景: songs without their own choice. */
    fun setDefaultBg(t: BgTheme) {
        Settings.setBgTheme(getApplication(), t)
        val key = songKey
        if (key == null || !prefs.contains("bg_$key")) _state.update { it.copy(bg = t) }
    }

    fun setSubtitleScale(v: Float) {
        Settings.setSubtitleScale(getApplication(), v)
        _subtitle.update { it.copy(scale = v) }
    }

    fun setSubtitleTheme(i: Int) {
        Settings.setSubtitleTheme(getApplication(), i)
        _subtitle.update { it.copy(theme = SUBTITLE_THEMES[i]) }
    }

    val npuTest = NpuTester(app, viewModelScope)
    private val _npu = MutableStateFlow(NpuSettings())
    val npu: StateFlow<NpuSettings> = _npu

    init {
        refreshNpu()
        refreshSongs()
        compressOldSongs()
        // Media library already allowed: index it (fills in tags of older 曲庫 songs).
        if (ContextCompat.checkSelfPermission(app, PhoneMusic.permission) == PackageManager.PERMISSION_GRANTED) scanPhone()
        _queue.value = prefs.getString("queue", "")!!.split("\n").filter { it.isNotEmpty() && Songs.exists(app, it) }
        // Songs waiting in the queue get separated (again) after a restart.
        for (k in _queue.value) if (!Songs.isSeparated(app, k)) enqueueSeparation(k, k.substringBeforeLast('_'))
        viewModelScope.launch {
            var wasRunning = false
            npuTest.state.collect { if (wasRunning && !it.running) refreshNpu(); wasRunning = it.running }
        }
        // Engine state for the UI, and freeing tracks the audio thread let go of.
        viewModelScope.launch {
            val v = FloatArray(6)
            var tick = 0
            var pausedSince = 0L
            while (isActive) {
                NativeBridge.getState(handle, v)
                if (v[4] > 0.5f) {
                    val wasPlaying = _state.value.playing
                    _state.update {
                        it.copy(position = v[0], duration = v[1], playing = v[2] > 0.5f, level = v[3].coerceIn(0f, 1f),
                            latencyMs = (v[5] * 1000).toInt())
                    }
                    if (wasPlaying != _state.value.playing) {
                        publishSession()
                        // The engine stops by itself at the end: next song in the queue.
                        val st = _state.value
                        if (!st.playing && st.status == KaraokeState.Status.Ready && st.duration > 0 && st.position >= st.duration - 0.5f) {
                            finishScore()
                            next()
                        }
                    }
                }
                if (++tick % 20 == 0) NativeBridge.collectGarbage(handle)
                pollScoring()
                // Battery: a low-latency audio stream wakes the CPU every few ms even while it
                // plays silence, so close it 5 s after pausing (play opens it again).
                val now = SystemClock.elapsedRealtime()
                val playing = _state.value.playing
                if (playing) pausedSince = 0L else if (pausedSince == 0L) pausedSince = now
                if (!playing && streamOpen && now - pausedSince > 5_000) {
                    NativeBridge.stop(handle)
                    streamOpen = false
                }
                // Poll for the screen at ~30/s only while it shows; in the background just for
                // the end of the song (next in the queue) and the shade's play / pause.
                delay(
                    when {
                        App.visible && playing -> 33L
                        App.visible -> 200L
                        playing -> 250L
                        else -> 1_000L
                    },
                )
            }
        }
        // Lyrics of the current song: progress text, and load them when they are made.
        viewModelScope.launch {
            var lastLyrics = emptyMap<String, String>()
            SeparationStatus.lyrics.collect { all ->
                if (all.any { (k, v) -> v == SeparationStatus.LYRICS_DONE && lastLyrics[k] != v } ||
                    all.any { (k, v) -> v == SeparationService.NO_LYRICS && lastLyrics[k] != v }) refreshSongs()
                lastLyrics = all
                val key = songKey ?: return@collect
                val msg = all[key] ?: return@collect
                if (msg == SeparationStatus.LYRICS_DONE) loadLyrics(key) else _state.update { it.copy(lyricsStatus = msg) }
                // Set aside while the app was away but it is back already: queue it again.
                if (msg == SeparationService.LYRICS_PAUSED && App.visible && lastPausedRequeue != key) {
                    lastPausedRequeue = key
                    SeparationService.enqueueLyrics(getApplication(), key, _state.value.title)
                } else if (msg != SeparationService.LYRICS_PAUSED && lastPausedRequeue == key) lastPausedRequeue = null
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

    /** 加入歌曲 from the file picker: tags read from each file (or "Artist - Title" in its name). */
    fun addFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    val (name, size) = nameAndSize(uri)
                    AddItem(uri, Songs.keyFor(name, size), name, TitleCleaner.best(readSongTags(app, uri, name), name))
                }
            }
            add(items)
        }
    }

    /** 從手機音樂加入: the tags Android's media library already has. */
    fun addTracks(tracks: List<PhoneTrack>) {
        if (tracks.isEmpty()) return
        viewModelScope.launch { add(tracks.map { AddItem(it.uri, it.key, it.fileName, it.tags) }) }
    }

    private data class AddItem(val uri: Uri, val key: String, val fileName: String, val tags: SongTags)

    /**
     * Into the 曲庫: decode (kept), save title and tags, fetch the lyrics text
     * from LRCLIB at once (a few seconds: line-timed subtitles before anything
     * else), then queue the separation (Whisper times the lyrics word by word
     * after it). Singing is separate: 點歌 puts a song on the 歌單.
     */
    private suspend fun add(items: List<AddItem>) {
        val app = getApplication<Application>()
        for ((i, item) in items.withIndex()) {
            val title = displayTitle(item.tags, item.fileName)
            _adding.value = "讀取 ${i + 1}/${items.size}：$title"
            val err = withContext(Dispatchers.IO) {
                try {
                    if (!Songs.exists(app, item.key)) keepSource(item.uri, item.key, item.fileName)
                    Songs.saveMeta(app, item.key, title)
                    lyricsStore.saveTags(item.key, item.tags)
                    null
                } catch (e: Exception) {
                    e.message ?: e.toString()
                }
            }
            if (err != null) {
                toast("讀不了 $title：$err")
                continue
            }
            refreshSongs()
            _adding.value = "找歌詞 ${i + 1}/${items.size}：$title"
            fetchLrclib(item.key, item.tags)
            refreshSongs()
            if (!Songs.isSeparated(app, item.key) && SeparationStatus.states.value[item.key] !is SepState.Running) {
                enqueueSeparation(item.key, title)
            }
        }
        _adding.value = null
    }

    /** "Artist - Title" when the tags have both, else the title. */
    private fun displayTitle(t: SongTags, fileName: String): String {
        val title = t.title.ifBlank { fileName.substringBeforeLast('.') }
        return if (t.artist.isNotBlank()) "${t.artist} - $title" else title
    }

    /** LRCLIB lyrics (line timing) for a song without lyrics yet. Network errors are ignored. */
    private suspend fun fetchLrclib(key: String, tags: SongTags) = withContext(Dispatchers.IO) {
        if (lyricsStore.load(key) != null) return@withContext
        val hit = runCatching { findLyrics(tags) }.getOrNull() ?: return@withContext
        lyricsStore.save(key, hit.toLyrics())
    }

    /**
     * LRCLIB: exact tags, then free text "artist title", then the title alone;
     * the closest length wins (an MV can be a little longer than the album cut).
     * Whisper checks it against the vocals later (a wrong song is replaced).
     */
    private fun findLyrics(t: SongTags): LrcLib.Hit? {
        LrcLib.find(t)?.let { return it }
        for (q in listOf(TitleCleaner.query(t), t.title).distinct().filter { it.isNotBlank() }) {
            LrcLib.rank(LrcLib.search(q), t.durationSec).firstOrNull()?.let { return it }
        }
        return null
    }

    /**
     * 曲庫 songs added before tags were kept: find the same file (name + size)
     * in the media library, save its tags and title, and fetch LRCLIB lyrics.
     */
    private fun backfill(tracks: List<PhoneTrack>) {
        val app = getApplication<Application>()
        val byKey = tracks.associateBy { it.key }
        viewModelScope.launch {
            var changed = false
            val library = withContext(Dispatchers.IO) { Songs.list(app) }
            for (song in library) {
                val t = byKey[song.key] ?: continue
                val saved = withContext(Dispatchers.IO) { lyricsStore.loadTags(song.key) }
                val best = TitleCleaner.best(saved ?: t.tags, t.fileName)
                if (saved == best) continue
                // No tags yet, or tags read badly from a YouTube file name ("「I for You」MV").
                withContext(Dispatchers.IO) {
                    lyricsStore.saveTags(song.key, best)
                    Songs.saveMeta(app, song.key, displayTitle(best, t.fileName))
                }
                if (withContext(Dispatchers.IO) { lyricsStore.load(song.key) } == null) {
                    fetchLrclib(song.key, best)
                    if (withContext(Dispatchers.IO) { lyricsStore.load(song.key) } != null) withContext(Dispatchers.IO) {
                        Songs.noLyricsMark(app, song.key).delete()   // found now: time it with Whisper again
                        Songs.whisperTriedMark(app, song.key).delete()
                    }
                }
                changed = true
            }
            if (changed) {
                refreshSongs()
                songKey?.let { loadLyrics(it) }
            }
        }
    }

    fun scanPhone() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val tracks = withContext(Dispatchers.IO) { runCatching { PhoneMusic.scan(app) }.getOrDefault(emptyList()) }
            _phone.value = tracks
            backfill(tracks)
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

    /** 設定 → 診斷報告: Download/karaoke-log.txt now (CPU per thread, how processes ended, log). */
    fun exportDiagnostics() {
        Diagnostics.writeReport(getApplication()) { ok ->
            viewModelScope.launch { toast(if (ok) "已存到「下載」資料夾：karaoke-log.txt" else "診斷報告存不了") }
        }
    }

    private fun toast(msg: String) =
        Toast.makeText(getApplication(), msg, if (msg.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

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
        enqueueSeparation(key, title)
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
        if (SeparationStatus.states.value[key] is SepState.Running) cancelSeparation(key)
        setQueue(_queue.value.filter { it != key })
        if (key == songKey) {
            NativeBridge.setPlaying(handle, false)
            songKey = null
            _state.value = KaraokeState(bgMusic = Settings.bgMusic(getApplication()), bg = Settings.bgTheme(getApplication()))
            publishSession()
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
            val tried = withContext(Dispatchers.IO) { Songs.whisperTriedMark(app, key).exists() }
            if (songKey != key) return@launch
            _state.update {
                it.copy(lyrics = l, lyricsStatus = when {
                    l != null -> ""
                    none -> SeparationService.NO_LYRICS
                    else -> it.lyricsStatus
                })
            }
            // Lyrics work still waiting or running for this song (finished or empty = none).
            val pending = SeparationStatus.lyrics.value[key]?.takeIf { it.isNotEmpty() && !SeparationService.lyricsFinished(it) }
            // Not word-timed yet (none, or LRCLIB's lines only): Whisper on the vocals, once.
            if ((l == null || !l.hasWords) && !none && !tried && pending == null && App.visible &&
                autoLyrics.add(key) && Songs.isSeparated(app, key)) {
                SeparationService.enqueueLyrics(app, key, _state.value.title)
            }
        }
    }

    // ---------------------------------------------------------------- 歌詞 sheet

    /** Search fields to start with: the song's tags (cleaned from the file name when it had none). */
    fun lyricsQuery(): SongTags {
        val key = songKey ?: return SongTags("", "", "", 0.0)
        return lyricsStore.loadTags(key) ?: SongTags(_state.value.title, "", "", _state.value.duration.toDouble())
    }

    /** 手動搜尋 on LRCLIB, closest length first. Blocking network: call from a coroutine. */
    suspend fun searchLyrics(title: String, artist: String): List<LrcLib.Hit> = withContext(Dispatchers.IO) {
        val dur = _state.value.duration.toDouble()
        val hits = runCatching {
            val a = if (artist.isNotBlank()) LrcLib.search(title, artist) else emptyList()
            a + LrcLib.search(listOf(artist, title).filter { it.isNotBlank() }.joinToString(" "))
        }.getOrDefault(emptyList())
        LrcLib.rank(hits.distinctBy { it.id }, dur)
    }

    /** Use [hit] for the song being sung; Whisper times it to these vocals (when separated). */
    fun pickLyrics(hit: LrcLib.Hit) {
        val key = songKey ?: return
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                lyricsStore.save(key, hit.toLyrics())
                Songs.noLyricsMark(app, key).delete()
                Songs.whisperTriedMark(app, key).delete()
            }
            SeparationStatus.setLyrics(key, "")
            _state.update { it.copy(lyrics = null, lyricsStatus = "") }
            refreshSongs()
            loadLyrics(key)  // shows them at once; queues Whisper timing if the song is separated
        }
    }

    /**
     * 貼上歌詞: lyrics typed or pasted for the song being sung (one line per line; for a
     * song LRCLIB doesn't have), timed to the vocals (or the original) at once.
     */
    fun pasteLyrics(text: String) {
        val key = songKey ?: return
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return
        val app = getApplication<Application>()
        val tags = lyricsQuery()
        val l = SongLyrics(source = "貼上", id = 0, trackName = tags.title, artistName = tags.artist, durationSec = 0.0,
            synced = emptyList(), plain = lines.joinToString("\n"))
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                lyricsStore.save(key, l)
                Songs.noLyricsMark(app, key).delete()
                Songs.whisperTriedMark(app, key).delete()
            }
            SeparationStatus.setLyrics(key, "")
            _state.update { it.copy(lyrics = l, lyricsStatus = SeparationService.LYRICS_WAITING) }
            refreshSongs()
            SeparationService.enqueueLyrics(app, key, _state.value.title)
        }
    }

    /** 早／晚: moves every line (+ = later). */
    fun shiftLyrics(ms: Long) = editLyrics { it.copy(offsetMs = it.offsetMs + ms) }

    /** 這行從現在開始: line [index] starts at the current position (the rest stretches between marks). */
    fun anchorLine(index: Int) = editLyrics { it.withAnchor(index, (_state.value.position * 1000).toLong()) }

    fun clearTiming() = editLyrics { it.copy(offsetMs = 0, anchors = emptyList()) }

    private fun editLyrics(f: (SongLyrics) -> SongLyrics) {
        val key = songKey ?: return
        val l = _state.value.lyrics ?: return
        val n = f(l)
        _state.update { it.copy(lyrics = n) }
        viewModelScope.launch(Dispatchers.IO) { lyricsStore.save(key, n) }
    }

    /**
     * 重新對時間: the same lyrics (a version picked by hand stays), timed to the
     * vocals again by Whisper with the current aligner. Starts from the LRC's own
     * line times when LRCLIB still has these lyrics (aligned lyrics keep only
     * their aligned times), else from the times shown now (marks and 早／晚 in).
     */
    fun retimeLyrics(key: String) {
        val app = getApplication<Application>()
        val title = _songs.value.firstOrNull { it.key == key }?.title ?: key
        viewModelScope.launch {
            val reset = withContext(Dispatchers.IO) {
                val l = lyricsStore.load(key)
                if (l != null && l.synced.isNotEmpty()) {
                    val lines = l.synced.map { it.text }
                    val tags = lyricsStore.loadTags(key) ?: SongTags(title, "", "", 0.0)
                    fun same(a: String, b: String) = LyricsAligner.normalize(a).filter { !it.isWhitespace() } ==
                        LyricsAligner.normalize(b).filter { !it.isWhitespace() }
                    val lrc = runCatching { LrcLib.find(tags) }.getOrNull()?.synced?.let { LrcParser.parse(it) }
                        ?.filter { it.text.isNotBlank() }
                        ?.takeIf { p -> p.size == lines.size && p.indices.count { same(p[it].text, lines[it]) } >= lines.size * 0.8 }
                    val times = lrc?.map { it.timeMs } ?: l.synced.indices.map { l.timeOf(it) }
                    val n = l.copy(
                        synced = lines.indices.map { LyricLine(times[it], lines[it]) },
                        words = emptyList(), offsetMs = 0, anchors = emptyList(),
                    )
                    lyricsStore.save(key, n)
                }
                Songs.noLyricsMark(app, key).delete()
                Songs.whisperTriedMark(app, key).delete()
                lyricsStore.load(key)
            }
            SeparationStatus.setLyrics(key, "")
            if (key == songKey) _state.update { it.copy(lyrics = reset, lyricsStatus = SeparationService.LYRICS_WAITING) }
            SeparationService.enqueueLyrics(app, key, title)
        }
    }

    /** The song on stage (its library key), if any. */
    fun currentKey(): String? = songKey

    /** 抓歌詞 again (from the 曲庫). */
    fun remakeLyrics(key: String) {
        val app = getApplication<Application>()
        val title = _songs.value.firstOrNull { it.key == key }?.title ?: key
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                lyricsStore.clear(key)
                Songs.noLyricsMark(app, key).delete()
                Songs.whisperTriedMark(app, key).delete()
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
                    lyrics = null, lyricsStatus = "", vocal = null, bg = bgFor(key), music = null,
                    pitch = null, score = null)
        }
        scorer = null
        loadLyrics(key)
        NativeBridge.setTranspose(handle, keyShift.toFloat())
        NativeBridge.setTempo(handle, 1f)
        viewModelScope.launch {
            if (Songs.isSeparated(app, key)) {
                loadSeparated(key, keepPlace = false)
                return@launch
            }
            // Kept compressed: decoded for this load (a second or two), then the WAV goes.
            val (err, wav) = withContext(Dispatchers.IO) {
                NativeBridge.setPlaying(handle, false)
                val w = try { Songs.wav(app, key, Songs.Part.ORIGINAL) } catch (e: Exception) { return@withContext (e.message ?: "解碼失敗") to null }
                    ?: return@withContext "找不到這首的檔案" to null
                NativeBridge.loadStems(handle, arrayOf(w.file.path)) to w
            }
            if (err != null || wav == null) {
                wav?.done()
                if (songKey == key) _state.update { it.copy(status = KaraokeState.Status.Error, message = "讀不了這首：$err") }
                return@launch
            }
            afterLoad(key, wav, null)
            if (songKey != key) return@launch
            setVocalGain(1f, fadeMs = 0)
            startPlaying(0f, true)
            _state.update { it.copy(status = KaraokeState.Status.Ready, message = "", progress = 1f, hasVocalStem = false, vocalsOn = true) }
            publishSession()
            // The song being sung goes ahead of the others waiting to be separated.
            enqueueSeparation(key, title, first = true)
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
            // Both stems decoded for this load (AAC -> WAV in the cache), then the WAVs go.
            val (err, wavs) = withContext(Dispatchers.IO) {
                var last: String? = null
                for (attempt in 0..1) {  // a just-separated WAV may be encoded to AAC meanwhile: once more
                    val i = try { Songs.wav(app, key, Songs.Part.INSTRUMENTAL) } catch (e: Exception) { last = e.message; null }
                    val v = try { Songs.wav(app, key, Songs.Part.VOCALS) } catch (e: Exception) { last = e.message; null }
                    if (i != null && v != null) {
                        val e = NativeBridge.loadStems(handle, arrayOf(i.file.path, v.file.path))
                        if (e == null) return@withContext null to (i to v)
                        last = e
                    }
                    i?.done(); v?.done()
                }
                (last ?: "找不到分好的檔") to null
            }
            if (wavs != null) afterLoad(key, wavs.first, wavs.second)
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
            publishSession()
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
        // The stream is closed after a pause (battery): open it again first.
        if (!st.playing && !streamOpen) streamOpen = NativeBridge.start(handle)
        NativeBridge.setPlaying(handle, !st.playing)
    }

    /** Stops separating [key] (running or waiting). */
    /**
     * 停止 in the work list: the separation, or the lyrics timing. Stopping Whisper ends
     * the separation process, so what was waiting there is queued again after it.
     */
    fun stopSeparation(key: String) {
        val app = getApplication<Application>()
        val waitingSep = SeparationStatus.states.value.filter { (k, v) ->
            k != key && v is SepState.Running && v.stage.startsWith("排隊中") && k !in MacSeparation.active
        }.keys
        val waitingLyrics = SeparationStatus.lyrics.value.filter { (k, v) -> k != key && SeparationService.lyricsWaiting(v) }.keys
        cancelSeparation(key)
        if (waitingSep.isEmpty() && waitingLyrics.isEmpty()) return
        viewModelScope.launch {
            delay(2_000)
            // (Still queued in a live process: these are ignored there.)
            for (k in waitingSep) if ((SeparationStatus.states.value[k] as? SepState.Running)?.stage?.startsWith("排隊中") == true)
                SeparationService.enqueue(app, k, SeparationStatus.titles[k] ?: k)
            for (k in waitingLyrics) if (SeparationStatus.lyrics.value[k]?.let(SeparationService::lyricsWaiting) == true)
                SeparationService.enqueueLyrics(app, k, SeparationStatus.titles[k] ?: k, first = false)
        }
    }

    fun seekTo(seconds: Float) {
        NativeBridge.seek(handle, seconds.toDouble().coerceAtLeast(0.0))
        _state.update { it.copy(position = seconds) }
        publishSession()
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

    /** The song, its state and the buttons, to the session (shade, lock screen, Bluetooth) and the notification. */
    private fun publishSession() {
        val s = _state.value
        val app = getApplication<Application>()
        if (s.status == KaraokeState.Status.Empty || songKey == null) {
            PlaybackService.update(app, session, null)
            return
        }
        val st = if (s.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val ps = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO,
            )
            .setState(st, (s.position * 1000).toLong(), if (s.playing) s.tempo else 0f)
        if (s.hasVocalStem) {
            ps.addCustomAction(
                PlaybackState.CustomAction.Builder(
                    PlaybackService.CUSTOM_VOCALS,
                    if (s.vocalsOn) "原唱 → 伴唱" else "伴唱 → 原唱",
                    if (s.vocalsOn) R.drawable.ic_mic else R.drawable.ic_mic_off,
                ).build(),
            )
        }
        session.setPlaybackState(ps.build())
        val mode = if (!s.hasVocalStem) "原曲" else if (s.vocalsOn) "原唱" else "伴唱"
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, s.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, mode)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, (s.duration * 1000).toLong())
                .build(),
        )
        PlaybackService.update(app, session, PlaybackService.NowPlaying(s.title, s.playing, s.hasVocalStem, s.vocalsOn))
    }

    fun stopSeparation() {
        songKey?.let { cancelSeparation(it) }
    }

    fun retrySeparation() {
        val key = songKey ?: return
        enqueueSeparation(key, _state.value.title)
    }

    /** Stops [key]'s separation, on the phone or on the Mac. */
    fun cancelSeparation(key: String) {
        macRuns.remove(key)?.let { run ->
            run.job.cancel()
            run.macId?.let { id -> viewModelScope.launch(Dispatchers.IO) { runCatching { mac.cancelJob(id) } } }
            MacSeparation.active.remove(key)
            SeparationStatus.set(key, SepState.Failed("已停止"))
            return
        }
        SeparationService.cancel(getApplication(), key)
    }

    // -------------------------------------------------------------------- Mac (StemDJ for Mac)

    val mac = MacClient(app)
    private class MacRun(val job: Job) { @Volatile var macId: String? = null }
    private val macRuns = java.util.concurrent.ConcurrentHashMap<String, MacRun>()
    private val _macSongs = MutableStateFlow<List<MacSong>>(emptyList())
    val macSongs: StateFlow<List<MacSong>> = _macSongs
    private val _macStatus = MutableStateFlow("")
    val macStatus: StateFlow<String> = _macStatus
    private val _useMac = MutableStateFlow(Settings.useMac(app))
    val useMac: StateFlow<Boolean> = _useMac

    fun setUseMac(on: Boolean) {
        Settings.setUseMac(getApplication(), on)
        _useMac.value = on
    }

    suspend fun pairMac(m: MacService, code: String): String? = withContext(Dispatchers.IO) {
        try { mac.pair(m, code); null } catch (e: Exception) { e.message ?: "配對失敗" }
    }

    /**
     * Separation of [key]: on the Mac when 交給 Mac is on and one is paired
     * (back to the phone if it can't be reached), else on the phone.
     */
    private fun enqueueSeparation(key: String, title: String, first: Boolean = false) {
        if (key in MacSeparation.active) return
        if (_useMac.value && mac.pairedName != null) separateOnMac(key, title)
        else SeparationService.enqueue(getApplication(), key, title, first = first)
    }

    private fun separateOnMac(key: String, title: String) {
        val app = getApplication<Application>()
        MacSeparation.active += key
        SeparationStatus.titles[key] = title
        SeparationStatus.set(key, SepState.Running("交給 Mac", 0f))
        val started = SystemClock.elapsedRealtime()
        lateinit var run: MacRun
        // Started after it is registered, so a quick failure can't leave a stale entry.
        run = MacRun(viewModelScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val dir = MacSeparation.stemDir(app, key).apply { deleteRecursively() }
                val timing = MacSeparation.Timing()
                // The song as added (an MP3 is small); a WAV only if there is nothing else.
                val src = Songs.source(app, key)
                val wav = if (src == null) Songs.wav(app, key, Songs.Part.ORIGINAL) ?: error("找不到原曲") else null
                val upload = src ?: wav!!.file
                timing.bytes("上傳", upload.length())
                try {
                    mac.separate(Uri.fromFile(upload), title.replace('/', '／') + "." + upload.extension, dir,
                        onJobId = { run.macId = it }, karaoke = true) { stage, p ->
                        timing.stage(stage)
                        SeparationStatus.set(key, SepState.Running(stage, p))
                    }
                } finally {
                    wav?.done()
                }
                timing.bytes("下載", MacSeparation.stemBytes(app, key))
                timing.mark("合成")
                SeparationStatus.set(key, SepState.Running("合成伴奏", 1f))
                val id = MacSeparation.finish(app, key)
                macRuns.remove(key)
                MacSeparation.active.remove(key)
                val detail = "Mac：" + timing.summary()
                SeparationStatus.set(key, SepState.Done((SystemClock.elapsedRealtime() - started) / 1000f, detail = detail))
                withContext(Dispatchers.Main) { toast("$title 分好了 · $detail") }
                refreshSongs()
                fetchMacLyrics(key, id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Mac is off / elsewhere / failed: the phone does it.
                macRuns.remove(key)
                MacSeparation.active.remove(key)
                withContext(Dispatchers.Main) {
                    toast("Mac 分離不行（${e.message}），改用手機")
                    SeparationService.enqueue(app, key, title, first = key == songKey)
                }
            }
        })
        macRuns[key] = run
        run.job.start()
    }

    /** The Mac's library (songs dragged into StemDJ for Mac). */
    fun refreshMacSongs() {
        viewModelScope.launch(Dispatchers.IO) {
            _macStatus.value = "讀取 Mac 曲庫…"
            _macStatus.value = try {
                _macSongs.value = mac.listSongs()
                if (_macSongs.value.isEmpty()) "Mac 的曲庫是空的（把歌拖進 Mac 版 StemDJ）" else ""
            } catch (e: Exception) {
                "讀不到 Mac 曲庫：${e.message}"
            }
        }
    }

    /** A song the Mac already separated, into the 曲庫: six stems -> original, instrumental, vocals, + its lyrics. */
    fun downloadFromMac(s: MacSong) {
        val app = getApplication<Application>()
        val key = "mac-" + s.id
        if (key in MacSeparation.active) return
        MacSeparation.active += key
        SeparationStatus.titles[key] = s.title
        SeparationStatus.set(key, SepState.Running("從 Mac 下載", 0f))
        val started = SystemClock.elapsedRealtime()
        val run = MacRun(viewModelScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                Songs.saveMeta(app, key, s.title)
                val timing = MacSeparation.Timing()
                mac.download(s.id, MacSeparation.stemDir(app, key), karaoke = true) { stage, p ->
                    timing.stage(stage)
                    SeparationStatus.set(key, SepState.Running(stage, p))
                }
                timing.bytes("下載", MacSeparation.stemBytes(app, key))
                timing.mark("合成")
                SeparationStatus.set(key, SepState.Running("合成伴奏", 1f))
                MacSeparation.finish(app, key)
                val detail = "Mac：" + timing.summary()
                SeparationStatus.set(key, SepState.Done((SystemClock.elapsedRealtime() - started) / 1000f, detail = detail))
                withContext(Dispatchers.Main) { toast("${s.title} 下載好了 · $detail") }
                refreshSongs()
                fetchMacLyrics(key, s.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SeparationStatus.set(key, SepState.Failed("從 Mac 下載失敗：${e.message}"))
            } finally {
                macRuns.remove(key)
                MacSeparation.active.remove(key)
            }
        })
        macRuns[key] = run
        run.job.start()
    }

    fun requestMacSeparate(s: MacSong) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { mac.requestSeparate(s.id) }.onFailure { withContext(Dispatchers.Main) { toast("${it.message}") } }
            delay(500)
            refreshMacSongs()
        }
    }

    /** Keys of Mac songs already in the 曲庫. */
    fun macOnPhone(): Set<String> = _songs.value.map { it.key }.filter { it.startsWith("mac-") }.map { it.removePrefix("mac-") }.toSet()

    /**
     * The Mac's word-timed lyrics for job [id] (it runs Whisper after separating):
     * waits up to 3 minutes. Kept if word-timed, or if the song had none; else the
     * phone's own lyrics work runs when the song is sung, as for any other.
     */
    private suspend fun fetchMacLyrics(key: String, id: String) {
        if (id.isEmpty()) return
        val app = getApplication<Application>()
        repeat(36) {
            when (val r = mac.lyrics(id)) {
                is MacClient.MacLyrics.Ready -> {
                    val l = SongLyrics.fromMac(r.json) ?: return
                    val had = runCatching { lyricsStore.load(key) }.getOrNull()
                    if (l.words.isNotEmpty() || had == null) {
                        lyricsStore.save(key, l)
                        Songs.whisperTriedMark(app, key).writeText("mac")
                        refreshSongs()
                        withContext(Dispatchers.Main) { if (songKey == key) loadLyrics(key) }
                    }
                    return
                }
                MacClient.MacLyrics.Pending -> delay(5_000)
                else -> return
            }
        }
    }

    fun refreshNpu() {
        val c = getApplication<Application>()
        _npu.value = NpuSettings(Settings.npuConfig(c) != null, Settings.useNpu(c), Settings.npuSummary(c))
    }

    fun setUseNpu(on: Boolean) {
        Settings.setUseNpu(getApplication(), on)
        refreshNpu()
    }

    // ------------------------------------------------------------------ 音準評分

    /** 設定 → 音準評分 (the mic permission is asked for by the switch first). */
    fun setScoring(on: Boolean) {
        Settings.setScoring(getApplication(), on)
        _state.update { it.copy(scoring = on, score = if (on) it.score else null) }
        if (!on) mic.stop()
    }

    /**
     * Every poll: the mic runs only while a separated song plays with the app on
     * screen and scoring is on; the score and the singer's pitch go to the stage.
     */
    private fun pollScoring() {
        val st = _state.value
        // Back on screen: the current song's Whisper timing, if it was skipped while away.
        if (App.visible && !wasVisible) songKey?.let { loadLyrics(it) }
        wasVisible = App.visible
        posAt = st.position
        posNanos = System.nanoTime()
        posRate = if (st.playing) st.tempo else 0f
        val want = st.scoring && App.visible && st.playing && scorer != null && st.hasVocalStem
        if (want && !mic.isRunning) mic.start(getApplication())
        else if (!want && mic.isRunning) mic.stop()
        val sc = scorer
        if (st.scoring && sc != null && App.visible) {
            val v = sc.view(active = !st.vocalsOn)
            if (v != st.score) _state.update { it.copy(score = v) }
        }
    }

    /** The song played to the end: its score, if enough was sung along (best per song kept). */
    private fun finishScore() {
        val sc = scorer ?: return
        val st = _state.value
        val key = songKey ?: return
        mic.stop()
        if (!st.scoring || !sc.complete()) return
        val score = sc.score()
        val best = prefs.getInt("best_$key", -1)
        if (score > best) prefs.edit().putInt("best_$key", score).apply()
        val result = ScoreResult(st.title, score, best in 0 until score, System.currentTimeMillis())
        _state.update { it.copy(scoreResult = result) }
        viewModelScope.launch {
            delay(8_000)
            _state.update { if (it.scoreResult === result) it.copy(scoreResult = null) else it }
        }
    }

    override fun onCleared() {
        mic.stop()
        mac.stopDiscovery()
        // The engine belongs to the process (App); just stop the song.
        NativeBridge.setPlaying(handle, false)
        PlaybackService.update(getApplication(), session, null)
        session.release()
    }

    /**
     * The song as added, kept compressed as source.<ext>: an MP3 / M4A / OGG…
     * copied as it is (after checking it decodes); a WAV / FLAC / AIFF encoded to AAC.
     */
    private fun keepSource(uri: Uri, key: String, fileName: String) {
        val app = getApplication<Application>()
        val dir = Songs.dir(app, key)
        val ext = fileName.substringAfterLast('.', "").lowercase().takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "mp3"
        val tmpWav = File(File(app.cacheDir, "wav").apply { mkdirs() }, "$key-add-${System.nanoTime()}.wav")
        try {
            // Decoding it once tells whether this phone can play it at all.
            AudioDecoder.decodeToWav(app, uri, tmpWav)
            if (ext in setOf("wav", "wave", "flac", "aif", "aiff", "aifc")) {
                AacFile.encodeWav(tmpWav, File(dir, "source.m4a"), Songs.BITRATE)
            } else {
                val part = File(dir, "source.$ext.part")
                (app.contentResolver.openInputStream(uri) ?: error("打不開檔案")).use { input ->
                    part.outputStream().use { input.copyTo(it, 256 * 1024) }
                }
                if (!part.renameTo(File(dir, "source.$ext"))) error("無法寫入")
            }
        } finally {
            tmpWav.delete()
        }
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

    companion object {
        const val ACCOMPANIMENT = 0
        const val VOCALS = 1
    }
}
