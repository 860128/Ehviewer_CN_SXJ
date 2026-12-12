package com.hippo.ehviewer.translate

import android.content.Context
import com.hippo.ehviewer.AppConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/**
 * 漫画翻译结果本地持久化缓存（存储在 EhViewer/translated/<galleryKey>/ 下，支持离线阅读与原文/译文切换）。
 */
class MangaTranslationStore(private val rootDir: File) {

    constructor(context: Context) : this(resolveDefaultRootDir(context))

    fun getGalleryDir(galleryKey: String): File {
        val safeKey = sanitizeSegment(galleryKey)
        val dir = File(rootDir, safeKey)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        ensureNoMedia(rootDir)
        ensureNoMedia(dir)
        return dir
    }

    fun getTranslatedFile(galleryKey: String, index: Int): File {
        val dir = File(rootDir, sanitizeSegment(galleryKey))
        return File(dir, pageFilename(index))
    }

    fun hasTranslatedPage(galleryKey: String, index: Int): Boolean {
        if (index < 0) {
            return false
        }
        val file = getTranslatedFile(galleryKey, index)
        return file.isFile && file.length() > 0L
    }

    @Throws(IOException::class)
    fun saveTranslatedPage(galleryKey: String, index: Int, jpegBytes: ByteArray): File {
        require(index >= 0) { "Invalid page index: $index" }
        require(jpegBytes.isNotEmpty()) { "Translated image bytes cannot be empty" }

        val dir = getGalleryDir(galleryKey)
        val target = File(dir, pageFilename(index))
        val tmp = File(dir, "${pageFilename(index)}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(jpegBytes)
            out.flush()
        }
        if (target.exists() && !target.delete()) {
            tmp.delete()
            throw IOException("Failed to replace existing translated file: ${target.absolutePath}")
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Failed to move temp file to ${target.absolutePath}")
        }
        return target
    }

    fun deleteTranslatedPage(galleryKey: String, index: Int): Boolean {
        if (index < 0) {
            return false
        }
        val file = getTranslatedFile(galleryKey, index)
        return !file.exists() || file.delete()
    }

    fun clearGallery(galleryKey: String): Int {
        val dir = File(rootDir, sanitizeSegment(galleryKey))
        if (!dir.exists() || !dir.isDirectory) {
            return 0
        }
        var removed = 0
        val files = dir.listFiles() ?: return 0
        for (file in files) {
            if (file.isFile && file.name.endsWith(".jpg", ignoreCase = true) && file.delete()) {
                removed++
            }
        }
        return removed
    }

    fun countTranslatedPages(galleryKey: String): Int {
        val dir = File(rootDir, sanitizeSegment(galleryKey))
        if (!dir.exists() || !dir.isDirectory) {
            return 0
        }
        val files = dir.listFiles() ?: return 0
        var count = 0
        for (file in files) {
            if (file.isFile && file.name.endsWith(".jpg", ignoreCase = true) && file.length() > 0L) {
                count++
            }
        }
        return count
    }

    private fun ensureNoMedia(dir: File) {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val noMedia = File(dir, ".nomedia")
        if (!noMedia.exists()) {
            try {
                noMedia.createNewFile()
            } catch (_: IOException) {
            }
        }
    }

    companion object {
        private const val DIR_NAME = "translated"

        private fun resolveDefaultRootDir(context: Context): File {
            val externalAppDir = AppConfig.getExternalAppDir()
            val base = externalAppDir ?: context.filesDir
            return File(base, DIR_NAME)
        }

        fun pageFilename(index: Int): String {
            return String.format(Locale.US, "p_%05d.jpg", index + 1)
        }

        @JvmStatic
        fun buildGalleryKey(gid: Long, filename: String?, uri: String?): String {
            if (gid > 0L) {
                return "eh_$gid"
            }
            if (!filename.isNullOrBlank()) {
                return "dir_${sha1Prefix(filename)}"
            }
            if (!uri.isNullOrBlank()) {
                return "uri_${sha1Prefix(uri)}"
            }
            return "unknown"
        }

        private fun sanitizeSegment(segment: String): String {
            return segment.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        }

        private fun sha1Prefix(input: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(16)
            for (i in 0 until minOf(8, digest.size)) {
                sb.append(String.format(Locale.US, "%02x", digest[i]))
            }
            return sb.toString()
        }
    }
}
