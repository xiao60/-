package com.example.photolistxw

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 一张已上传到应用相册的照片或视频 */
data class PhotoItem(
    val name: String,
    val dateMillis: Long,
)

/** 回收站条目 */
data class TrashItem(
    val name: String,
    val originalName: String,
    val deletedAtMillis: Long,
    val sizeBytes: Long,
)

/** 自定义相册 */
data class CustomAlbum(
    val id: String,
    val name: String,
)

/** 批量导入结果 */
data class ImportResult(
    val imported: Int,
    val skippedDuplicates: Int,
    val failed: Int,
)

/** 局域网单文件导入结果 */
data class LanImportResult(
    val name: String? = null,
    val duplicateOf: String? = null,
    val error: String? = null,
)

/** 媒体 EXIF / 基础详情 */
data class MediaInfo(
    val name: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val dateMillis: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val dateTaken: String?,
    val make: String?,
    val model: String?,
    val focalLength: String?,
    val fNumber: String?,
    val iso: String?,
    val exposureTime: String?,
    val sha256: String?,
    val albumId: String?,
    val albumName: String?,
)

/**
 * 本地相册仓库：
 * - 媒体保存在应用私有目录 filesDir/photos 下，支持图片与视频
 * - 软删除回收站位于 filesDir/.trash，默认保留 30 天
 * - 收藏、自定义相册、回收站记录、SHA-256 哈希缓存保存在 SharedPreferences
 * - 解码后的缩略图/大图放进 LruCache，避免网格滚动 / 翻页时反复解码
 */
class PhotoStore(context: Context) {

    private val appContext = context.applicationContext
    private val photosDir = File(appContext.filesDir, "photos").apply { if (!exists()) mkdirs() }
    private val trashDir = File(appContext.filesDir, ".trash").apply { if (!exists()) mkdirs() }
    private val prefs = appContext.getSharedPreferences("photo_store", Context.MODE_PRIVATE)

    private val stateLock = Any()
    private val hashCache = ConcurrentHashMap<String, String>()
    private val durationCache = ConcurrentHashMap<String, Long>()

    private val bitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt(), // 最多占 1/8 堆内存，单位 KB
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    init {
        loadHashCache()
        purgeExpiredTrash()
    }

    // ==================== 校验与类型判断 ====================

    /** 校验文件名合法且不会越出目录（防止 ../ 路径穿越） */
    fun isValidPhotoName(name: String): Boolean = isSafeChildName(photosDir, name)

    fun isValidTrashName(name: String): Boolean = isSafeChildName(trashDir, name)

    private fun isSafeChildName(baseDir: File, name: String): Boolean {
        if ((name.isEmpty() || name == "." || name == "..") ||
            name.contains('/') || name.contains('\\') || name.contains('\u0000')
        ) {
            return false
        }
        return try {
            val base = baseDir.canonicalFile
            val target = File(base, name).canonicalFile
            target.parentFile == base
        } catch (_: Exception) {
            false
        }
    }

    fun isVideo(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in VIDEO_EXTENSIONS
    }

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            else -> "application/octet-stream"
        }
    }

    // ==================== 列表与文件属性 ====================

    /** 按上传时间倒序返回所有媒体文件 */
    fun listPhotos(): List<PhotoItem> =
        photosDir.listFiles { f -> f.isFile && !f.name.startsWith(".") }
            ?.asSequence()
            ?.map { PhotoItem(it.name, it.lastModified()) }
            ?.sortedByDescending { it.dateMillis }
            ?.toList()
            ?: emptyList()

    fun photoDate(name: String): Long =
        if (isValidPhotoName(name)) File(photosDir, name).lastModified() else 0L

    fun photoSize(name: String): Long {
        if (!isValidPhotoName(name)) return 0L
        val f = File(photosDir, name)
        return if (f.isFile) f.length() else 0L
    }

    fun photoFile(name: String): File = File(photosDir, name)

    /** 获取视频时长（毫秒），结果按文件时间戳缓存避免网格反复解码 */
    fun videoDurationMs(name: String): Long {
        if (!isVideo(name) || !isValidPhotoName(name)) return 0L
        val file = File(photosDir, name)
        if (!file.isFile) return 0L
        val key = fileStamp(file)
        durationCache[key]?.let { return it }
        val retriever = MediaMetadataRetriever()
        val duration = try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
        durationCache[key] = duration
        return duration
    }

    // ==================== 导入与 SHA-256 去重 ====================

    /** 把系统相册选择结果（Uri，支持图片与视频）复制进应用相册 */
    fun importPhotos(
        uris: List<Uri>,
        albumId: String? = null,
        skipDuplicates: Boolean = true,
    ): ImportResult {
        var imported = 0
        var skipped = 0
        var failed = 0
        val existingHashes = if (skipDuplicates) buildHashIndex().toMutableMap() else mutableMapOf()
        val stampBase = System.currentTimeMillis()
        val validAlbum = albumId?.takeIf { id -> listAlbums().any { it.id == id } }

        uris.forEachIndexed { index, uri ->
            val temp = newTempFile()
            try {
                val input = appContext.contentResolver.openInputStream(uri) ?: run {
                    failed++
                    return@forEachIndexed
                }
                input.use { ins ->
                    FileOutputStream(temp).use { out -> ins.copyTo(out) }
                }
                if (temp.length() <= 0L) {
                    failed++
                    return@forEachIndexed
                }
                val hash = computeSha256(temp)
                if (skipDuplicates && hash != null && existingHashes.containsKey(hash)) {
                    skipped++
                    return@forEachIndexed
                }
                val mime = appContext.contentResolver.getType(uri)
                val ext = extensionOf(mime, temp)
                if (ext == null) {
                    failed++
                    return@forEachIndexed
                }
                val target = allocateUniqueFile("${stampBase}_$index", ext)
                if (!moveOrCopy(temp, target) || target.length() <= 0L) {
                    target.delete()
                    failed++
                    return@forEachIndexed
                }
                if (hash != null) {
                    recordHash(target, hash)
                    existingHashes[hash] = target.name
                }
                if (validAlbum != null) {
                    setPhotosAlbum(listOf(target.name), validAlbum)
                }
                imported++
            } catch (_: Exception) {
                failed++
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
        return ImportResult(imported, skipped, failed)
    }

    /** 创建一个临时文件（局域网上传时先把内容写到这里） */
    fun newTempFile(): File = File.createTempFile("lan_upload_", ".tmp", appContext.cacheDir)

    /**
     * 把局域网上传的临时文件校验并导入相册。
     * 支持图片与常见视频格式，可选 SHA-256 去重和目标自定义相册。
     */
    fun importTempFile(
        temp: File,
        originalName: String? = null,
        albumId: String? = null,
        skipDuplicates: Boolean = true,
    ): LanImportResult {
        try {
            if (!temp.isFile || temp.length() <= 0L) {
                return LanImportResult(error = "没有收到文件内容")
            }
            val origExt = originalName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
            val ext = detectMediaExtension(temp, origExt)
                ?: return LanImportResult(error = "不支持的图片或视频格式")

            val hash = computeSha256(temp)
            if (skipDuplicates && hash != null) {
                val dupName = findExistingByHash(hash)
                if (dupName != null) {
                    return LanImportResult(duplicateOf = dupName)
                }
            }

            val target = allocateUniqueFile("${System.currentTimeMillis()}_lan", ext)
            if (!moveOrCopy(temp, target) || target.length() <= 0L) {
                target.delete()
                return LanImportResult(error = "保存文件失败")
            }
            if (hash != null) recordHash(target, hash)
            val validAlbum = albumId?.takeIf { id -> listAlbums().any { it.id == id } }
            if (validAlbum != null) setPhotosAlbum(listOf(target.name), validAlbum)
            return LanImportResult(name = target.name)
        } catch (_: Exception) {
            return LanImportResult(error = "保存失败")
        }
    }

    /**
     * 在线编辑后覆盖保存原图：先校验临时文件能正常解码成图片，再原子替换并刷新缓存与 SHA-256。
     */
    fun replacePhotoFromTemp(name: String, temp: File): Boolean {
        if (!isValidPhotoName(name) || isVideo(name)) return false
        if (!temp.isFile || temp.length() <= 0L) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(temp.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val target = File(photosDir, name)
        if (!target.isFile) return false
        return try {
            temp.inputStream().use { ins -> FileOutputStream(target).use { out -> ins.copyTo(out) } }
            evict(name)
            computeSha256(target)?.let { recordHash(target, it) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 找出所有内容完全相同的重复媒体组（按时间从旧到新，每组第 1 个为建议保留项） */
    fun findDuplicates(): List<List<PhotoItem>> {
        val byHash = HashMap<String, MutableList<PhotoItem>>()
        listPhotos().forEach { item ->
            val file = File(photosDir, item.name)
            val h = getOrComputeHash(file) ?: return@forEach
            byHash.getOrPut(h) { mutableListOf() }.add(item)
        }
        return byHash.values
            .filter { it.size > 1 }
            .map { list -> list.sortedBy { it.dateMillis } }
    }

    /** 一键清理重复文件（每组保留最早上传的 1 个，其余移入回收站），返回清理数量 */
    fun removeDuplicates(): Int {
        val extra = findDuplicates().flatMap { group -> group.drop(1).map { it.name } }
        return if (extra.isEmpty()) 0 else trashPhotos(extra)
    }

    private fun extensionOf(mime: String?, file: File): String? {
        val lower = mime?.lowercase(Locale.ROOT)
        val fromMime = when {
            lower == null -> null
            lower.contains("png") -> "png"
            lower.contains("gif") -> "gif"
            lower.contains("webp") -> "webp"
            lower.contains("bmp") -> "bmp"
            lower.contains("heic") || lower.contains("heif") -> "heic"
            lower.contains("jpeg") || lower.contains("jpg") -> "jpg"
            lower == "video/mp4" -> "mp4"
            lower == "video/quicktime" -> "mov"
            lower == "video/x-matroska" -> "mkv"
            lower == "video/webm" -> "webm"
            lower == "video/3gpp" -> "3gp"
            lower.startsWith("video/") -> "mp4"
            else -> null
        }
        return detectMediaExtension(file, fromMime) ?: fromMime
    }

    private fun detectMediaExtension(file: File, hintExt: String?): String? {
        // 先尝试按图片解码
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            return when (bounds.outMimeType?.lowercase(Locale.ROOT)) {
                "image/png" -> "png"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/bmp" -> "bmp"
                "image/heic", "image/heif" -> "heic"
                else -> "jpg"
            }
        }
        // 不是图片，尝试按视频检测
        if (hintExt != null && hintExt in VIDEO_EXTENSIONS) {
            if (isValidVideoFile(file)) return hintExt
        }
        if (isValidVideoFile(file)) return "mp4"
        return null
    }

    private fun isValidVideoFile(file: File): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            hasVideo == "yes" || w > 0
        } catch (_: Exception) {
            false
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun allocateUniqueFile(base: String, ext: String): File {
        var target = File(photosDir, "$base.$ext")
        var seq = 1
        while (target.exists()) {
            target = File(photosDir, "${base}_$seq.$ext")
            seq++
        }
        return target
    }

    private fun moveOrCopy(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        return try {
            src.inputStream().use { ins -> FileOutputStream(dst).use { out -> ins.copyTo(out) } }
            true
        } catch (_: Exception) {
            false
        }
    }

    // ==================== 回收站（软删除，默认保留 30 天） ====================

    /** 移入回收站（软删除），返回实际移动的文件数；保留收藏与所属相册元数据以便恢复 */
    fun trashPhotos(names: Collection<String>): Int {
        val valid = names.filter { isValidPhotoName(it) }.distinct()
        if (valid.isEmpty()) return 0
        var moved = 0
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val meta = loadTrashMetaLocked()
            val favs = loadFavoritesLocked().toMutableSet()
            var favChanged = false
            val map = loadPhotoAlbumMapLocked()
            var mapChanged = false

            valid.forEach { name ->
                val src = File(photosDir, name)
                if (!src.isFile) return@forEach
                val trashName = "${now}_${UUID.randomUUID().toString().take(8)}_$name"
                val dst = File(trashDir, trashName)
                if (moveOrCopy(src, dst)) {
                    if (src.exists()) src.delete()
                    evict(name)
                    meta.put(
                        trashName,
                        JSONObject()
                            .put("orig", name)
                            .put("deletedAt", now)
                            .put("fav", name in favs)
                            .put("albumId", map.optString(name, ""))
                    )
                    if (favs.remove(name)) favChanged = true
                    if (map.has(name)) {
                        map.remove(name)
                        mapChanged = true
                    }
                    moved++
                }
            }
            saveTrashMetaLocked(meta)
            if (favChanged) prefs.edit().putStringSet(KEY_FAVORITES, favs).apply()
            if (mapChanged) prefs.edit().putString(KEY_PHOTO_ALBUMS, map.toString()).apply()
        }
        return moved
    }

    /** 列出回收站条目（按删除时间倒序） */
    fun listTrash(): List<TrashItem> = synchronized(stateLock) {
        val meta = loadTrashMetaLocked()
        val files = trashDir.listFiles { f -> f.isFile && !f.name.startsWith(".") } ?: return@synchronized emptyList()
        files.map { f ->
            val obj = meta.optJSONObject(f.name)
            val orig = obj?.optString("orig")?.takeIf { it.isNotEmpty() } ?: f.name
            val deletedAt = obj?.optLong("deletedAt") ?: f.lastModified()
            TrashItem(
                name = f.name,
                originalName = orig,
                deletedAtMillis = deletedAt,
                sizeBytes = f.length(),
            )
        }.sortedByDescending { it.deletedAtMillis }
    }

    /** 从回收站恢复到相册（若同名冲突自动加后缀），返回恢复成功数 */
    fun restoreFromTrash(trashNames: Collection<String>): Int {
        val valid = trashNames.filter { isValidTrashName(it) }.distinct()
        if (valid.isEmpty()) return 0
        var restored = 0
        synchronized(stateLock) {
            val meta = loadTrashMetaLocked()
            val favs = loadFavoritesLocked().toMutableSet()
            var favChanged = false
            val albumMap = loadPhotoAlbumMapLocked()
            var albumChanged = false
            val validAlbumIds = loadAlbumsLocked().map { it.id }.toSet()

            valid.forEach { tName ->
                val src = File(trashDir, tName)
                if (!src.isFile) {
                    meta.remove(tName)
                    return@forEach
                }
                val obj = meta.optJSONObject(tName)
                val orig = obj?.optString("orig")?.takeIf { isValidPhotoName(it) } ?: tName
                val base = orig.substringBeforeLast('.', orig)
                val ext = orig.substringAfterLast('.', "")
                val dst = if (ext.isEmpty()) {
                    var f = File(photosDir, orig)
                    var i = 1
                    while (f.exists()) f = File(photosDir, "${base}_$i").also { i++ }
                    f
                } else {
                    allocateUniqueFile(base, ext)
                }
                if (moveOrCopy(src, dst)) {
                    if (src.exists()) src.delete()
                    if (obj?.optBoolean("fav", false) == true) {
                        favs.add(dst.name)
                        favChanged = true
                    }
                    val alb = obj?.optString("albumId", "") ?: ""
                    if (alb.isNotEmpty() && alb in validAlbumIds) {
                        albumMap.put(dst.name, alb)
                        albumChanged = true
                    }
                    meta.remove(tName)
                    restored++
                }
            }
            saveTrashMetaLocked(meta)
            if (favChanged) prefs.edit().putStringSet(KEY_FAVORITES, favs).apply()
            if (albumChanged) prefs.edit().putString(KEY_PHOTO_ALBUMS, albumMap.toString()).apply()
        }
        return restored
    }

    /** 从回收站彻底删除指定条目 */
    fun deleteTrashPermanently(trashNames: Collection<String>): Int {
        val valid = trashNames.filter { isValidTrashName(it) }.distinct()
        if (valid.isEmpty()) return 0
        var deleted = 0
        synchronized(stateLock) {
            val meta = loadTrashMetaLocked()
            valid.forEach { tName ->
                val f = File(trashDir, tName)
                if (f.isFile && f.delete()) deleted++
                meta.remove(tName)
            }
            saveTrashMetaLocked(meta)
        }
        return deleted
    }

    /** 清空回收站 */
    fun emptyTrash(): Int = deleteTrashPermanently(listTrash().map { it.name })

    /** 自动清理超过 maxAgeDays 天的回收站文件 */
    fun purgeExpiredTrash(maxAgeDays: Int = TRASH_RETENTION_DAYS) {
        val cutoff = System.currentTimeMillis() - maxAgeDays * 24L * 60 * 60 * 1000
        val expired = listTrash().filter { it.deletedAtMillis < cutoff }.map { it.name }
        if (expired.isNotEmpty()) deleteTrashPermanently(expired)
    }

    // ==================== 重命名 ====================

    /** 重命名媒体（自动保留原扩展名），成功返回新文件名，失败/冲突返回 null */
    fun renamePhoto(oldName: String, newBaseName: String): String? {
        if (!isValidPhotoName(oldName)) return null
        val src = File(photosDir, oldName)
        if (!src.isFile) return null

        val cleaned = sanitizeFileBase(newBaseName)
        if (cleaned.isEmpty()) return null

        val ext = oldName.substringAfterLast('.', "")
        val newName = if (ext.isEmpty()) cleaned else "$cleaned.$ext"
        if (newName == oldName) return oldName
        if (!isValidPhotoName(newName)) return null

        val dst = File(photosDir, newName)
        if (dst.exists()) return null

        if (!src.renameTo(dst)) return null
        evict(oldName)

        synchronized(stateLock) {
            val favs = loadFavoritesLocked().toMutableSet()
            if (favs.remove(oldName)) {
                favs.add(newName)
                prefs.edit().putStringSet(KEY_FAVORITES, favs).apply()
            }
            val map = loadPhotoAlbumMapLocked()
            if (map.has(oldName)) {
                val alb = map.optString(oldName)
                map.remove(oldName)
                if (alb.isNotEmpty()) map.put(newName, alb)
                prefs.edit().putString(KEY_PHOTO_ALBUMS, map.toString()).apply()
            }
            val oldHash = hashCache.remove(fileStamp(oldName, dst.length(), dst.lastModified()))
            if (oldHash != null) {
                hashCache[fileStamp(dst)] = oldHash
                persistHashCacheLocked()
            }
        }
        return newName
    }

    private fun sanitizeFileBase(raw: String): String {
        val noExt = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\u0000]"), "_")
        return noExt.trim('.').trim().take(80)
    }

    // ==================== 自定义相册 ====================

    fun listAlbums(): List<CustomAlbum> = synchronized(stateLock) { loadAlbumsLocked() }

    fun createAlbum(name: String): CustomAlbum? {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) return null
        synchronized(stateLock) {
            val list = loadAlbumsLocked().toMutableList()
            if (list.any { it.name.equals(clean, ignoreCase = true) }) return null
            val album = CustomAlbum("alb_${UUID.randomUUID().toString().take(8)}", clean)
            list.add(album)
            saveAlbumsLocked(list)
            return album
        }
    }

    fun renameAlbum(albumId: String, newName: String): Boolean {
        val clean = newName.trim().take(40)
        if (clean.isEmpty()) return false
        synchronized(stateLock) {
            val list = loadAlbumsLocked().toMutableList()
            val idx = list.indexOfFirst { it.id == albumId }
            if (idx < 0) return false
            if (list.any { it.id != albumId && it.name.equals(clean, ignoreCase = true) }) return false
            list[idx] = list[idx].copy(name = clean)
            saveAlbumsLocked(list)
            return true
        }
    }

    /** 删除自定义相册（不会删除相册内的照片，只是解除归属） */
    fun deleteAlbum(albumId: String): Boolean = synchronized(stateLock) {
        val list = loadAlbumsLocked().toMutableList()
        if (!list.removeAll { it.id == albumId }) return@synchronized false
        saveAlbumsLocked(list)
        val map = loadPhotoAlbumMapLocked()
        val keysToRemove = mutableListOf<String>()
        val it = map.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (map.optString(k) == albumId) keysToRemove.add(k)
        }
        if (keysToRemove.isNotEmpty()) {
            keysToRemove.forEach { map.remove(it) }
            prefs.edit().putString(KEY_PHOTO_ALBUMS, map.toString()).apply()
        }
        true
    }

    fun loadPhotoAlbumMap(): Map<String, String> = synchronized(stateLock) {
        val obj = loadPhotoAlbumMapLocked()
        val res = HashMap<String, String>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val v = obj.optString(k)
            if (v.isNotEmpty()) res[k] = v
        }
        res
    }

    fun getPhotoAlbum(name: String): String? = synchronized(stateLock) {
        loadPhotoAlbumMapLocked().optString(name).takeIf { it.isNotEmpty() }
    }

    /** 把若干照片移入指定相册；albumId 为 null/空字符串 表示移出自定义相册 */
    fun setPhotosAlbum(names: Collection<String>, albumId: String?) = synchronized(stateLock) {
        val targetId = albumId?.trim()?.takeIf { it.isNotEmpty() }
        if (targetId != null && loadAlbumsLocked().none { it.id == targetId }) return@synchronized
        val map = loadPhotoAlbumMapLocked()
        names.filter { isValidPhotoName(it) }.forEach { name ->
            if (targetId == null) map.remove(name) else map.put(name, targetId)
        }
        prefs.edit().putString(KEY_PHOTO_ALBUMS, map.toString()).apply()
    }

    // ==================== EXIF / 媒体信息 ====================

    fun getMediaInfo(name: String): MediaInfo? {
        if (!isValidPhotoName(name)) return null
        val file = File(photosDir, name)
        if (!file.isFile) return null
        val video = isVideo(name)
        var width = 0
        var height = 0
        var duration = 0L
        var dateTaken: String? = null
        var make: String? = null
        var model: String? = null
        var focalLength: String? = null
        var fNumber: String? = null
        var iso: String? = null
        var exposureTime: String? = null

        if (video) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                dateTaken = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            } catch (_: Exception) {
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            width = bounds.outWidth
            height = bounds.outHeight
            try {
                val exif = ExifInterface(file.absolutePath)
                dateTaken = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                make = exif.getAttribute(ExifInterface.TAG_MAKE)
                model = exif.getAttribute(ExifInterface.TAG_MODEL)
                focalLength = exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)
                fNumber = exif.getAttribute(ExifInterface.TAG_F_NUMBER)
                iso = exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
                exposureTime = exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)
            } catch (_: Exception) {
            }
        }

        val albId = getPhotoAlbum(name)
        val albName = albId?.let { id -> listAlbums().firstOrNull { it.id == id }?.name }
        return MediaInfo(
            name = name,
            isVideo = video,
            sizeBytes = file.length(),
            dateMillis = file.lastModified(),
            width = width,
            height = height,
            durationMs = duration,
            dateTaken = dateTaken,
            make = make,
            model = model,
            focalLength = focalLength,
            fNumber = fNumber,
            iso = iso,
            exposureTime = exposureTime,
            sha256 = getOrComputeHash(file),
            albumId = albId,
            albumName = albName,
        )
    }

    // ==================== 导出到系统相册 ====================

    /** 保存原图/视频到系统相册（Pictures/Photo-ListXW 或 Movies/Photo-ListXW），无需存储权限 */
    fun exportToGallery(name: String): Boolean {
        if (!isValidPhotoName(name)) return false
        val src = File(photosDir, name)
        if (!src.isFile) return false
        val video = isVideo(name)
        val collection = if (video) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relPath = if (video) "${Environment.DIRECTORY_MOVIES}/Photo-ListXW" else "${Environment.DIRECTORY_PICTURES}/Photo-ListXW"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = appContext.contentResolver
        val uri = resolver.insert(collection, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { ins -> ins.copyTo(out, 32 * 1024) }
            } ?: run {
                resolver.delete(uri, null, null)
                return false
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (_: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            false
        }
    }

    // ==================== 位图解码与缓存 ====================

    fun getCached(name: String, reqSize: Int): Bitmap? = bitmapCache[cacheKey(name, reqSize)]

    /** 解码图片缩略图/大图，或提取视频首帧缩略图 */
    fun loadBitmap(name: String, reqSize: Int): Bitmap? {
        if (!isValidPhotoName(name)) return null
        bitmapCache.get(cacheKey(name, reqSize))?.let { return it }
        val file = File(photosDir, name)
        if (!file.isFile) return null
        val bitmap = if (isVideo(name)) {
            decodeVideoFrame(file, reqSize)
        } else {
            decodeImageBitmap(file, reqSize)
        } ?: return null
        bitmapCache.put(cacheKey(name, reqSize), bitmap)
        return bitmap
    }

    private fun decodeImageBitmap(file: File, reqSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            while ((bounds.outWidth / sample > reqSize) || (bounds.outHeight / sample > reqSize)) {
                sample *= 2
            }
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun decodeVideoFrame(file: File, reqSize: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                reqSize,
                reqSize
            ) ?: retriever.frameAtTime
        } catch (_: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun evict(name: String) {
        bitmapCache.snapshot().keys
            .filter { it.startsWith("$name@") }
            .forEach { bitmapCache.remove(it) }
    }

    private fun cacheKey(name: String, reqSize: Int) = "$name@$reqSize"

    // ==================== 收藏 ====================

    fun loadFavorites(): Set<String> = synchronized(stateLock) { loadFavoritesLocked() }

    fun toggleFavorite(name: String): Set<String> = synchronized(stateLock) {
        val updated = loadFavoritesLocked().toMutableSet()
        if (!updated.add(name)) updated.remove(name)
        prefs.edit().putStringSet(KEY_FAVORITES, updated).apply()
        updated.toSet()
    }

    private fun loadFavoritesLocked(): Set<String> =
        prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()

    // ==================== 内部哈希与持久化 ====================

    private fun fileStamp(file: File): String = fileStamp(file.name, file.length(), file.lastModified())

    private fun fileStamp(name: String, size: Long, mtime: Long): String = "$name|$size|$mtime"

    private fun getOrComputeHash(file: File): String? {
        if (!file.isFile) return null
        val key = fileStamp(file)
        hashCache[key]?.let { return it }
        val hash = computeSha256(file) ?: return null
        recordHash(file, hash)
        return hash
    }

    private fun recordHash(file: File, hash: String) {
        hashCache[fileStamp(file)] = hash
        synchronized(stateLock) { persistHashCacheLocked() }
    }

    private fun buildHashIndex(): Map<String, String> {
        val map = HashMap<String, String>()
        listPhotos().forEach { item ->
            val file = File(photosDir, item.name)
            val h = getOrComputeHash(file) ?: return@forEach
            map.putIfAbsent(h, item.name)
        }
        return map
    }

    private fun findExistingByHash(hash: String): String? {
        listPhotos().forEach { item ->
            val file = File(photosDir, item.name)
            if (getOrComputeHash(file) == hash) return item.name
        }
        return null
    }

    private fun computeSha256(file: File): String? = try {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        null
    }

    private fun loadHashCache() {
        val raw = prefs.getString(KEY_HASHES, null) ?: return
        try {
            val obj = JSONObject(raw)
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optString(k)
                if (v.isNotEmpty()) hashCache[k] = v
            }
        } catch (_: Exception) {
        }
    }

    private fun persistHashCacheLocked() {
        val obj = JSONObject()
        hashCache.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_HASHES, obj.toString()).apply()
    }

    private fun loadTrashMetaLocked(): JSONObject {
        val raw = prefs.getString(KEY_TRASH_META, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun saveTrashMetaLocked(meta: JSONObject) {
        prefs.edit().putString(KEY_TRASH_META, meta.toString()).apply()
    }

    private fun loadAlbumsLocked(): List<CustomAlbum> {
        val raw = prefs.getString(KEY_ALBUMS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                CustomAlbum(obj.getString("id"), obj.getString("name"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveAlbumsLocked(albums: List<CustomAlbum>) {
        val arr = JSONArray()
        albums.forEach { a ->
            arr.put(JSONObject().put("id", a.id).put("name", a.name))
        }
        prefs.edit().putString(KEY_ALBUMS, arr.toString()).apply()
    }

    private fun loadPhotoAlbumMapLocked(): JSONObject {
        val raw = prefs.getString(KEY_PHOTO_ALBUMS, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    companion object {
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_HASHES = "sha256_cache"
        private const val KEY_TRASH_META = "trash_meta"
        private const val KEY_ALBUMS = "custom_albums"
        private const val KEY_PHOTO_ALBUMS = "photo_album_map"
        const val TRASH_RETENTION_DAYS = 30
        val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "mkv", "webm", "3gp")
    }
}
