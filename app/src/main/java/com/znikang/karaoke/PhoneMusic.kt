package com.znikang.karaoke

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore

/** A song in the phone's media library, with the tags Android already read. */
data class PhoneTrack(
    val uri: Uri,
    val fileName: String,
    val size: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationSec: Double,
) {
    val key: String get() = Songs.keyFor(fileName, size)
    /** Android's tags, or (YouTube rips have none) artist / title from the file name. */
    val tags: SongTags get() = TitleCleaner.best(SongTags(title, artist, album, durationSec), fileName)
}

/** 手機音樂: every song Android's media library (MediaStore) knows, newest first. */
object PhoneMusic {
    /** The permission to read it: READ_MEDIA_AUDIO on Android 13+, else READ_EXTERNAL_STORAGE. */
    val permission: String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    fun scan(c: Context): List<PhoneTrack> {
        val col = if (Build.VERSION.SDK_INT >= 29) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                  else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
        )
        val out = mutableListOf<PhoneTrack>()
        c.contentResolver.query(
            col, proj, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, "${MediaStore.Audio.Media.DATE_ADDED} DESC",
        )?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(1) ?: continue
                val size = cur.getLong(2)
                if (size <= 0) continue
                fun tag(i: Int) = cur.getString(i)?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown>" }.orEmpty()
                out += PhoneTrack(
                    uri = ContentUris.withAppendedId(col, cur.getLong(0)),
                    fileName = name,
                    size = size,
                    title = tag(3).ifEmpty { name.substringBeforeLast('.') },
                    artist = tag(4),
                    album = tag(5),
                    durationSec = cur.getLong(6) / 1000.0,
                )
            }
        }
        return out
    }
}
