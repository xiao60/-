package com.example.photolistxw

import android.content.Context
import java.io.File
import java.util.UUID

/** 局域网共享的纯文本文件/笔记（支持手机与电脑网页双端在线编辑） */
data class SharedFileItem(
    val name: String,
    val dateMillis: Long,
    val sizeBytes: Long,
)

/** 手机 ↔ 电脑 双向实时消息 / 剪贴板条目 */
data class LanChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: String, // "phone" 或 "pc"
    val text: String,
    val timestampMillis: Long = System.currentTimeMillis(),
)

/**
 * 手机本地共享文本文件仓库（filesDir/shared_files）：
 * 电脑端可通过局域网网页新建、在线编辑保存、下载和删除，手机端亦可直接编辑，双方实时同步。
 */
class SharedFileStore(context: Context) {

    private val dir = File(context.applicationContext.filesDir, "shared_files").apply {
        if (!exists()) mkdirs()
        // 首次使用生成一个示例欢迎文件，方便用户直接体验在线编辑
        if (listFiles().isNullOrEmpty()) {
            try {
                File(this, "欢迎使用.txt").writeText(
                    "这是保存在手机 Photo-ListXW 应用内的共享文本文件。\n" +
                        "你可以在电脑浏览器「文件/笔记」中直接编辑并保存，手机端会实时同步。\n" +
                        "支持 .txt / .md / .json / .csv / .log / .xml / .ini 等纯文本格式。\n",
                    Charsets.UTF_8,
                )
            } catch (_: Exception) {
            }
        }
    }

    /** 校验文件名合法且不会越出共享目录（防止 ../ 路径穿越） */
    fun isValidName(name: String): Boolean {
        if ((name.isEmpty() || name == "." || name == "..") || name.length > 100) return false
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return false
        return try {
            val base = dir.canonicalFile
            val target = File(base, name).canonicalFile
            target.parentFile == base
        } catch (_: Exception) {
            false
        }
    }

    /** 按最后修改时间倒序返回所有共享文本文件 */
    fun listFiles(): List<SharedFileItem> =
        dir.listFiles { f -> f.isFile && !f.name.startsWith(".") }
            ?.asSequence()
            ?.map { SharedFileItem(it.name, it.lastModified(), it.length()) }
            ?.sortedByDescending(SharedFileItem::dateMillis)
            ?.toList()
            ?: emptyList()

    fun readText(name: String): String? {
        if (!isValidName(name)) return null
        val file = File(dir, name)
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
        return try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun writeText(rawName: String, content: String): String? {
        val cleanName = sanitizeName(rawName)
        if (!isValidName(cleanName)) return null
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) return null
        return try {
            val file = File(dir, cleanName)
            file.writeBytes(bytes)
            cleanName
        } catch (_: Exception) {
            null
        }
    }

    fun delete(name: String): Boolean {
        if (!isValidName(name)) return false
        val file = File(dir, name)
        return file.isFile && file.delete()
    }

    fun getFile(name: String): File? {
        if (!isValidName(name)) return null
        val file = File(dir, name)
        return if (file.isFile) file else null
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\u0000]"), "_").trim('.').trim()
        if (cleaned.isEmpty()) return ""
        return if (cleaned.contains('.')) cleaned else "$cleaned.txt"
    }

    companion object {
        const val MAX_FILE_BYTES = 2 * 1024 * 1024 // 单文本文件上限 2MB
    }
}
