package com.znikang.karaoke

import android.content.Context
import java.io.File
import java.io.FileNotFoundException

/**
 * Where things live on disk:
 *   files/songs/<key>/original.wav      the decoded song
 *   files/songs/<key>/instrumental.wav  伴奏 (drums + bass + other)
 *   files/songs/<key>/vocals.wav        人聲
 *   files/models/htdemucs*              the model, copied out of the APK once
 */
object Songs {
    fun root(c: Context) = File(c.filesDir, "songs").apply { mkdirs() }
    fun dir(c: Context, key: String) = File(root(c), key).apply { mkdirs() }
    fun original(c: Context, key: String) = File(dir(c, key), "original.wav")
    fun instrumental(c: Context, key: String) = File(dir(c, key), "instrumental.wav")
    fun vocals(c: Context, key: String) = File(dir(c, key), "vocals.wav")

    fun isSeparated(c: Context, key: String) =
        instrumental(c, key).length() > 44 && vocals(c, key).length() > 44

    /** htdemucs parts manifest + parts, copied from assets on first use (or when changed). Blocking. */
    fun ensureModel(c: Context): File {
        val manifest = ensureAsset(c, "htdemucs_parts.txt")
        manifest.readLines().filter { it.startsWith("part ") }.forEach { ensureAsset(c, it.removePrefix("part ").trim()) }
        return manifest
    }

    private fun ensureAsset(c: Context, asset: String): File {
        val dir = File(c.filesDir, "models").apply { mkdirs() }
        val target = File(dir, asset)
        val expected = try {
            c.assets.openFd(asset).use { it.length }
        } catch (e: FileNotFoundException) {
            throw IllegalStateException("APK 裡沒有分離模型 $asset（用 build_local.sh 建置會自動下載）")
        }
        if (target.isFile && target.length() == expected) return target
        val tmp = File(dir, "$asset.tmp")
        c.assets.open(asset).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
        if (!tmp.renameTo(target)) throw IllegalStateException("無法寫入模型檔")
        return target
    }
}
