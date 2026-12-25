package com.example.photolistxw

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 局域网媒体共享与双向实时互通服务（纯 ServerSocket + SSE，零第三方依赖）：
 * 支持图片/视频浏览、HTTP Range 拖动播放、Canvas 在线修图、共享文本文件在线编辑、
 * 实时消息/剪贴板双向推送、上传去重、回收站、自定义相册、重命名、EXIF、ZIP 下载及 PIN 保护。
 */
class LanServer(
    private val store: PhotoStore,
    private val fileStore: SharedFileStore,
    private val context: Context,
    initialPin: String? = null,
    private val onPhotosChanged: () -> Unit = {},
    private val onFilesChanged: () -> Unit = {},
    private val onChatMessage: (LanChatMessage) -> Unit = {},
    private val onClientsChanged: (Int) -> Unit = {},
    private val getMessages: () -> List<LanChatMessage> = { emptyList() },
) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    private val sseClients = CopyOnWriteArrayList<SseClient>()

    private class SseClient(val socket: Socket, val out: OutputStream) {
        @Synchronized
        fun send(raw: ByteArray): Boolean = try {
            out.write(raw)
            out.flush()
            true
        } catch (_: Exception) {
            false
        }

        fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    @Volatile
    private var pin: String? = initialPin?.trim()?.takeIf { it.isNotEmpty() }

    // 访问口令防暴力尝试：连续输错达到上限后进入冷却期，期间拒绝校验（已登录的 Cookie 会话不受影响）
    private val failedPinAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var pinLockedUntil = 0L

    private fun isPinLocked(): Boolean = System.currentTimeMillis() < pinLockedUntil

    private fun onPinFailed() {
        if (failedPinAttempts.incrementAndGet() >= MAX_PIN_FAILURES) {
            pinLockedUntil = System.currentTimeMillis() + PIN_LOCK_MS
            failedPinAttempts.set(0)
        }
    }

    private fun onPinSuccess() {
        failedPinAttempts.set(0)
        pinLockedUntil = 0L
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var port: Int = 0
        private set

    fun updatePin(newPin: String?) {
        pin = newPin?.trim()?.takeIf { it.isNotEmpty() }
        onPinSuccess()
    }

    /** 启动服务（请在 IO 线程调用），返回实际监听端口；失败返回 -1 */
    @Synchronized
    fun start(): Int {
        if (isRunning) return port
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wifi = findWifiNetwork()
        // 手机开 VPN（如 Clash TUN）时默认网络走隧道，建监听 socket 前临时绑到非 VPN WiFi 以保证局域网回包可达
        var boundToWifi = false
        if ((cm != null) && (wifi != null)) {
            try {
                boundToWifi = cm.bindProcessToNetwork(wifi)
            } catch (_: Exception) {
            }
        }
        val socket = try {
            try {
                ServerSocket(DEFAULT_PORT)
            } catch (_: Exception) {
                ServerSocket(0)
            }
        } catch (_: Exception) {
            return -1
        } finally {
            if (boundToWifi) {
                try {
                    cm?.bindProcessToNetwork(null)
                } catch (_: Exception) {
                }
            }
        }
        serverSocket = socket
        port = socket.localPort
        isRunning = true
        Thread({ acceptLoop(socket) }, "LanPhotoServer").apply { isDaemon = true }.start()
        return port
    }

    /** 找出一个非 VPN 的 WiFi 网络（需要 ACCESS_NETWORK_STATE 权限） */
    private fun findWifiNetwork(): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val candidates = ArrayList<Network>()
        try {
            cm.activeNetwork?.let { candidates.add(it) }
            @Suppress("DEPRECATION")
            candidates.addAll(cm.allNetworks)
        } catch (_: Exception) {
        }
        for (n in candidates) {
            val caps = try {
                cm.getNetworkCapabilities(n)
            } catch (_: Exception) {
                null
            } ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                return n
            }
        }
        return null
    }

    @Synchronized
    fun stop() {
        isRunning = false
        sseClients.forEach { it.close() }
        sseClients.clear()
        try {
            onClientsChanged(0)
        } catch (_: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    /** 向所有已连接的电脑浏览器实时推送 SSE 事件 */
    fun broadcastEvent(event: String, dataJson: String) {
        if (sseClients.isEmpty()) return
        val payload = "event: $event\ndata: $dataJson\n\n".toByteArray(Charsets.UTF_8)
        var removed = false
        sseClients.forEach { c ->
            if (!c.send(payload)) {
                c.close()
                sseClients.remove(c)
                removed = true
            }
        }
        if (removed) {
            try {
                onClientsChanged(sseClients.size)
            } catch (_: Exception) {
            }
        }
    }

    fun broadcastChatMessage(msg: LanChatMessage) {
        val obj = JSONObject()
            .put("id", msg.id)
            .put("sender", msg.sender)
            .put("text", msg.text)
            .put("timestampMillis", msg.timestampMillis)
        broadcastEvent("chat", obj.toString())
    }

    private fun acceptLoop(server: ServerSocket) {
        while (isRunning && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            try {
                findWifiNetwork()?.bindSocket(client)
            } catch (_: Exception) {
            }
            Thread(
                {
                    try {
                        handleClient(client)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    } finally {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                },
                "LanPhotoClient",
            ).apply { isDaemon = true }.start()
        }
    }

    private class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val input: BufferedInputStream,
    )

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 60000
        val input = BufferedInputStream(socket.getInputStream())
        val req = readRequest(input)
        val out = socket.getOutputStream()
        if (req == null) {
            sendText(socket, 400, "Bad Request")
            return
        }
        val method = req.method
        val path = req.path
        val headOnly = method == "HEAD"

        // 登录 / 登出接口不受拦截
        if (method == "POST" && path == "/api/auth") {
            handleAuth(out, req)
            return
        }
        if (method == "POST" && path == "/api/logout") {
            sendJsonObject(
                out,
                200,
                JSONObject().put("ok", true),
                extraHeaders = listOf("Set-Cookie: $AUTH_COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")
            )
            return
        }

        // 访问口令校验：支持 ?pin= 自动种 Cookie（二维码扫码直达）
        val activePin = pin
        if (!activePin.isNullOrEmpty()) {
            val qPin = req.query["pin"]
            if (qPin != null && secureEquals(qPin, activePin)) {
                val cookie = "Set-Cookie: $AUTH_COOKIE=${pinToken(activePin)}; Path=/; Max-Age=86400; HttpOnly; SameSite=Lax"
                if (method == "GET" && (path == "/" || path == "/index.html")) {
                    val redirect = buildString {
                        append("HTTP/1.1 302 Found\r\n")
                        append("Location: /\r\n")
                        append(cookie).append("\r\n")
                        append("Content-Length: 0\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(redirect.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }
            }
            if (!isAuthorized(req, activePin)) {
                if (path == "/" || path == "/index.html") {
                    val html = buildLoginHtml().toByteArray(Charsets.UTF_8)
                    writeHeaders(out, 401, "text/html; charset=utf-8", html.size.toLong(), cacheControl = "no-store")
                    if (!headOnly) out.write(html)
                    out.flush()
                } else {
                    sendJson(out, 401, ok = false, error = "需要访问口令，请先登录")
                }
                return
            }
        }

        when {
            method == "GET" && path == "/api/events" ->
                handleSseStream(socket, out)

            method == "POST" && path == "/upload" ->
                handleUpload(out, req)

            method == "POST" && path == "/api/media/save" ->
                handleMediaSave(out, req)

            method == "POST" && path == "/delete" ->
                handleDelete(out, req)

            method == "DELETE" && path.startsWith("/photo/") ->
                handleDeleteSingle(out, decode(path.removePrefix("/photo/")), req.query["permanent"] == "1")

            method == "POST" && path == "/favorite" ->
                handleToggleFavorite(out, req)

            method == "POST" && path == "/api/rename" ->
                handleRename(out, req)

            (method == "GET" || headOnly) && path == "/api/files" ->
                handleListFiles(out, headOnly)

            (method == "GET" || headOnly) && path == "/api/files/read" ->
                handleReadFile(out, req, headOnly)

            method == "POST" && path == "/api/files/save" ->
                handleSaveFile(out, req)

            method == "POST" && path == "/api/files/delete" ->
                handleDeleteFile(out, req)

            (method == "GET" || headOnly) && path.startsWith("/api/files/download/") ->
                handleDownloadFile(socket, out, decode(path.removePrefix("/api/files/download/")), headOnly)

            (method == "GET" || headOnly) && path == "/api/chat" ->
                handleListChat(out, headOnly)

            method == "POST" && path == "/api/chat" ->
                handlePostChat(out, req)

            method == "POST" && path == "/api/chat/clear" ->
                handleClearChat(out)

            (method == "GET" || headOnly) && path == "/api/photos" ->
                handleListPhotos(out, headOnly)

            (method == "GET" || headOnly) && path == "/api/trash" ->
                handleListTrash(out, headOnly)

            method == "POST" && path == "/api/trash/restore" ->
                handleTrashRestore(out, req)

            method == "POST" && path == "/api/trash/delete" ->
                handleTrashDelete(out, req)

            method == "POST" && path == "/api/trash/empty" ->
                handleTrashEmpty(out)

            (method == "GET" || headOnly) && path == "/api/albums" ->
                handleListAlbums(out, headOnly)

            method == "POST" && path == "/api/albums" ->
                handleCreateAlbum(out, req)

            method == "POST" && path == "/api/albums/rename" ->
                handleRenameAlbum(out, req)

            method == "POST" && path == "/api/albums/delete" ->
                handleDeleteAlbum(out, req)

            method == "POST" && path == "/api/albums/move" ->
                handleMoveToAlbum(out, req)

            (method == "GET" || headOnly) && path.startsWith("/api/info/") ->
                handleMediaInfo(out, decode(path.removePrefix("/api/info/")), headOnly)

            (method == "GET" || headOnly) && path == "/api/duplicates" ->
                handleListDuplicates(out, headOnly)

            method == "POST" && path == "/api/duplicates/clean" ->
                handleCleanDuplicates(out)

            (method == "GET" || headOnly) && path == "/zip" ->
                handleZip(out, req, allPhotos = true, headOnly = headOnly)

            method == "POST" && path == "/zip" ->
                handleZip(out, req, allPhotos = false, headOnly = false)

            (method == "GET" || headOnly) && (path == "/" || path == "/index.html") -> {
                val html = buildIndexHtml(pinEnabled = !activePin.isNullOrEmpty()).toByteArray(Charsets.UTF_8)
                writeHeaders(out, 200, "text/html; charset=utf-8", html.size.toLong(), cacheControl = "no-store")
                if (!headOnly) out.write(html)
                out.flush()
            }

            (method == "GET" || headOnly) && path.startsWith("/thumb/") ->
                serveThumb(socket, out, decode(path.removePrefix("/thumb/")), headOnly)

            (method == "GET" || headOnly) && path.startsWith("/photo/") ->
                serveMedia(socket, out, req, decode(path.removePrefix("/photo/")), headOnly, attachment = false)

            (method == "GET" || headOnly) && path.startsWith("/download/") ->
                serveMedia(socket, out, req, decode(path.removePrefix("/download/")), headOnly, attachment = true)

            else -> sendText(socket, 404, "Not Found")
        }
    }

    // ==================== 鉴权 ====================

    private fun handleAuth(out: OutputStream, req: HttpRequest) {
        val activePin = pin
        if (activePin.isNullOrEmpty()) {
            sendJsonObject(out, 200, JSONObject().put("ok", true))
            return
        }
        if (isPinLocked()) {
            sendJson(out, 429, ok = false, error = "口令连续输错次数过多，请 30 秒后再试")
            return
        }
        val body = readJsonBody(req)
        val inputPin = body?.optString("pin") ?: req.query["pin"] ?: ""
        if (secureEquals(inputPin.trim(), activePin)) {
            onPinSuccess()
            val cookie = "Set-Cookie: $AUTH_COOKIE=${pinToken(activePin)}; Path=/; Max-Age=86400; HttpOnly; SameSite=Lax"
            sendJsonObject(out, 200, JSONObject().put("ok", true), extraHeaders = listOf(cookie))
        } else {
            onPinFailed()
            sendJson(out, 401, ok = false, error = "访问口令错误")
        }
    }

    private fun isAuthorized(req: HttpRequest, activePin: String): Boolean {
        req.query["pin"]?.let {
            if (!isPinLocked() && secureEquals(it, activePin)) {
                onPinSuccess()
                return true
            }
            onPinFailed()
        }
        req.headers["x-auth-token"]?.let {
            if (!isPinLocked() && secureEquals(it, activePin)) {
                onPinSuccess()
                return true
            }
            onPinFailed()
        }
        val expected = pinToken(activePin)
        val cookieHeader = req.headers["cookie"] ?: return false
        return cookieHeader.split(';').any { part ->
            val kv = part.trim().split('=', limit = 2)
            kv.size == 2 && kv[0] == AUTH_COOKIE && secureEquals(kv[1], expected)
        }
    }

    private fun pinToken(rawPin: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("photolistxw:$rawPin".toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun secureEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    // ==================== 请求解析 ====================

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val head = ByteArrayOutputStream()
        val tail = IntArray(4) { -1 }
        while (head.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) break
            head.write(b)
            tail[0] = tail[1]; tail[1] = tail[2]; tail[2] = tail[3]; tail[3] = b
            if (tail[0] == 13 && tail[1] == 10 && tail[2] == 13 && tail[3] == 10) break
        }
        val text = head.toString("UTF-8")
        val lines = text.split("\r\n")
        val parts = lines.firstOrNull()?.split(" ") ?: return null
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
            }
        }
        val rawTarget = parts[1]
        val qIndex = rawTarget.indexOf('?')
        val rawPath = if (qIndex >= 0) rawTarget.substring(0, qIndex) else rawTarget
        val rawQuery = if (qIndex >= 0) rawTarget.substring(qIndex + 1) else ""
        return HttpRequest(
            method = parts[0].uppercase(Locale.ROOT),
            path = rawPath,
            query = parseQuery(rawQuery),
            headers = headers,
            input = input,
        )
    }

    // ==================== 照片与上传 API ====================

    private fun handleListPhotos(out: OutputStream, headOnly: Boolean) {
        val favs = store.loadFavorites()
        val albums = store.listAlbums().associateBy { it.id }
        val photoAlbumMap = store.loadPhotoAlbumMap()
        val arr = JSONArray()
        store.listPhotos().forEach { item ->
            val video = store.isVideo(item.name)
            val albId = photoAlbumMap[item.name]
            arr.put(
                JSONObject()
                    .put("name", item.name)
                    .put("dateMillis", item.dateMillis)
                    .put("size", store.photoSize(item.name))
                    .put("favorite", item.name in favs)
                    .put("isVideo", video)
                    .put("durationMs", if (video) store.videoDurationMs(item.name) else 0L)
                    .put("albumId", albId ?: "")
                    .put("albumName", albId?.let { albums[it]?.name } ?: "")
            )
        }
        val albArr = JSONArray()
        albums.values.forEach { a ->
            albArr.put(JSONObject().put("id", a.id).put("name", a.name))
        }
        val json = JSONObject()
            .put("ok", true)
            .put("photos", arr)
            .put("albums", albArr)
            .put("trashCount", store.listTrash().size)
        sendJsonObject(out, 200, json, headOnly)
    }

    private fun handleUpload(out: OutputStream, req: HttpRequest) {
        val length = req.headers["content-length"]?.toLongOrNull() ?: -1L
        if (length <= 0) {
            sendJson(out, 400, ok = false, error = "没有收到文件内容")
            return
        }
        if (length > MAX_UPLOAD_BYTES) {
            sendJson(out, 413, ok = false, error = "文件太大（单文件上限 500MB）")
            return
        }
        val origName = req.query["name"]
        val albumId = req.query["albumId"]?.takeIf { it.isNotBlank() }
        val skipDup = req.query["dedup"] != "0"

        val temp = store.newTempFile()
        try {
            val received = copyBody(req.input, length, temp)
            if (received != length) {
                sendJson(out, 400, ok = false, error = "上传中断，请重试")
                return
            }
            val result = store.importTempFile(temp, origName, albumId, skipDup)
            if (result.duplicateOf != null) {
                sendJsonObject(
                    out,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("duplicate", true)
                        .put("duplicateOf", result.duplicateOf)
                )
                return
            }
            val name = result.name
            if (name == null) {
                sendJson(out, 415, ok = false, error = result.error ?: "不支持的文件格式")
                return
            }
            notifyChanged()
            sendJsonObject(
                out,
                200,
                JSONObject()
                    .put("ok", true)
                    .put("name", name)
                    .put("dateMillis", store.photoDate(name))
                    .put("size", store.photoSize(name))
                    .put("isVideo", store.isVideo(name))
            )
        } catch (_: Exception) {
            sendJson(out, 500, ok = false, error = "保存失败")
        } finally {
            try {
                if (temp.exists()) temp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleDelete(out: OutputStream, req: HttpRequest) {
        val names = parseNamesFromRequest(req)
        if (names == null) {
            sendJson(out, 400, ok = false, error = "请求参数无效")
            return
        }
        val valid = names.filter { store.isValidPhotoName(it) }.distinct()
        if (valid.isEmpty()) {
            sendJson(out, 400, ok = false, error = "未指定有效媒体")
            return
        }
        val moved = store.trashPhotos(valid)
        if (moved > 0) notifyChanged()
        sendJsonObject(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("deleted", moved)
                .put("trashed", true)
                .put("names", JSONArray(valid))
        )
    }

    private fun handleDeleteSingle(out: OutputStream, name: String, permanent: Boolean) {
        if (!store.isValidPhotoName(name)) {
            sendJson(out, 400, ok = false, error = "文件名无效")
            return
        }
        val count = if (permanent) {
            if (store.trashPhotos(listOf(name)) > 0) {
                val trashMatch = store.listTrash().firstOrNull { it.originalName == name }
                if (trashMatch != null) store.deleteTrashPermanently(listOf(trashMatch.name)) else 0
            } else 0
        } else {
            store.trashPhotos(listOf(name))
        }
        if (count == 0) {
            sendJson(out, 404, ok = false, error = "文件不存在")
            return
        }
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("deleted", count).put("name", name))
    }

    private fun handleToggleFavorite(out: OutputStream, req: HttpRequest) {
        val name = req.query["name"] ?: readJsonBody(req)?.optString("name")?.takeIf { it.isNotEmpty() }
        if (name == null || !store.isValidPhotoName(name)) {
            sendJson(out, 400, ok = false, error = "文件名无效")
            return
        }
        if (!store.photoFile(name).isFile) {
            sendJson(out, 404, ok = false, error = "文件不存在")
            return
        }
        val favs = store.toggleFavorite(name)
        notifyChanged()
        sendJsonObject(
            out,
            200,
            JSONObject().put("ok", true).put("name", name).put("favorite", name in favs)
        )
    }

    private fun handleRename(out: OutputStream, req: HttpRequest) {
        val body = readJsonBody(req)
        val oldName = body?.optString("oldName")?.takeIf { it.isNotEmpty() }
        val newBase = body?.optString("newName")?.takeIf { it.isNotEmpty() }
        if (oldName == null || newBase == null) {
            sendJson(out, 400, ok = false, error = "缺少文件名参数")
            return
        }
        val renamed = store.renamePhoto(oldName, newBase)
        if (renamed == null) {
            sendJson(out, 409, ok = false, error = "重命名失败（可能存在同名文件或名称无效）")
            return
        }
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("oldName", oldName).put("name", renamed))
    }

    // ==================== 回收站 API ====================

    private fun handleListTrash(out: OutputStream, headOnly: Boolean) {
        val arr = JSONArray()
        store.listTrash().forEach { t ->
            arr.put(
                JSONObject()
                    .put("name", t.name)
                    .put("originalName", t.originalName)
                    .put("deletedAtMillis", t.deletedAtMillis)
                    .put("size", t.sizeBytes)
            )
        }
        sendJsonObject(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("items", arr)
                .put("retentionDays", PhotoStore.TRASH_RETENTION_DAYS),
            headOnly
        )
    }

    private fun handleTrashRestore(out: OutputStream, req: HttpRequest) {
        val names = parseNamesFromRequest(req) ?: run {
            sendJson(out, 400, ok = false, error = "请求参数无效")
            return
        }
        val restored = store.restoreFromTrash(names)
        if (restored > 0) notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("restored", restored))
    }

    private fun handleTrashDelete(out: OutputStream, req: HttpRequest) {
        val names = parseNamesFromRequest(req) ?: run {
            sendJson(out, 400, ok = false, error = "请求参数无效")
            return
        }
        val deleted = store.deleteTrashPermanently(names)
        if (deleted > 0) notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("deleted", deleted))
    }

    private fun handleTrashEmpty(out: OutputStream) {
        val deleted = store.emptyTrash()
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("deleted", deleted))
    }

    // ==================== 自定义相册 API ====================

    private fun handleListAlbums(out: OutputStream, headOnly: Boolean) {
        val map = store.loadPhotoAlbumMap()
        val counts = HashMap<String, Int>()
        map.values.forEach { id -> counts[id] = (counts[id] ?: 0) + 1 }
        val arr = JSONArray()
        store.listAlbums().forEach { a ->
            arr.put(JSONObject().put("id", a.id).put("name", a.name).put("count", counts[a.id] ?: 0))
        }
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("albums", arr), headOnly)
    }

    private fun handleCreateAlbum(out: OutputStream, req: HttpRequest) {
        val name = readJsonBody(req)?.optString("name") ?: req.query["name"] ?: ""
        val created = store.createAlbum(name)
        if (created == null) {
            sendJson(out, 400, ok = false, error = "相册名为空或已存在")
            return
        }
        notifyChanged()
        sendJsonObject(
            out,
            200,
            JSONObject().put("ok", true).put("id", created.id).put("name", created.name)
        )
    }

    private fun handleRenameAlbum(out: OutputStream, req: HttpRequest) {
        val body = readJsonBody(req)
        val id = body?.optString("id") ?: ""
        val name = body?.optString("name") ?: ""
        if (!store.renameAlbum(id, name)) {
            sendJson(out, 400, ok = false, error = "重命名失败")
            return
        }
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true))
    }

    private fun handleDeleteAlbum(out: OutputStream, req: HttpRequest) {
        val id = readJsonBody(req)?.optString("id") ?: req.query["id"] ?: ""
        if (!store.deleteAlbum(id)) {
            sendJson(out, 404, ok = false, error = "相册不存在")
            return
        }
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true))
    }

    private fun handleMoveToAlbum(out: OutputStream, req: HttpRequest) {
        val body = readJsonBody(req) ?: run {
            sendJson(out, 400, ok = false, error = "请求参数无效")
            return
        }
        val arr = body.optJSONArray("names") ?: JSONArray()
        val names = List(arr.length()) { arr.optString(it) }.filter(String::isNotEmpty)
        val albumId = body.optString("albumId").takeIf { it.isNotEmpty() }
        store.setPhotosAlbum(names, albumId)
        notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true))
    }

    // ==================== EXIF 与查重 API ====================

    private fun handleMediaInfo(out: OutputStream, name: String, headOnly: Boolean) {
        val info = store.getMediaInfo(name)
        if (info == null) {
            sendJson(out, 404, ok = false, error = "文件不存在")
            return
        }
        val json = JSONObject()
            .put("ok", true)
            .put("name", info.name)
            .put("isVideo", info.isVideo)
            .put("size", info.sizeBytes)
            .put("dateMillis", info.dateMillis)
            .put("width", info.width)
            .put("height", info.height)
            .put("durationMs", info.durationMs)
            .put("dateTaken", info.dateTaken ?: "")
            .put("make", info.make ?: "")
            .put("model", info.model ?: "")
            .put("focalLength", info.focalLength ?: "")
            .put("fNumber", info.fNumber ?: "")
            .put("iso", info.iso ?: "")
            .put("exposureTime", info.exposureTime ?: "")
            .put("sha256", info.sha256 ?: "")
            .put("albumId", info.albumId ?: "")
            .put("albumName", info.albumName ?: "")
        sendJsonObject(out, 200, json, headOnly)
    }

    private fun handleListDuplicates(out: OutputStream, headOnly: Boolean) {
        val groups = store.findDuplicates()
        val arr = JSONArray()
        var extraCount = 0
        groups.forEach { g ->
            extraCount += (g.size - 1)
            val ga = JSONArray()
            g.forEach { item ->
                ga.put(
                    JSONObject()
                        .put("name", item.name)
                        .put("dateMillis", item.dateMillis)
                        .put("size", store.photoSize(item.name))
                )
            }
            arr.put(ga)
        }
        sendJsonObject(
            out,
            200,
            JSONObject().put("ok", true).put("groups", arr).put("extraCount", extraCount),
            headOnly
        )
    }

    private fun handleCleanDuplicates(out: OutputStream) {
        val removed = store.removeDuplicates()
        if (removed > 0) notifyChanged()
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("removed", removed))
    }

    // ==================== ZIP 打包下载 ====================

    private fun handleZip(out: OutputStream, req: HttpRequest, allPhotos: Boolean, headOnly: Boolean) {
        val targets = if (allPhotos) {
            store.listPhotos().map { it.name }
        } else {
            val parsed = parseNamesFromRequest(req)
            if (parsed == null) {
                sendJson(out, 400, ok = false, error = "请求参数无效")
                return
            }
            parsed
        }.filter { store.isValidPhotoName(it) && store.photoFile(it).isFile }.distinct()

        if (targets.isEmpty()) {
            sendJson(out, 404, ok = false, error = "没有可打包的文件")
            return
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val zipName = "photolistxw_media_$stamp.zip"
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/zip\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("Content-Disposition: attachment; filename=\"").append(zipName).append("\"\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
        if (headOnly) return

        val chunked = ChunkedOutputStream(out)
        val zip = ZipOutputStream(chunked).apply { setLevel(Deflater.NO_COMPRESSION) }
        val buf = ByteArray(32 * 1024)
        try {
            targets.forEach { name ->
                val file = store.photoFile(name)
                if (!file.isFile) return@forEach
                zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
                FileInputStream(file).use { ins ->
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        zip.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
            }
            zip.finish()
            zip.flush()
            chunked.finish()
        } catch (_: Exception) {
        }
    }

    // ==================== 媒体响应（含视频 HTTP Range 分片播放） ====================

    private fun serveThumb(socket: Socket, out: OutputStream, name: String, headOnly: Boolean) {
        if (!store.isValidPhotoName(name)) {
            sendText(socket, 404, "Not Found")
            return
        }
        val bitmap = store.loadBitmap(name, THUMB_SIZE)
        if (bitmap == null) {
            sendText(socket, 404, "Not Found")
            return
        }
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val bytes = baos.toByteArray()
        writeHeaders(out, 200, "image/jpeg", bytes.size.toLong(), cacheControl = "max-age=300")
        if (!headOnly) out.write(bytes)
        out.flush()
    }

    private fun serveMedia(
        socket: Socket,
        out: OutputStream,
        req: HttpRequest,
        name: String,
        headOnly: Boolean,
        attachment: Boolean,
    ) {
        if (!store.isValidPhotoName(name)) {
            sendText(socket, 404, "Not Found")
            return
        }
        val file = store.photoFile(name)
        if (!file.isFile) {
            sendText(socket, 404, "Not Found")
            return
        }
        val total = file.length()
        val mime = store.mimeOf(name)
        val rangeHeader = req.headers["range"]

        if (!attachment && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                val start: Long
                val end: Long
                if (startStr.isEmpty() && endStr.isNotEmpty()) {
                    val suffix = endStr.toLongOrNull() ?: 0L
                    start = (total - suffix).coerceAtLeast(0L)
                    end = total - 1
                } else {
                    start = startStr.toLongOrNull() ?: 0L
                    end = (endStr.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
                }
                if (start in 0..end && start < total) {
                    val len = end - start + 1
                    val head = buildString {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: ").append(mime).append("\r\n")
                        append("Content-Length: ").append(len).append("\r\n")
                        append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Cache-Control: max-age=300\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    if (!headOnly) {
                        RandomAccessFile(file, "r").use { raf ->
                            raf.seek(start)
                            val buf = ByteArray(32 * 1024)
                            var rem = len
                            while (rem > 0) {
                                val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                rem -= n
                            }
                        }
                    }
                    out.flush()
                    return
                } else {
                    val head = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }
            }
        }

        val extra = if (!attachment) listOf("Accept-Ranges: bytes") else emptyList()
        writeHeaders(
            out = out,
            code = 200,
            contentType = mime,
            contentLength = total,
            attachmentName = if (attachment) name else null,
            cacheControl = "max-age=300",
            extraHeaders = extra,
        )
        if (!headOnly) {
            FileInputStream(file).use { ins -> ins.copyTo(out, 32 * 1024) }
        }
        out.flush()
    }

    // ==================== 通用工具 ====================

    private fun parseNamesFromRequest(req: HttpRequest): List<String>? {
        req.query["name"]?.takeIf { it.isNotEmpty() }?.let { return listOf(it) }
        req.query["names"]?.takeIf { it.isNotEmpty() }?.let { return it.split(',').filter(String::isNotEmpty) }

        val bytes = readBodyBytes(req) ?: return null
        if (bytes.isEmpty()) return emptyList()
        val body = String(bytes, Charsets.UTF_8).trim()
        val contentType = req.headers["content-type"]?.lowercase(Locale.ROOT) ?: ""

        return if (contentType.contains("application/x-www-form-urlencoded")) {
            val form = parseQuery(body)
            val raw = form["names"] ?: form["name"] ?: return emptyList()
            raw.split(',').map { it.trim() }.filter(String::isNotEmpty)
        } else {
            try {
                val obj = JSONObject(body)
                val arr = obj.optJSONArray("names")
                if (arr != null) {
                    List(arr.length()) { idx -> arr.optString(idx) }.filter(String::isNotEmpty)
                } else {
                    obj.optString("name").takeIf { it.isNotEmpty() }?.let { listOf(it) } ?: emptyList()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun readJsonBody(req: HttpRequest): JSONObject? {
        val bytes = readBodyBytes(req) ?: return null
        if (bytes.isEmpty()) return null
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun readBodyBytes(req: HttpRequest): ByteArray? {
        val length = req.headers["content-length"]?.toLongOrNull() ?: 0L
        if (length <= 0L) return ByteArray(0)
        if (length > MAX_API_BODY_BYTES) return null
        val target = length.toInt()
        val buf = ByteArray(target)
        var offset = 0
        while (offset < target) {
            val n = req.input.read(buf, offset, target - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == target) buf else null
    }

    private fun copyBody(input: InputStream, length: Long, target: File): Long {
        var remaining = length
        var total = 0L
        val buf = ByteArray(64 * 1024)
        FileOutputStream(target).use { out ->
            while (remaining > 0) {
                val want = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
                total += n
            }
        }
        return total
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        raw.split('&').forEach { kv ->
            val i = kv.indexOf('=')
            if (i > 0) map[decode(kv.substring(0, i))] = decode(kv.substring(i + 1))
        }
        return map
    }

    // ==================== SSE 实时推送、在线编辑与双向消息 ====================

    private fun handleSseStream(socket: Socket, out: OutputStream) {
        socket.soTimeout = 0
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache, no-store\r\n")
            append("Connection: keep-alive\r\n")
            append("X-Accel-Buffering: no\r\n\r\n")
        }
        val client = SseClient(socket, out)
        if (!client.send(head.toByteArray(Charsets.ISO_8859_1))) return
        sseClients.add(client)
        try {
            onClientsChanged(sseClients.size)
        } catch (_: Exception) {
        }
        client.send("event: connected\ndata: {\"clients\":${sseClients.size}}\n\n".toByteArray(Charsets.UTF_8))

        val ping = ": ping\n\n".toByteArray(Charsets.UTF_8)
        try {
            while (isRunning && !socket.isClosed) {
                Thread.sleep(15000)
                if (!client.send(ping)) break
            }
        } catch (_: InterruptedException) {
        } finally {
            sseClients.remove(client)
            client.close()
            try {
                onClientsChanged(sseClients.size)
            } catch (_: Exception) {
            }
        }
    }

    /** 电脑端 Canvas 在线编辑图片后保存：支持 mode=overwrite（覆盖原图）或 copy（另存副本） */
    private fun handleMediaSave(out: OutputStream, req: HttpRequest) {
        val length = req.headers["content-length"]?.toLongOrNull() ?: -1L
        if (length !in 1..MAX_UPLOAD_BYTES) {
            sendJson(out, 400, ok = false, error = "文件大小无效")
            return
        }
        val origName = req.query["name"] ?: ""
        val mode = req.query["mode"] ?: "copy"
        val temp = store.newTempFile()
        try {
            if (copyBody(req.input, length, temp) != length) {
                sendJson(out, 400, ok = false, error = "保存中断，请重试")
                return
            }
            if (mode == "overwrite") {
                if (!store.replacePhotoFromTemp(origName, temp)) {
                    sendJson(out, 400, ok = false, error = "覆盖保存失败（仅支持图片）")
                    return
                }
                notifyChanged()
                sendJsonObject(
                    out,
                    200,
                    JSONObject().put("ok", true).put("name", origName).put("mode", "overwrite").put("dateMillis", store.photoDate(origName))
                )
            } else {
                val albId = store.getPhotoAlbum(origName)
                val res = store.importTempFile(temp, origName, albId, skipDuplicates = false)
                val saved = res.name
                if (saved == null) {
                    sendJson(out, 415, ok = false, error = res.error ?: "保存失败")
                    return
                }
                notifyChanged()
                sendJsonObject(
                    out,
                    200,
                    JSONObject().put("ok", true).put("name", saved).put("mode", "copy").put("dateMillis", store.photoDate(saved))
                )
            }
        } catch (_: Exception) {
            sendJson(out, 500, ok = false, error = "保存失败")
        } finally {
            try {
                if (temp.exists()) temp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleListFiles(out: OutputStream, headOnly: Boolean) {
        val arr = JSONArray()
        fileStore.listFiles().forEach { f ->
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("dateMillis", f.dateMillis)
                    .put("size", f.sizeBytes)
            )
        }
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("files", arr), headOnly)
    }

    private fun handleReadFile(out: OutputStream, req: HttpRequest, headOnly: Boolean) {
        val name = req.query["name"] ?: ""
        val content = fileStore.readText(name)
        if (content == null) {
            sendJson(out, 404, ok = false, error = "文件不存在或超过 2MB")
            return
        }
        sendJsonObject(
            out,
            200,
            JSONObject().put("ok", true).put("name", name).put("content", content),
            headOnly
        )
    }

    private fun handleSaveFile(out: OutputStream, req: HttpRequest) {
        val body = readJsonBody(req) ?: run {
            sendJson(out, 400, ok = false, error = "请求参数无效")
            return
        }
        val name = body.optString("name")
        val content = body.optString("content", "")
        val saved = fileStore.writeText(name, content)
        if (saved == null) {
            sendJson(out, 400, ok = false, error = "文件名无效或内容超过 2MB")
            return
        }
        try {
            onFilesChanged()
        } catch (_: Exception) {
        }
        broadcastEvent("files", JSONObject().put("name", saved).toString())
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("name", saved))
    }

    private fun handleDeleteFile(out: OutputStream, req: HttpRequest) {
        val name = readJsonBody(req)?.optString("name") ?: req.query["name"] ?: ""
        if (!fileStore.delete(name)) {
            sendJson(out, 404, ok = false, error = "文件不存在")
            return
        }
        try {
            onFilesChanged()
        } catch (_: Exception) {
        }
        broadcastEvent("files", JSONObject().put("deleted", name).toString())
        sendJsonObject(out, 200, JSONObject().put("ok", true))
    }

    private fun handleDownloadFile(socket: Socket, out: OutputStream, name: String, headOnly: Boolean) {
        val file = fileStore.getFile(name)
        if (file == null) {
            sendText(socket, 404, "Not Found")
            return
        }
        writeHeaders(out, 200, "text/plain; charset=utf-8", file.length(), attachmentName = name, cacheControl = "no-store")
        if (!headOnly) FileInputStream(file).use { it.copyTo(out, 16 * 1024) }
        out.flush()
    }

    private fun handleListChat(out: OutputStream, headOnly: Boolean) {
        val arr = JSONArray()
        getMessages().forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("sender", m.sender)
                    .put("text", m.text)
                    .put("timestampMillis", m.timestampMillis)
            )
        }
        sendJsonObject(out, 200, JSONObject().put("ok", true).put("messages", arr), headOnly)
    }

    private fun handlePostChat(out: OutputStream, req: HttpRequest) {
        val text = readJsonBody(req)?.optString("text")?.trim() ?: ""
        if (text.isEmpty()) {
            sendJson(out, 400, ok = false, error = "消息不能为空")
            return
        }
        val msg = LanChatMessage(sender = "pc", text = text.take(8000))
        try {
            onChatMessage(msg)
        } catch (_: Exception) {
        }
        broadcastChatMessage(msg)
        sendJsonObject(
            out,
            200,
            JSONObject()
                .put("ok", true)
                .put("id", msg.id)
                .put("timestampMillis", msg.timestampMillis)
        )
    }

    private fun handleClearChat(out: OutputStream) {
        LanShareService.clearMessages()
        sendJsonObject(out, 200, JSONObject().put("ok", true))
    }

    private fun notifyChanged() {
        try {
            onPhotosChanged()
        } catch (_: Exception) {
        }
        broadcastEvent("media", "{\"reason\":\"lan\"}")
    }

    private fun sendJson(out: OutputStream, code: Int, ok: Boolean, name: String? = null, error: String? = null) {
        val json = JSONObject().put("ok", ok)
        name?.let { json.put("name", it) }
        error?.let { json.put("error", it) }
        sendJsonObject(out, code, json)
    }

    private fun sendJsonObject(
        out: OutputStream,
        code: Int,
        json: JSONObject,
        headOnly: Boolean = false,
        extraHeaders: List<String> = emptyList(),
    ) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        writeHeaders(out, code, "application/json; charset=utf-8", bytes.size.toLong(), cacheControl = "no-store", extraHeaders = extraHeaders)
        if (!headOnly) out.write(bytes)
        out.flush()
    }

    private fun sendText(socket: Socket, code: Int, text: String) {
        val out = socket.getOutputStream()
        val bytes = text.toByteArray(Charsets.UTF_8)
        writeHeaders(out, code, "text/plain; charset=utf-8", bytes.size.toLong())
        out.write(bytes)
        out.flush()
    }

    private fun writeHeaders(
        out: OutputStream,
        code: Int,
        contentType: String,
        contentLength: Long,
        attachmentName: String? = null,
        cacheControl: String = "max-age=60",
        extraHeaders: List<String> = emptyList(),
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reasonOf(code)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(contentLength).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: ").append(cacheControl).append("\r\n")
            extraHeaders.forEach { append(it).append("\r\n") }
            if (attachmentName != null) {
                val safeAscii = attachmentName.replace("\"", "_").replace("\r", "").replace("\n", "")
                val encoded = URLEncoder.encode(attachmentName, "UTF-8").replace("+", "%20")
                append("Content-Disposition: attachment; filename=\"").append(safeAscii)
                    .append("\"; filename*=UTF-8''").append(encoded).append("\r\n")
            }
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun reasonOf(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        302 -> "Found"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    private fun decode(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (_: Exception) {
        raw
    }

    private class ChunkedOutputStream(private val out: OutputStream) : OutputStream() {
        private val single = ByteArray(1)

        override fun write(b: Int) {
            single[0] = b.toByte()
            write(single, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            val header = (Integer.toHexString(len) + "\r\n").toByteArray(Charsets.ISO_8859_1)
            out.write(header)
            out.write(b, off, len)
            out.write(CRLF)
        }

        fun finish() {
            out.write(END_CHUNK)
            out.flush()
        }

        companion object {
            private val CRLF = "\r\n".toByteArray(Charsets.ISO_8859_1)
            private val END_CHUNK = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        }
    }

    // ==================== 访问口令登录页 ====================

    private fun buildLoginHtml(): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>输入访问口令 · Photo-ListXW 相册</title>
<style>
*{box-sizing:border-box}
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#f4f5f7;font-family:system-ui,-apple-system,"Microsoft YaHei",sans-serif;color:#1c1c1e;padding:20px}
.card{background:#fff;border-radius:16px;padding:28px 24px;width:100%;max-width:340px;box-shadow:0 8px 28px rgba(0,0,0,.08);text-align:center}
h1{margin:0 0 8px;font-size:20px}
p{margin:0 0 18px;font-size:13px;color:#686c75}
input{width:100%;padding:12px 14px;font-size:18px;letter-spacing:4px;text-align:center;border:1px solid #d7dae2;border-radius:10px;outline:none}
input:focus{border-color:#4f63d8}
button{margin-top:14px;width:100%;padding:11px;border:0;border-radius:999px;background:#4f63d8;color:#fff;font-size:15px;cursor:pointer}
.err{margin-top:10px;color:#d93f4c;font-size:13px;min-height:18px}
</style>
</head>
<body>
<div class="card">
  <h1>Photo-ListXW 局域网相册</h1>
  <p>请输入手机端显示的访问口令</p>
  <form id="f">
    <input id="pin" type="password" inputmode="numeric" autocomplete="one-time-code" placeholder="访问口令" autofocus>
    <button type="submit">进入相册</button>
    <div id="err" class="err"></div>
  </form>
</div>
<script>
document.getElementById('f').addEventListener('submit', function(e){
  e.preventDefault();
  var pin = document.getElementById('pin').value.trim();
  var err = document.getElementById('err');
  err.textContent = '';
  fetch('/api/auth', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ pin: pin })
  }).then(function(r){ return r.json(); })
    .then(function(j){
      if (j && j.ok) location.replace('/');
      else err.textContent = (j && j.error) ? j.error : '口令错误';
    })
    .catch(function(){ err.textContent = '连接失败，请重试'; });
});
</script>
</body>
</html>"""

    // ==================== 单页 Web 控制台 ====================

    private fun buildIndexHtml(pinEnabled: Boolean): String {
        val logoutHtml = if (pinEnabled) """<button id="logoutBtn" class="btn" type="button">锁定</button>""" else ""
        return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>相册 · 局域网共享</title>
<style>
:root{--bg:#f4f5f7;--card:#fff;--ink:#1c1c1e;--sub:#686c75;--line:#e3e5ea;--accent:#4f63d8;--danger:#d93f4c}
*{box-sizing:border-box}
body{margin:0;font-family:system-ui,-apple-system,"Microsoft YaHei",sans-serif;background:var(--bg);color:var(--ink);padding-bottom:90px}
.wrap{max-width:1320px;margin:0 auto;padding:0 14px}
header{padding:18px 0 8px;display:flex;flex-wrap:wrap;align-items:flex-end;justify-content:space-between;gap:8px}
h1{margin:0;font-size:24px}
.stats{color:var(--sub);font-size:13px;margin-top:3px}
.btn{border:1px solid var(--line);border-radius:999px;background:var(--card);color:var(--ink);font-size:13px;padding:7px 13px;cursor:pointer;text-decoration:none;display:inline-flex;align-items:center;gap:4px;white-space:nowrap}
.btn:hover{background:#f0f2f7}
.btn.primary{border-color:var(--accent);background:var(--accent);color:#fff}
.btn.primary:hover{opacity:.92;background:var(--accent)}
.btn.danger{border-color:var(--danger);background:var(--danger);color:#fff}
.btn.danger:hover{opacity:.92;background:var(--danger)}
.btn.active{border-color:var(--accent);color:var(--accent);background:#eef1ff}
.btn:disabled{opacity:.45;cursor:not-allowed}
.upload{margin:10px 0 12px}
.drop{border:2px dashed #b9c0d4;border-radius:14px;background:var(--card);padding:14px;text-align:center;transition:background .15s,border-color .15s}
.drop.over{background:#eef1ff;border-color:var(--accent)}
.upload-opts{display:flex;flex-wrap:wrap;gap:10px;justify-content:center;align-items:center;margin-top:10px;font-size:12px;color:var(--sub)}
.upload-opts select{border:1px solid var(--line);border-radius:8px;padding:4px 8px;background:#fff;font-size:12px}
.hint{margin-top:6px;color:var(--sub);font-size:12px}
.bar-wrap{max-width:440px;margin:10px auto 0;height:6px;background:#e7eaf2;border-radius:999px;overflow:hidden;display:none}
.bar{height:100%;width:0;background:var(--accent);transition:width .12s}
.progress{margin-top:6px;font-size:12px;color:#334;min-height:16px}
.toolbar{display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin:8px 0;padding:10px 12px;background:var(--card);border-radius:12px;box-shadow:0 1px 2px rgba(0,0,0,.04)}
.albums-bar{display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin:0 0 12px}
.search{flex:1;min-width:140px;border:1px solid var(--line);border-radius:999px;padding:7px 14px;font-size:13px;outline:none;background:#f8f9fb}
.search:focus{border-color:var(--accent);background:#fff}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(156px,1fr));gap:8px}
.item{position:relative;aspect-ratio:1/1;background:#e5e6ea;border-radius:10px;overflow:hidden;cursor:pointer;user-select:none}
.item img{width:100%;height:100%;object-fit:cover;display:block;transition:transform .18s}
.item:hover img{transform:scale(1.03)}
.item.selected{outline:3px solid var(--accent);outline-offset:-3px}
.badge-fav{position:absolute;left:7px;top:7px;width:24px;height:24px;border-radius:50%;background:rgba(0,0,0,.48);color:#ff5b73;font-size:13px;display:flex;align-items:center;justify-content:center}
.badge-vid{position:absolute;right:7px;top:7px;padding:2px 7px;border-radius:999px;background:rgba(0,0,0,.62);color:#fff;font-size:11px}
.badge-alb{position:absolute;left:7px;bottom:7px;padding:2px 7px;border-radius:999px;background:rgba(0,0,0,.55);color:#fff;font-size:11px;max-width:70%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.check{position:absolute;left:7px;top:7px;width:24px;height:24px;border-radius:50%;border:2px solid #fff;background:rgba(0,0,0,.35);color:#fff;font-size:13px;font-weight:700;display:flex;align-items:center;justify-content:center}
.item.selected .check{background:var(--accent);border-color:var(--accent)}
.actions{position:absolute;left:0;right:0;bottom:0;display:flex;justify-content:space-between;align-items:center;padding:22px 6px 6px;background:linear-gradient(transparent,rgba(0,0,0,.68));opacity:0;transition:opacity .15s}
.item:hover .actions,.item:focus-within .actions{opacity:1}
@media (hover:none){.actions{opacity:1;background:linear-gradient(transparent,rgba(0,0,0,.52))}}
.act{border:0;background:rgba(255,255,255,.22);color:#fff;font-size:12px;width:28px;height:28px;border-radius:50%;cursor:pointer;display:inline-flex;align-items:center;justify-content:center;text-decoration:none}
.act:hover{background:rgba(255,255,255,.38)}
.act.fav-on{color:#ff6b81;background:rgba(0,0,0,.5)}
.act.del:hover{background:var(--danger)}
.trash-list{display:flex;flex-direction:column;gap:8px}
.trash-row{display:flex;align-items:center;justify-content:space-between;gap:12px;background:var(--card);padding:12px 14px;border-radius:10px;flex-wrap:wrap}
.trash-name{font-size:14px;font-weight:500}
.trash-sub{font-size:12px;color:var(--sub);margin-top:2px}
.empty{padding:54px 16px;text-align:center;color:var(--sub);font-size:14px;background:var(--card);border-radius:12px}
.bulk{position:fixed;left:50%;bottom:16px;transform:translateX(-50%);background:#1f2229;color:#fff;padding:10px 14px;border-radius:999px;display:none;align-items:center;gap:8px;box-shadow:0 8px 24px rgba(0,0,0,.28);z-index:40;max-width:95vw;flex-wrap:wrap;justify-content:center}
.bulk.show{display:flex}
.bulk .count{font-size:13px;padding:0 6px}
.bulk .btn{background:rgba(255,255,255,.14);border-color:transparent;color:#fff}
.bulk .btn:hover{background:rgba(255,255,255,.24)}
.bulk .btn.danger{background:var(--danger)}
.bulk select{border:0;border-radius:999px;padding:6px 10px;background:rgba(255,255,255,.18);color:#fff;font-size:12px}
.bulk select option{color:#1c1c1e;background:#fff}
.toast{position:fixed;top:16px;left:50%;transform:translateX(-50%);background:rgba(24,26,32,.92);color:#fff;padding:8px 16px;border-radius:999px;font-size:13px;z-index:120;display:none}
.lb{position:fixed;inset:0;background:rgba(0,0,0,.93);z-index:80;display:none;flex-direction:column}
.lb.show{display:flex}
.lb-top{display:flex;align-items:center;justify-content:space-between;padding:10px 14px;color:#fff;gap:8px;flex-wrap:wrap}
.lb-meta{font-size:13px;color:#d6d8de}
.lb-btns{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
.lb-btns .btn{background:rgba(255,255,255,.14);border-color:transparent;color:#fff;font-size:12px;padding:6px 11px}
.lb-btns .btn:hover{background:rgba(255,255,255,.26)}
.lb-btns .btn.fav-on{background:#e84a5f}
.lb-btns .btn.danger{background:var(--danger)}
.lb-body{flex:1;display:flex;min-height:0;overflow:hidden}
.lb-stage{flex:1;position:relative;display:flex;align-items:center;justify-content:center;overflow:hidden;padding:8px 50px}
.lb-stage img,.lb-stage video{max-width:100%;max-height:100%;object-fit:contain;border-radius:4px}
.lb-info{width:280px;background:#1a1d24;color:#e8eaef;padding:14px;overflow-y:auto;font-size:12px;display:none;border-left:1px solid rgba(255,255,255,.08)}
.lb-info.show{display:block}
.lb-info h3{margin:0 0 10px;font-size:14px}
.info-row{margin-bottom:8px}
.info-k{color:#8f96a3}
.info-v{word-break:break-all;margin-top:2px}
.nav{position:absolute;top:50%;transform:translateY(-50%);width:40px;height:40px;border-radius:50%;border:0;background:rgba(255,255,255,.16);color:#fff;font-size:24px;cursor:pointer;display:flex;align-items:center;justify-content:center}
.nav:hover{background:rgba(255,255,255,.3)}
.nav.prev{left:8px}
.nav.next{right:8px}
.modal-bg{position:fixed;inset:0;background:rgba(0,0,0,.45);z-index:95;display:none;align-items:center;justify-content:center;padding:16px}
.modal-bg.show{display:flex}
.modal{background:#fff;border-radius:14px;padding:18px;width:100%;max-width:520px;max-height:80vh;overflow-y:auto}
.modal h3{margin:0 0 10px}
.dup-group{border:1px solid var(--line);border-radius:10px;padding:8px 10px;margin-bottom:8px;font-size:12px}
.live-pill{display:inline-flex;align-items:center;gap:5px;font-size:12px;padding:3px 9px;border-radius:999px;background:#eef1ff;color:#4f63d8}
.live-pill.on{background:#e7f8ee;color:#157a43}
.live-pill.off{background:#fcebed;color:#b42334}
.editor-layout{display:grid;grid-template-columns:220px 1fr;gap:12px;min-height:360px}
@media (max-width:720px){.editor-layout{grid-template-columns:1fr}}
.file-list{background:var(--card);border-radius:12px;padding:10px;display:flex;flex-direction:column;gap:6px}
.file-item{padding:8px 10px;border-radius:8px;cursor:pointer;font-size:13px;border:1px solid transparent}
.file-item:hover{background:#f2f4f8}
.file-item.active{background:#eef1ff;border-color:var(--accent);color:var(--accent);font-weight:600}
.file-editor{background:var(--card);border-radius:12px;padding:12px;display:flex;flex-direction:column;gap:8px}
.file-editor textarea{width:100%;flex:1;min-height:320px;border:1px solid var(--line);border-radius:8px;padding:10px;font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:13px;line-height:1.5;resize:vertical}
.chat-box{background:var(--card);border-radius:12px;padding:12px;display:flex;flex-direction:column;gap:10px}
.chat-log{min-height:280px;max-height:52vh;overflow-y:auto;display:flex;flex-direction:column;gap:8px;padding:6px;background:#f7f8fb;border-radius:10px}
.msg{max-width:82%;padding:9px 12px;border-radius:12px;font-size:13px;white-space:pre-wrap;word-break:break-word}
.msg.pc{align-self:flex-end;background:var(--accent);color:#fff}
.msg.phone{align-self:flex-start;background:#fff;border:1px solid var(--line);color:var(--ink)}
.msg-meta{font-size:11px;opacity:.7;margin-top:4px;display:flex;gap:8px;align-items:center}
.msg-meta button{border:0;background:transparent;color:inherit;text-decoration:underline;cursor:pointer;font-size:11px;padding:0}
.img-ed{position:fixed;inset:0;background:#101218;z-index:110;display:none;flex-direction:column;color:#fff}
.img-ed.show{display:flex}
.img-ed-stage{flex:1;display:flex;align-items:center;justify-content:center;padding:12px;overflow:auto}
.img-ed-stage canvas{max-width:100%;max-height:100%;background:#1e222b;border-radius:6px}
.img-ed-bar{display:flex;flex-wrap:wrap;gap:8px;padding:10px 14px;background:#191c24;align-items:center;justify-content:center;font-size:12px}
.img-ed-bar input[type=range]{width:90px}
.img-ed-bar .btn{background:rgba(255,255,255,.14);border-color:transparent;color:#fff;font-size:12px;padding:6px 11px}
.img-ed-bar .btn.primary{background:var(--accent)}
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div>
      <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
        <h1>Photo-ListXW 相册</h1>
        <span id="livePill" class="live-pill">● 正在连接实时通道…</span>
      </div>
      <div id="stats" class="stats">正在加载…</div>
    </div>
    <div style="display:flex;gap:6px;flex-wrap:wrap">
      <button id="dupBtn" class="btn" type="button">查重清理</button>
      <button id="refreshBtn" class="btn" type="button">刷新</button>
      <a id="zipAllBtn" class="btn" href="/zip">打包下载全部</a>
      $logoutHtml
    </div>
  </header>

  <section class="upload">
    <div id="drop" class="drop">
      <input id="file" type="file" accept="image/*,video/*" multiple hidden>
      <button id="pick" class="btn primary" type="button" style="font-size:14px;padding:9px 22px">选择照片 / 视频上传</button>
      <div class="upload-opts">
        <label>存入相册：<select id="uploadAlbum"><option value="">默认（不归类）</option></select></label>
        <label><input id="dedupCheck" type="checkbox" checked> 自动跳过重复文件（SHA-256）</label>
      </div>
      <div class="hint">支持拖拽图片/视频到此区域，或直接 Ctrl+V 粘贴剪贴板图片</div>
      <div id="barWrap" class="bar-wrap"><div id="bar" class="bar"></div></div>
      <div id="progress" class="progress"></div>
    </div>
  </section>

  <div class="toolbar">
    <button id="tabAll" class="btn active" type="button">全部</button>
    <button id="tabFav" class="btn" type="button">收藏</button>
    <button id="tabVid" class="btn" type="button">视频</button>
    <button id="tabFiles" class="btn" type="button">文件/笔记</button>
    <button id="tabChat" class="btn" type="button">双向消息</button>
    <button id="tabTrash" class="btn" type="button">回收站</button>
    <button id="sortBtn" class="btn" type="button">最新优先</button>
    <input id="search" class="search" type="search" placeholder="搜索文件名、相册或日期">
    <button id="selectBtn" class="btn" type="button">多选</button>
  </div>

  <div id="albumsBar" class="albums-bar"></div>
  <div id="gridWrap"></div>
</div>

<div id="bulk" class="bulk">
  <span id="bulkCount" class="count">已选 0 项</span>
  <button id="selAllBtn" class="btn" type="button">全选</button>
  <select id="bulkAlbum"><option value="">移到相册…</option></select>
  <button id="zipSelBtn" class="btn" type="button">打包下载</button>
  <button id="delSelBtn" class="btn danger" type="button">移入回收站</button>
  <button id="exitSelBtn" class="btn" type="button">完成</button>
</div>

<div id="lb" class="lb" tabindex="-1">
  <div class="lb-top">
    <div id="lbMeta" class="lb-meta"></div>
    <div class="lb-btns">
      <button id="lbEditImg" class="btn" type="button">编辑图片</button>
      <button id="lbInfoBtn" class="btn" type="button">详情/EXIF</button>
      <button id="lbRename" class="btn" type="button">重命名</button>
      <button id="lbFav" class="btn" type="button">收藏</button>
      <a id="lbDl" class="btn" href="#">下载</a>
      <button id="lbDel" class="btn danger" type="button">移入回收站</button>
      <button id="lbClose" class="btn" type="button">关闭</button>
    </div>
  </div>
  <div class="lb-body">
    <div class="lb-stage">
      <button id="lbPrev" class="nav prev" type="button">‹</button>
      <img id="lbImg" alt="" style="display:none">
      <video id="lbVid" controls playsinline style="display:none"></video>
      <button id="lbNext" class="nav next" type="button">›</button>
    </div>
    <aside id="lbInfo" class="lb-info">
      <h3>媒体信息</h3>
      <div id="lbInfoContent">加载中…</div>
      <div style="margin-top:12px">
        <div class="info-k" style="margin-bottom:4px">所属相册</div>
        <select id="lbAlbumSel" style="width:100%;padding:6px;border-radius:6px;background:#262a34;color:#fff;border:1px solid #3c4252"></select>
      </div>
    </aside>
  </div>
</div>

<div id="dupModal" class="modal-bg">
  <div class="modal">
    <h3>重复文件检测（SHA-256）</h3>
    <div id="dupContent" style="font-size:13px;color:#555">检测中…</div>
    <div style="display:flex;justify-content:flex-end;gap:8px;margin-top:12px">
      <button id="dupClose" class="btn" type="button">关闭</button>
      <button id="dupClean" class="btn danger" type="button" style="display:none">一键清理多余副本</button>
    </div>
  </div>
</div>

<div id="imgEd" class="img-ed">
  <div class="img-ed-bar" style="justify-content:space-between">
    <span id="edTitle">在线编辑图片</span>
    <div style="display:flex;gap:6px;flex-wrap:wrap">
      <button id="edSaveCopy" class="btn" type="button">另存为新图</button>
      <button id="edSaveOver" class="btn primary" type="button">覆盖保存原图</button>
      <button id="edClose" class="btn" type="button">取消</button>
    </div>
  </div>
  <div class="img-ed-stage"><canvas id="edCanvas"></canvas></div>
  <div class="img-ed-bar">
    <button id="edRotL" class="btn" type="button">↺ 左转90°</button>
    <button id="edRotR" class="btn" type="button">↻ 右转90°</button>
    <button id="edFlipH" class="btn" type="button">⇄ 水平翻转</button>
    <button id="edFlipV" class="btn" type="button">⇅ 垂直翻转</button>
    <label>裁剪：<select id="edCrop" style="border-radius:6px;padding:3px 6px"><option value="orig">原比例</option><option value="1:1">1:1</option><option value="4:3">4:3</option><option value="16:9">16:9</option><option value="3:4">3:4</option></select></label>
    <label>亮度 <input id="edBright" type="range" min="40" max="180" value="100"></label>
    <label>对比 <input id="edContrast" type="range" min="40" max="180" value="100"></label>
    <label>饱和 <input id="edSat" type="range" min="0" max="200" value="100"></label>
    <button id="edReset" class="btn" type="button">重置</button>
  </div>
</div>

<form id="zipForm" method="POST" action="/zip" style="display:none">
  <input id="zipNames" type="hidden" name="names" value="">
</form>

<div id="toast" class="toast"></div>

<script>
(function(){
  var photos = [];
  var albums = [];
  var trashItems = [];
  var trashCount = 0;
  var visible = [];
  var tab = 'all'; // all | fav | vid | trash
  var activeAlbumId = '';
  var newestFirst = true;
  var query = '';
  var selectMode = false;
  var selected = {};
  var lbIndex = -1;
  var uploading = false;

  var elStats = document.getElementById('stats');
  var elGridWrap = document.getElementById('gridWrap');
  var elAlbumsBar = document.getElementById('albumsBar');
  var elUploadAlbum = document.getElementById('uploadAlbum');
  var elBulkAlbum = document.getElementById('bulkAlbum');
  var elLbAlbumSel = document.getElementById('lbAlbumSel');
  var elBulk = document.getElementById('bulk');
  var elBulkCount = document.getElementById('bulkCount');
  var elToast = document.getElementById('toast');
  var elSortBtn = document.getElementById('sortBtn');
  var elSelectBtn = document.getElementById('selectBtn');
  var elSearch = document.getElementById('search');
  var elLb = document.getElementById('lb');
  var elLbImg = document.getElementById('lbImg');
  var elLbVid = document.getElementById('lbVid');
  var elLbMeta = document.getElementById('lbMeta');
  var elLbFav = document.getElementById('lbFav');
  var elLbDl = document.getElementById('lbDl');
  var elLbInfo = document.getElementById('lbInfo');
  var elLbInfoContent = document.getElementById('lbInfoContent');
  var elZipAll = document.getElementById('zipAllBtn');
  var elFile = document.getElementById('file');
  var elDrop = document.getElementById('drop');
  var elBarWrap = document.getElementById('barWrap');
  var elBar = document.getElementById('bar');
  var elProg = document.getElementById('progress');

  var toastTimer = null;
  function toast(msg){
    elToast.textContent = msg;
    elToast.style.display = 'block';
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function(){ elToast.style.display = 'none'; }, 2400);
  }
  function fmtSize(b){
    if (!b || b <= 0) return '0 B';
    if (b < 1024) return b + ' B';
    if (b < 1048576) return (b / 1024).toFixed(1) + ' KB';
    if (b < 1073741824) return (b / 1048576).toFixed(1) + ' MB';
    return (b / 1073741824).toFixed(2) + ' GB';
  }
  function fmtDate(ms){
    if (!ms) return '';
    var d = new Date(ms);
    function p(n){ return n < 10 ? '0' + n : '' + n; }
    return d.getFullYear() + '-' + p(d.getMonth()+1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }
  function fmtDur(ms){
    var s = Math.max(0, Math.floor((ms || 0) / 1000));
    var m = Math.floor(s / 60);
    s = s % 60;
    return m + ':' + (s < 10 ? '0' + s : s);
  }
  function selectedNames(){ return Object.keys(selected).filter(function(k){ return selected[k]; }); }
  function handleUnauthorized(r){ if (r.status === 401){ location.reload(); return true; } return false; }

  function loadAll(silent){
    return fetch('/api/photos', { cache: 'no-store' })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(data){
        if (!data || !data.ok) return;
        photos = data.photos || [];
        albums = data.albums || [];
        trashCount = data.trashCount || 0;
        var exists = {}; photos.forEach(function(p){ exists[p.name] = true; });
        Object.keys(selected).forEach(function(k){ if (!exists[k]) delete selected[k]; });
        if (activeAlbumId && !albums.some(function(a){ return a.id === activeAlbumId; })) activeAlbumId = '';
        syncAlbumSelects();
        if (tab === 'trash') return loadTrash(true);
        render();
        if (lbIndex >= 0) syncLightbox();
        if (!silent) toast('已刷新');
      })
      .catch(function(){ if (!silent) toast('刷新失败'); });
  }

  function loadTrash(silent){
    return fetch('/api/trash', { cache: 'no-store' })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(data){
        if (!data || !data.ok) return;
        trashItems = data.items || [];
        trashCount = trashItems.length;
        render();
        if (!silent) toast('回收站已刷新');
      });
  }

  function syncAlbumSelects(){
    var curUp = elUploadAlbum.value;
    elUploadAlbum.innerHTML = '<option value="">默认（不归类）</option>';
    elBulkAlbum.innerHTML = '<option value="">移到相册…</option><option value="__none__">（移出相册）</option>';
    elLbAlbumSel.innerHTML = '<option value="">（未归类）</option>';
    albums.forEach(function(a){
      [elUploadAlbum, elBulkAlbum, elLbAlbumSel].forEach(function(sel){
        var o = document.createElement('option');
        o.value = a.id; o.textContent = a.name;
        sel.appendChild(o);
      });
    });
    elUploadAlbum.value = curUp;
  }

  function computeVisible(){
    var q = query.trim().toLowerCase();
    var list = photos.filter(function(p){
      if (tab === 'fav' && !p.favorite) return false;
      if (tab === 'vid' && !p.isVideo) return false;
      if (activeAlbumId && p.albumId !== activeAlbumId) return false;
      if (!q) return true;
      return p.name.toLowerCase().indexOf(q) >= 0 ||
        (p.albumName || '').toLowerCase().indexOf(q) >= 0 ||
        fmtDate(p.dateMillis).indexOf(q) >= 0;
    });
    list.sort(function(a, b){ return newestFirst ? (b.dateMillis - a.dateMillis) : (a.dateMillis - b.dateMillis); });
    return list;
  }

  function renderAlbumsBar(){
    elAlbumsBar.innerHTML = '';
    if (tab === 'trash'){ elAlbumsBar.style.display = 'none'; return; }
    elAlbumsBar.style.display = 'flex';
    var allChip = document.createElement('button');
    allChip.type = 'button';
    allChip.className = 'btn' + (!activeAlbumId ? ' active' : '');
    allChip.textContent = '全部相册';
    allChip.addEventListener('click', function(){ activeAlbumId = ''; render(); });
    elAlbumsBar.appendChild(allChip);
    albums.forEach(function(a){
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'btn' + (activeAlbumId === a.id ? ' active' : '');
      btn.textContent = a.name;
      btn.addEventListener('click', function(){ activeAlbumId = (activeAlbumId === a.id ? '' : a.id); render(); });
      elAlbumsBar.appendChild(btn);
    });
    var addBtn = document.createElement('button');
    addBtn.type = 'button'; addBtn.className = 'btn'; addBtn.textContent = '+ 新建相册';
    addBtn.addEventListener('click', createAlbumPrompt);
    elAlbumsBar.appendChild(addBtn);
    if (activeAlbumId){
      var renBtn = document.createElement('button');
      renBtn.type = 'button'; renBtn.className = 'btn'; renBtn.textContent = '重命名相册';
      renBtn.addEventListener('click', renameActiveAlbum);
      var delBtn = document.createElement('button');
      delBtn.type = 'button'; delBtn.className = 'btn'; delBtn.textContent = '删除相册';
      delBtn.addEventListener('click', deleteActiveAlbum);
      elAlbumsBar.appendChild(renBtn);
      elAlbumsBar.appendChild(delBtn);
    }
  }

  function render(){
    var totalBytes = 0, favCount = 0, vidCount = 0;
    photos.forEach(function(p){ totalBytes += (p.size || 0); if (p.favorite) favCount++; if (p.isVideo) vidCount++; });
    elStats.textContent = '共 ' + photos.length + ' 项 · ' + fmtSize(totalBytes) + ' · 收藏 ' + favCount + ' · 视频 ' + vidCount + ' · 回收站 ' + trashCount;
    elZipAll.style.display = (photos.length && tab !== 'trash') ? 'inline-flex' : 'none';

    var elTabFiles = document.getElementById('tabFiles');
    var elTabChat = document.getElementById('tabChat');
    document.getElementById('tabAll').classList.toggle('active', tab === 'all');
    document.getElementById('tabFav').classList.toggle('active', tab === 'fav');
    document.getElementById('tabVid').classList.toggle('active', tab === 'vid');
    if (elTabFiles) elTabFiles.classList.toggle('active', tab === 'files');
    if (elTabChat) elTabChat.classList.toggle('active', tab === 'chat');
    var tbTrash = document.getElementById('tabTrash');
    tbTrash.classList.toggle('active', tab === 'trash');
    tbTrash.textContent = trashCount > 0 ? ('回收站 (' + trashCount + ')') : '回收站';
    var mediaTab = (tab === 'all' || tab === 'fav' || tab === 'vid');
    elSortBtn.textContent = newestFirst ? '最新优先' : '最早优先';
    elSortBtn.style.display = mediaTab ? 'inline-flex' : 'none';
    elSelectBtn.style.display = mediaTab ? 'inline-flex' : 'none';
    elSearch.style.display = mediaTab ? 'block' : 'none';
    elSelectBtn.classList.toggle('active', selectMode);
    elSelectBtn.textContent = selectMode ? '退出多选' : '多选';

    if (!mediaTab){
      elAlbumsBar.style.display = 'none';
      elBulk.classList.remove('show');
      if (tab === 'trash') renderTrash();
      else if (tab === 'files') renderFiles();
      else if (tab === 'chat') renderChat();
      return;
    }

    renderAlbumsBar();

    visible = computeVisible();
    var selCount = selectedNames().length;
    elBulk.classList.toggle('show', selectMode);
    elBulkCount.textContent = '已选 ' + selCount + ' 项';
    document.getElementById('zipSelBtn').disabled = selCount === 0;
    document.getElementById('delSelBtn').disabled = selCount === 0;
    document.getElementById('selAllBtn').textContent = (visible.length > 0 && visible.every(function(p){ return selected[p.name]; })) ? '取消全选' : '全选';

    elGridWrap.innerHTML = '';
    if (!visible.length){
      var emp = document.createElement('div'); emp.className = 'empty';
      emp.textContent = photos.length ? '没有符合筛选条件的内容' : '相册还是空的，上传一些照片或视频吧';
      elGridWrap.appendChild(emp);
      return;
    }

    var grid = document.createElement('div'); grid.className = 'grid';
    visible.forEach(function(item, idx){
      var card = document.createElement('div');
      card.className = 'item' + (selectMode && selected[item.name] ? ' selected' : '');
      card.title = item.name + ' (' + fmtDate(item.dateMillis) + ', ' + fmtSize(item.size) + ')';

      var img = document.createElement('img');
      img.loading = 'lazy';
      img.src = '/thumb/' + encodeURIComponent(item.name) + '?v=' + (item.dateMillis || 0);
      img.alt = item.name;
      card.appendChild(img);

      if (item.isVideo){
        var vb = document.createElement('div'); vb.className = 'badge-vid';
        vb.textContent = '▶ ' + fmtDur(item.durationMs);
        card.appendChild(vb);
      }
      if (selectMode){
        var chk = document.createElement('div'); chk.className = 'check';
        chk.textContent = selected[item.name] ? '✓' : '';
        card.appendChild(chk);
      } else {
        if (item.favorite){
          var bf = document.createElement('div'); bf.className = 'badge-fav'; bf.textContent = '♥';
          card.appendChild(bf);
        }
        if (item.albumName && !activeAlbumId){
          var ba = document.createElement('div'); ba.className = 'badge-alb'; ba.textContent = item.albumName;
          card.appendChild(ba);
        }
        var actions = document.createElement('div'); actions.className = 'actions';
        var left = document.createElement('div'); left.style.display = 'flex'; left.style.gap = '4px';
        var favBtn = document.createElement('button'); favBtn.type = 'button';
        favBtn.className = 'act' + (item.favorite ? ' fav-on' : '');
        favBtn.textContent = item.favorite ? '♥' : '♡';
        favBtn.addEventListener('click', function(e){ e.stopPropagation(); toggleFavorite(item.name); });
        var dlLink = document.createElement('a'); dlLink.className = 'act';
        dlLink.href = '/download/' + encodeURIComponent(item.name); dlLink.textContent = '↓';
        dlLink.addEventListener('click', function(e){ e.stopPropagation(); });
        left.appendChild(favBtn); left.appendChild(dlLink);
        var delBtn = document.createElement('button'); delBtn.type = 'button'; delBtn.className = 'act del';
        delBtn.title = '移入回收站'; delBtn.textContent = '✕';
        delBtn.addEventListener('click', function(e){ e.stopPropagation(); trashNames([item.name]); });
        actions.appendChild(left); actions.appendChild(delBtn);
        card.appendChild(actions);
      }

      card.addEventListener('click', function(){
        if (selectMode){ selected[item.name] = !selected[item.name]; render(); }
        else openLightbox(idx);
      });
      grid.appendChild(card);
    });
    elGridWrap.appendChild(grid);
  }

  function renderTrash(){
    elGridWrap.innerHTML = '';
    var top = document.createElement('div');
    top.style.cssText = 'display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;font-size:13px;color:#555;flex-wrap:wrap;gap:8px';
    var info = document.createElement('span');
    info.textContent = '回收站文件将在 30 天后自动永久清理';
    top.appendChild(info);
    if (trashItems.length){
      var empBtn = document.createElement('button'); empBtn.type = 'button'; empBtn.className = 'btn danger';
      empBtn.textContent = '清空回收站';
      empBtn.addEventListener('click', function(){
        if (!confirm('确定彻底清空回收站吗？所有文件将无法恢复。')) return;
        fetch('/api/trash/empty', { method: 'POST' }).then(function(r){ return r.json(); }).then(function(j){
          if (j && j.ok){ toast('已清空 ' + (j.deleted || 0) + ' 项'); loadTrash(true); }
        });
      });
      top.appendChild(empBtn);
    }
    elGridWrap.appendChild(top);

    if (!trashItems.length){
      var emp = document.createElement('div'); emp.className = 'empty'; emp.textContent = '回收站是空的';
      elGridWrap.appendChild(emp);
      return;
    }
    var list = document.createElement('div'); list.className = 'trash-list';
    trashItems.forEach(function(t){
      var row = document.createElement('div'); row.className = 'trash-row';
      var meta = document.createElement('div');
      var nm = document.createElement('div'); nm.className = 'trash-name'; nm.textContent = t.originalName;
      var sb = document.createElement('div'); sb.className = 'trash-sub'; sb.textContent = '删除于 ' + fmtDate(t.deletedAtMillis) + ' · ' + fmtSize(t.size);
      meta.appendChild(nm); meta.appendChild(sb);
      var btns = document.createElement('div'); btns.style.cssText = 'display:flex;gap:6px';
      var resBtn = document.createElement('button'); resBtn.type = 'button'; resBtn.className = 'btn primary'; resBtn.textContent = '恢复';
      resBtn.addEventListener('click', function(){
        fetch('/api/trash/restore', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ names: [t.name] }) })
          .then(function(r){ return r.json(); })
          .then(function(j){ if (j && j.ok){ toast('已恢复'); loadAll(true); } });
      });
      var delBtn = document.createElement('button'); delBtn.type = 'button'; delBtn.className = 'btn danger'; delBtn.textContent = '彻底删除';
      delBtn.addEventListener('click', function(){
        if (!confirm('彻底删除「' + t.originalName + '」？无法恢复。')) return;
        fetch('/api/trash/delete', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ names: [t.name] }) })
          .then(function(r){ return r.json(); })
          .then(function(j){ if (j && j.ok){ toast('已彻底删除'); loadTrash(true); } });
      });
      btns.appendChild(resBtn); btns.appendChild(delBtn);
      row.appendChild(meta); row.appendChild(btns);
      list.appendChild(row);
    });
    elGridWrap.appendChild(list);
  }

  function createAlbumPrompt(){
    var nm = window.prompt('输入新相册名称：');
    if (!nm || !nm.trim()) return;
    fetch('/api/albums', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ name: nm.trim() }) })
      .then(function(r){ return r.json(); })
      .then(function(j){ if (j && j.ok){ toast('已创建相册「' + j.name + '」'); loadAll(true); } else toast(j && j.error ? j.error : '创建失败'); });
  }
  function renameActiveAlbum(){
    var cur = albums.filter(function(a){ return a.id === activeAlbumId; })[0];
    if (!cur) return;
    var nm = window.prompt('重命名相册：', cur.name);
    if (!nm || !nm.trim() || nm.trim() === cur.name) return;
    fetch('/api/albums/rename', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ id: cur.id, name: nm.trim() }) })
      .then(function(r){ return r.json(); })
      .then(function(j){ if (j && j.ok){ toast('已重命名'); loadAll(true); } else toast('重命名失败'); });
  }
  function deleteActiveAlbum(){
    var cur = albums.filter(function(a){ return a.id === activeAlbumId; })[0];
    if (!cur || !confirm('删除相册「' + cur.name + '」？（不会删除里面的照片）')) return;
    fetch('/api/albums/delete', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ id: cur.id }) })
      .then(function(r){ return r.json(); })
      .then(function(j){ if (j && j.ok){ activeAlbumId = ''; toast('已删除相册'); loadAll(true); } });
  }

  function toggleFavorite(name){
    fetch('/favorite?name=' + encodeURIComponent(name), { method: 'POST' })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(j){
        if (!j || !j.ok){ toast('操作失败'); return; }
        photos.forEach(function(p){ if (p.name === name) p.favorite = !!j.favorite; });
        render(); if (lbIndex >= 0) updateLightbox();
        toast(j.favorite ? '已收藏' : '已取消收藏');
      });
  }

  function trashNames(names){
    if (!names || !names.length) return;
    var activeName = (lbIndex >= 0 && visible[lbIndex]) ? visible[lbIndex].name : null;
    fetch('/delete', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ names: names }) })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(j){
        if (!j || !j.ok){ toast('删除失败'); return; }
        var rem = {}; names.forEach(function(n){ rem[n] = true; delete selected[n]; });
        photos = photos.filter(function(p){ return !rem[p.name]; });
        trashCount += (j.deleted || 0);
        render();
        if (activeName && rem[activeName]){
          if (!visible.length) closeLightbox();
          else { lbIndex = Math.min(lbIndex, visible.length - 1); updateLightbox(); }
        }
        toast('已移入回收站 ' + (j.deleted || 0) + ' 项（30天内可恢复）');
      });
  }

  function movePhotosToAlbum(names, albumId){
    fetch('/api/albums/move', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ names: names, albumId: albumId }) })
      .then(function(r){ return r.json(); })
      .then(function(j){
        if (j && j.ok){ toast('已更新相册归属'); loadAll(true); }
      });
  }

  function openLightbox(idx){
    if (idx < 0 || idx >= visible.length) return;
    lbIndex = idx;
    elLb.classList.add('show');
    document.body.style.overflow = 'hidden';
    updateLightbox();
  }
  function closeLightbox(){
    lbIndex = -1;
    elLb.classList.remove('show');
    elLbImg.removeAttribute('src');
    elLbVid.pause(); elLbVid.removeAttribute('src');
    document.body.style.overflow = '';
  }
  function syncLightbox(){
    if (!visible.length){ closeLightbox(); return; }
    lbIndex = Math.min(lbIndex, visible.length - 1);
    updateLightbox();
  }
  function updateLightbox(){
    var item = visible[lbIndex];
    if (!item){ closeLightbox(); return; }
    var url = '/photo/' + encodeURIComponent(item.name) + '?v=' + (item.dateMillis || 0);
    if (item.isVideo){
      elLbImg.style.display = 'none'; elLbImg.removeAttribute('src');
      elLbVid.style.display = 'block';
      if (elLbVid.getAttribute('src') !== url) elLbVid.src = url;
      document.getElementById('lbEditImg').style.display = 'none';
    } else {
      elLbVid.pause(); elLbVid.style.display = 'none'; elLbVid.removeAttribute('src');
      elLbImg.style.display = 'block';
      elLbImg.src = url;
      document.getElementById('lbEditImg').style.display = 'inline-flex';
    }
    elLbMeta.textContent = (lbIndex + 1) + '/' + visible.length + ' · ' + item.name + ' · ' + fmtDate(item.dateMillis) + ' · ' + fmtSize(item.size);
    elLbFav.textContent = item.favorite ? '已收藏' : '收藏';
    elLbFav.classList.toggle('fav-on', !!item.favorite);
    elLbDl.href = '/download/' + encodeURIComponent(item.name);
    elLbAlbumSel.value = item.albumId || '';
    document.getElementById('lbPrev').style.visibility = visible.length > 1 ? 'visible' : 'hidden';
    document.getElementById('lbNext').style.visibility = visible.length > 1 ? 'visible' : 'hidden';
    if (elLbInfo.classList.contains('show')) loadMediaInfo(item.name);
  }
  function loadMediaInfo(name){
    elLbInfoContent.textContent = '加载中…';
    fetch('/api/info/' + encodeURIComponent(name), { cache: 'no-store' })
      .then(function(r){ return r.json(); })
      .then(function(info){
        if (!info || !info.ok){ elLbInfoContent.textContent = '读取失败'; return; }
        elLbInfoContent.innerHTML = '';
        function addRow(k, v){
          if (!v) return;
          var d = document.createElement('div'); d.className = 'info-row';
          var dk = document.createElement('div'); dk.className = 'info-k'; dk.textContent = k;
          var dv = document.createElement('div'); dv.className = 'info-v'; dv.textContent = v;
          d.appendChild(dk); d.appendChild(dv); elLbInfoContent.appendChild(d);
        }
        addRow('文件名', info.name);
        addRow('类型', info.isVideo ? '视频' : '图片');
        addRow('大小', fmtSize(info.size));
        if (info.width > 0 && info.height > 0) addRow('分辨率', info.width + ' × ' + info.height);
        if (info.durationMs > 0) addRow('时长', fmtDur(info.durationMs));
        addRow('拍摄时间', info.dateTaken);
        addRow('设备厂商', info.make);
        addRow('相机型号', info.model);
        addRow('焦距', info.focalLength);
        addRow('光圈', info.fNumber ? ('f/' + info.fNumber) : '');
        addRow('ISO', info.iso);
        addRow('快门', info.exposureTime);
        addRow('SHA-256', info.sha256 ? info.sha256.slice(0, 24) + '…' : '');
      });
  }
  function stepLightbox(d){ if (visible.length > 1 && lbIndex >= 0){ lbIndex = (lbIndex + d + visible.length) % visible.length; updateLightbox(); } }

  function uploadFiles(fileList){
    if (uploading || !fileList || !fileList.length) return;
    var list = Array.prototype.slice.call(fileList).filter(function(f){
      return (f.type && (f.type.indexOf('image/') === 0 || f.type.indexOf('video/') === 0)) ||
        /(jpe?g|png|gif|webp|bmp|heic|heif|mp4|m4v|mov|mkv|webm|3gp)/i.test(f.name || '');
    });
    if (!list.length){ elProg.textContent = '请选择图片或视频文件'; return; }
    uploading = true;
    elBarWrap.style.display = 'block'; elBar.style.width = '0%';
    var ok = 0, dup = 0, fail = 0, i = 0;
    var targetAlb = elUploadAlbum.value;
    var dedup = document.getElementById('dedupCheck').checked ? '1' : '0';

    function next(){
      if (i >= list.length){
        uploading = false;
        elBar.style.width = '100%';
        elProg.textContent = '完成：上传 ' + ok + '，跳过重复 ' + dup + '，失败 ' + fail;
        setTimeout(function(){ elBarWrap.style.display = 'none'; elBar.style.width = '0%'; }, 1800);
        if (ok > 0){ loadAll(true); toast('已上传 ' + ok + ' 项' + (dup ? '（跳过 ' + dup + ' 重复）' : '')); }
        else if (dup > 0){ toast('全部为重复文件，已跳过'); }
        return;
      }
      var idx = i, f = list[i++];
      var fname = f.name || ('paste_' + Date.now() + '.png');
      var q = '/upload?name=' + encodeURIComponent(fname) + '&dedup=' + dedup + (targetAlb ? '&albumId=' + encodeURIComponent(targetAlb) : '');
      var xhr = new XMLHttpRequest();
      xhr.open('POST', q, true);
      xhr.setRequestHeader('Content-Type', f.type || 'application/octet-stream');
      xhr.upload.onprogress = function(ev){
        if (ev.lengthComputable){
          var pct = ((idx + ev.loaded / ev.total) / list.length) * 100;
          elBar.style.width = pct.toFixed(1) + '%';
          elProg.textContent = '上传中 ' + (idx+1) + '/' + list.length + '（' + Math.round((ev.loaded/ev.total)*100) + '%）：' + fname;
        }
      };
      xhr.onload = function(){
        var j = null; try { j = JSON.parse(xhr.responseText); } catch(_){}
        if (xhr.status === 200 && j && j.ok){ if (j.duplicate) dup++; else ok++; }
        else fail++;
        next();
      };
      xhr.onerror = function(){ fail++; next(); };
      xhr.send(f);
    }
    next();
  }

  document.getElementById('pick').addEventListener('click', function(){ elFile.click(); });
  elFile.addEventListener('change', function(){ uploadFiles(elFile.files); elFile.value = ''; });
  ['dragenter','dragover'].forEach(function(ev){ elDrop.addEventListener(ev, function(e){ e.preventDefault(); elDrop.classList.add('over'); }); });
  ['dragleave','drop'].forEach(function(ev){ elDrop.addEventListener(ev, function(e){ e.preventDefault(); elDrop.classList.remove('over'); }); });
  elDrop.addEventListener('drop', function(e){ uploadFiles(e.dataTransfer.files); });
  window.addEventListener('paste', function(e){
    var items = e.clipboardData && e.clipboardData.items; if (!items) return;
    var files = [];
    for (var i = 0; i < items.length; i++){ if (items[i].type && items[i].type.indexOf('image/') === 0){ var f = items[i].getAsFile(); if (f) files.push(f); } }
    if (files.length) uploadFiles(files);
  });

  document.getElementById('refreshBtn').addEventListener('click', function(){ loadAll(false); });
  var logoutBtn = document.getElementById('logoutBtn');
  if (logoutBtn){ logoutBtn.addEventListener('click', function(){ fetch('/api/logout', { method: 'POST' }).then(function(){ location.reload(); }); }); }

  document.getElementById('tabAll').addEventListener('click', function(){ tab = 'all'; render(); });
  document.getElementById('tabFav').addEventListener('click', function(){ tab = 'fav'; render(); });
  document.getElementById('tabVid').addEventListener('click', function(){ tab = 'vid'; render(); });
  document.getElementById('tabFiles').addEventListener('click', function(){ tab = 'files'; selectMode = false; selected = {}; loadFiles(); });
  document.getElementById('tabChat').addEventListener('click', function(){ tab = 'chat'; selectMode = false; selected = {}; loadChat(); });
  document.getElementById('tabTrash').addEventListener('click', function(){ tab = 'trash'; selectMode = false; selected = {}; loadTrash(true); });
  elSortBtn.addEventListener('click', function(){ newestFirst = !newestFirst; render(); });
  elSearch.addEventListener('input', function(){ query = elSearch.value; render(); });
  elSelectBtn.addEventListener('click', function(){ selectMode = !selectMode; if (!selectMode) selected = {}; render(); });
  document.getElementById('exitSelBtn').addEventListener('click', function(){ selectMode = false; selected = {}; render(); });
  document.getElementById('selAllBtn').addEventListener('click', function(){
    var allOn = visible.length > 0 && visible.every(function(p){ return selected[p.name]; });
    visible.forEach(function(p){ if (allOn) delete selected[p.name]; else selected[p.name] = true; });
    render();
  });
  elBulkAlbum.addEventListener('change', function(){
    var val = elBulkAlbum.value; elBulkAlbum.value = '';
    if (!val) return;
    movePhotosToAlbum(selectedNames(), val === '__none__' ? '' : val);
  });
  document.getElementById('zipSelBtn').addEventListener('click', function(){
    var names = selectedNames(); if (!names.length) return;
    document.getElementById('zipNames').value = names.join(',');
    document.getElementById('zipForm').submit();
    toast('开始打包下载 ' + names.length + ' 项…');
  });
  document.getElementById('delSelBtn').addEventListener('click', function(){ trashNames(selectedNames()); });

  document.getElementById('lbClose').addEventListener('click', closeLightbox);
  document.getElementById('lbPrev').addEventListener('click', function(){ stepLightbox(-1); });
  document.getElementById('lbNext').addEventListener('click', function(){ stepLightbox(1); });
  document.getElementById('lbInfoBtn').addEventListener('click', function(){
    elLbInfo.classList.toggle('show');
    if (elLbInfo.classList.contains('show') && lbIndex >= 0 && visible[lbIndex]) loadMediaInfo(visible[lbIndex].name);
  });
  elLbAlbumSel.addEventListener('change', function(){
    if (lbIndex >= 0 && visible[lbIndex]) movePhotosToAlbum([visible[lbIndex].name], elLbAlbumSel.value);
  });
  document.getElementById('lbRename').addEventListener('click', function(){
    if (lbIndex < 0 || !visible[lbIndex]) return;
    var item = visible[lbIndex];
    var dot = item.name.lastIndexOf('.');
    var base = dot > 0 ? item.name.slice(0, dot) : item.name;
    var nm = window.prompt('输入新文件名（自动保留扩展名）：', base);
    if (!nm || !nm.trim()) return;
    fetch('/api/rename', { method: 'POST', headers: {'Content-Type':'application/json'}, body: JSON.stringify({ oldName: item.name, newName: nm.trim() }) })
      .then(function(r){ return r.json(); })
      .then(function(j){
        if (j && j.ok){ toast('已重命名为 ' + j.name); loadAll(true); }
        else toast(j && j.error ? j.error : '重命名失败');
      });
  });
  elLbFav.addEventListener('click', function(){ if (lbIndex >= 0 && visible[lbIndex]) toggleFavorite(visible[lbIndex].name); });
  document.getElementById('lbDel').addEventListener('click', function(){ if (lbIndex >= 0 && visible[lbIndex]) trashNames([visible[lbIndex].name]); });

  // 查重弹窗
  var elDupModal = document.getElementById('dupModal');
  var elDupContent = document.getElementById('dupContent');
  var elDupClean = document.getElementById('dupClean');
  document.getElementById('dupBtn').addEventListener('click', function(){
    elDupModal.classList.add('show');
    elDupContent.textContent = '正在扫描 SHA-256 哈希…';
    elDupClean.style.display = 'none';
    fetch('/api/duplicates', { cache: 'no-store' })
      .then(function(r){ return r.json(); })
      .then(function(j){
        if (!j || !j.ok){ elDupContent.textContent = '扫描失败'; return; }
        var groups = j.groups || [];
        if (!groups.length){ elDupContent.textContent = '未发现重复文件！'; return; }
        elDupContent.innerHTML = '';
        var summary = document.createElement('div');
        summary.style.marginBottom = '8px';
        summary.textContent = '发现 ' + groups.length + ' 组重复，共 ' + j.extraCount + ' 个多余副本（清理后将移入回收站）：';
        elDupContent.appendChild(summary);
        groups.forEach(function(g){
          var box = document.createElement('div'); box.className = 'dup-group';
          g.forEach(function(item, i){
            var line = document.createElement('div');
            line.textContent = (i === 0 ? '[保留] ' : '[多余] ') + item.name + ' (' + fmtSize(item.size) + ')';
            box.appendChild(line);
          });
          elDupContent.appendChild(box);
        });
        elDupClean.style.display = 'inline-flex';
      });
  });
  document.getElementById('dupClose').addEventListener('click', function(){ elDupModal.classList.remove('show'); });
  elDupClean.addEventListener('click', function(){
    fetch('/api/duplicates/clean', { method: 'POST' })
      .then(function(r){ return r.json(); })
      .then(function(j){
        if (j && j.ok){ toast('已清理 ' + (j.removed || 0) + ' 个重复文件到回收站'); elDupModal.classList.remove('show'); loadAll(true); }
      });
  });

  window.addEventListener('keydown', function(e){
    if (lbIndex < 0) return;
    if (e.key === 'Escape') closeLightbox();
    else if (e.key === 'ArrowLeft') stepLightbox(-1);
    else if (e.key === 'ArrowRight') stepLightbox(1);
    else if (e.key === 'f' || e.key === 'F'){ if (visible[lbIndex]) toggleFavorite(visible[lbIndex].name); }
    else if (e.key === 'Delete'){ if (visible[lbIndex]) trashNames([visible[lbIndex].name]); }
  });

  // ==================== 共享文件/笔记在线编辑 ====================
  var sharedFiles = [];
  var activeFileName = '';
  var activeFileContent = '';

  function loadFiles(){
    fetch('/api/files', { cache: 'no-store' })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(j){
        if (!j || !j.ok) return;
        sharedFiles = j.files || [];
        if (tab === 'files') renderFiles();
      });
  }
  function openSharedFile(name){
    fetch('/api/files/read?name=' + encodeURIComponent(name), { cache: 'no-store' })
      .then(function(r){ return r.json(); })
      .then(function(j){
        if (!j || !j.ok){ toast(j && j.error ? j.error : '读取失败'); return; }
        activeFileName = j.name; activeFileContent = j.content || '';
        renderFiles();
      });
  }
  function renderFiles(){
    elGridWrap.innerHTML = '';
    var layout = document.createElement('div'); layout.className = 'editor-layout';
    var side = document.createElement('div'); side.className = 'file-list';
    var newBtn = document.createElement('button'); newBtn.type = 'button'; newBtn.className = 'btn primary'; newBtn.textContent = '+ 新建文本文件';
    newBtn.addEventListener('click', function(){
      var nm = window.prompt('输入文件名（如 笔记.md 或 备忘.txt）：', '新笔记.txt');
      if (!nm || !nm.trim()) return;
      fetch('/api/files/save', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({ name: nm.trim(), content: '' }) })
        .then(function(r){ return r.json(); })
        .then(function(j){
          if (j && j.ok){ activeFileName = j.name; activeFileContent = ''; loadFiles(); toast('已创建 ' + j.name); }
          else toast(j && j.error ? j.error : '创建失败');
        });
    });
    side.appendChild(newBtn);
    sharedFiles.forEach(function(f){
      var row = document.createElement('div');
      row.className = 'file-item' + (activeFileName === f.name ? ' active' : '');
      row.textContent = f.name + ' (' + fmtSize(f.size) + ')';
      row.addEventListener('click', function(){ openSharedFile(f.name); });
      side.appendChild(row);
    });
    if (!sharedFiles.length){
      var hint = document.createElement('div'); hint.style.cssText = 'font-size:12px;color:#888;padding:8px';
      hint.textContent = '暂无共享文件，点击上方按钮新建';
      side.appendChild(hint);
    }

    var ed = document.createElement('div'); ed.className = 'file-editor';
    if (!activeFileName){
      var emp = document.createElement('div'); emp.style.cssText = 'padding:40px;text-align:center;color:#777;font-size:13px';
      emp.textContent = '选择左侧文件即可在线编辑手机上的文本文件（Ctrl+S 保存，实时同步到手机）';
      ed.appendChild(emp);
    } else {
      var bar = document.createElement('div');
      bar.style.cssText = 'display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap';
      var title = document.createElement('strong'); title.textContent = activeFileName;
      var btns = document.createElement('div'); btns.style.cssText = 'display:flex;gap:6px;flex-wrap:wrap';
      var saveBtn = document.createElement('button'); saveBtn.type = 'button'; saveBtn.className = 'btn primary'; saveBtn.textContent = '保存到手机';
      var dlA = document.createElement('a'); dlA.className = 'btn'; dlA.href = '/api/files/download/' + encodeURIComponent(activeFileName); dlA.textContent = '下载';
      var delBtn = document.createElement('button'); delBtn.type = 'button'; delBtn.className = 'btn danger'; delBtn.textContent = '删除';
      btns.appendChild(saveBtn); btns.appendChild(dlA); btns.appendChild(delBtn);
      bar.appendChild(title); bar.appendChild(btns);

      var ta = document.createElement('textarea');
      ta.value = activeFileContent;
      ta.addEventListener('input', function(){ activeFileContent = ta.value; });
      function doSave(){
        fetch('/api/files/save', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({ name: activeFileName, content: ta.value }) })
          .then(function(r){ return r.json(); })
          .then(function(j){ if (j && j.ok){ toast('已保存到手机并同步'); loadFiles(); } else toast('保存失败'); });
      }
      saveBtn.addEventListener('click', doSave);
      ta.addEventListener('keydown', function(e){
        if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's'){ e.preventDefault(); doSave(); }
      });
      delBtn.addEventListener('click', function(){
        if (!confirm('确定删除文件「' + activeFileName + '」吗？')) return;
        fetch('/api/files/delete', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({ name: activeFileName }) })
          .then(function(r){ return r.json(); })
          .then(function(j){ if (j && j.ok){ activeFileName = ''; activeFileContent = ''; loadFiles(); toast('已删除'); } });
      });
      ed.appendChild(bar); ed.appendChild(ta);
    }
    layout.appendChild(side); layout.appendChild(ed);
    elGridWrap.appendChild(layout);
  }

  // ==================== 双向实时消息 / 剪贴板 ====================
  var chatMsgs = [];
  var chatDraft = '';
  function loadChat(){
    fetch('/api/chat', { cache: 'no-store' })
      .then(function(r){ if (handleUnauthorized(r)) return null; return r.json(); })
      .then(function(j){
        if (!j || !j.ok) return;
        chatMsgs = j.messages || [];
        if (tab === 'chat') renderChat();
      });
  }
  function renderChat(){
    elGridWrap.innerHTML = '';
    var box = document.createElement('div'); box.className = 'chat-box';
    var hdr = document.createElement('div');
    hdr.style.cssText = 'display:flex;justify-content:space-between;align-items:center;font-size:13px;color:#555';
    var tip = document.createElement('span'); tip.textContent = '实时双向消息 / 剪贴板同步（手机发送会秒推到这里）';
    var clr = document.createElement('button'); clr.type = 'button'; clr.className = 'btn'; clr.textContent = '清空记录';
    clr.addEventListener('click', function(){
      fetch('/api/chat/clear', { method:'POST' }).then(function(){ chatMsgs = []; renderChat(); });
    });
    hdr.appendChild(tip); hdr.appendChild(clr);

    var log = document.createElement('div'); log.className = 'chat-log';
    if (!chatMsgs.length){
      var emp = document.createElement('div'); emp.style.cssText = 'color:#888;text-align:center;margin:auto;font-size:13px';
      emp.textContent = '发送文字、链接或代码片段，手机端会实时收到';
      log.appendChild(emp);
    } else {
      chatMsgs.forEach(function(m){
        var d = document.createElement('div'); d.className = 'msg ' + (m.sender === 'pc' ? 'pc' : 'phone');
        var body = document.createElement('div'); body.textContent = m.text;
        var meta = document.createElement('div'); meta.className = 'msg-meta';
        var who = document.createElement('span'); who.textContent = (m.sender === 'pc' ? '电脑' : '手机') + ' · ' + fmtDate(m.timestampMillis);
        var cp = document.createElement('button'); cp.type = 'button'; cp.textContent = '复制';
        cp.addEventListener('click', function(){
          if (navigator.clipboard) navigator.clipboard.writeText(m.text).then(function(){ toast('已复制'); });
          else toast('请手动复制');
        });
        meta.appendChild(who); meta.appendChild(cp);
        d.appendChild(body); d.appendChild(meta);
        log.appendChild(d);
      });
    }

    var form = document.createElement('div'); form.style.cssText = 'display:flex;gap:8px';
    var inp = document.createElement('textarea');
    inp.rows = 2; inp.placeholder = '输入要发给手机的文字或链接（Ctrl+Enter 发送）';
    inp.style.cssText = 'flex:1;border:1px solid #e3e5ea;border-radius:10px;padding:8px 10px;font-size:13px;resize:vertical';
    inp.value = chatDraft;
    inp.addEventListener('input', function(){ chatDraft = inp.value; });
    var sendBtn = document.createElement('button'); sendBtn.type = 'button'; sendBtn.className = 'btn primary'; sendBtn.textContent = '发送';
    function send(){
      var txt = inp.value.trim(); if (!txt) return;
      fetch('/api/chat', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify({ text: txt }) })
        .then(function(r){ return r.json(); })
        .then(function(j){ if (j && j.ok){ chatDraft = ''; inp.value = ''; } else toast('发送失败'); });
    }
    sendBtn.addEventListener('click', send);
    inp.addEventListener('keydown', function(e){ if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') send(); });
    form.appendChild(inp); form.appendChild(sendBtn);

    box.appendChild(hdr); box.appendChild(log); box.appendChild(form);
    elGridWrap.appendChild(box);
    log.scrollTop = log.scrollHeight;
  }

  // ==================== 浏览器端 Canvas 在线图片编辑 ====================
  var elImgEd = document.getElementById('imgEd');
  var edCanvas = document.getElementById('edCanvas');
  var edCtx = edCanvas.getContext('2d');
  var edSourceImg = null;
  var edTargetName = '';
  var edRot = 0, edFlipH = false, edFlipV = false;
  var edCrop = document.getElementById('edCrop');
  var edBright = document.getElementById('edBright');
  var edContrast = document.getElementById('edContrast');
  var edSat = document.getElementById('edSat');

  function renderEditor(){
    if (!edSourceImg) return;
    var sw = edSourceImg.naturalWidth, sh = edSourceImg.naturalHeight;
    var cx = 0, cy = 0, cw = sw, ch = sh;
    var mode = edCrop.value;
    if (mode !== 'orig'){
      var parts = mode.split(':');
      var ratio = parseFloat(parts[0]) / parseFloat(parts[1]);
      if (sw / sh > ratio){ cw = Math.round(sh * ratio); cx = Math.round((sw - cw) / 2); }
      else { ch = Math.round(sw / ratio); cy = Math.round((sh - ch) / 2); }
    }
    var swapped = (edRot % 180 !== 0);
    edCanvas.width = swapped ? ch : cw;
    edCanvas.height = swapped ? cw : ch;
    edCtx.save();
    edCtx.filter = 'brightness(' + edBright.value + '%) contrast(' + edContrast.value + '%) saturate(' + edSat.value + '%)';
    edCtx.translate(edCanvas.width / 2, edCanvas.height / 2);
    edCtx.rotate(edRot * Math.PI / 180);
    edCtx.scale(edFlipH ? -1 : 1, edFlipV ? -1 : 1);
    edCtx.drawImage(edSourceImg, cx, cy, cw, ch, -cw / 2, -ch / 2, cw, ch);
    edCtx.restore();
  }
  function openImageEditor(){
    var item = (lbIndex >= 0 && visible[lbIndex]) ? visible[lbIndex] : null;
    if (!item || item.isVideo) return;
    edTargetName = item.name;
    edRot = 0; edFlipH = false; edFlipV = false;
    edCrop.value = 'orig'; edBright.value = '100'; edContrast.value = '100'; edSat.value = '100';
    document.getElementById('edTitle').textContent = '编辑：' + item.name;
    var img = new Image();
    img.onload = function(){ edSourceImg = img; elImgEd.classList.add('show'); renderEditor(); };
    img.onerror = function(){ toast('图片加载失败'); };
    img.src = '/photo/' + encodeURIComponent(item.name) + '?v=' + (item.dateMillis || 0);
  }
  function saveEdited(saveMode){
    var mime = /\.png$/i.test(edTargetName) ? 'image/png' : 'image/jpeg';
    edCanvas.toBlob(function(blob){
      if (!blob){ toast('导出失败'); return; }
      fetch('/api/media/save?name=' + encodeURIComponent(edTargetName) + '&mode=' + saveMode, {
        method: 'POST', headers: { 'Content-Type': mime }, body: blob
      })
        .then(function(r){ return r.json(); })
        .then(function(j){
          if (j && j.ok){
            elImgEd.classList.remove('show');
            toast(saveMode === 'overwrite' ? '已覆盖原图并同步手机' : '已另存为副本：' + j.name);
            loadAll(true);
          } else toast(j && j.error ? j.error : '保存失败');
        });
    }, mime, 0.92);
  }
  document.getElementById('lbEditImg').addEventListener('click', openImageEditor);
  document.getElementById('edClose').addEventListener('click', function(){ elImgEd.classList.remove('show'); });
  document.getElementById('edRotL').addEventListener('click', function(){ edRot = (edRot + 270) % 360; renderEditor(); });
  document.getElementById('edRotR').addEventListener('click', function(){ edRot = (edRot + 90) % 360; renderEditor(); });
  document.getElementById('edFlipH').addEventListener('click', function(){ edFlipH = !edFlipH; renderEditor(); });
  document.getElementById('edFlipV').addEventListener('click', function(){ edFlipV = !edFlipV; renderEditor(); });
  document.getElementById('edReset').addEventListener('click', function(){
    edRot = 0; edFlipH = false; edFlipV = false;
    edCrop.value = 'orig'; edBright.value = '100'; edContrast.value = '100'; edSat.value = '100';
    renderEditor();
  });
  [edCrop, edBright, edContrast, edSat].forEach(function(el){ el.addEventListener('input', renderEditor); });
  document.getElementById('edSaveOver').addEventListener('click', function(){
    if (!confirm('确定覆盖手机上的原图「' + edTargetName + '」吗？')) return;
    saveEdited('overwrite');
  });
  document.getElementById('edSaveCopy').addEventListener('click', function(){ saveEdited('copy'); });

  // ==================== SSE 实时双向推送 ====================
  var elLivePill = document.getElementById('livePill');
  function connectSse(){
    if (!window.EventSource){ elLivePill.textContent = '○ 浏览器不支持 SSE'; return; }
    var es = new EventSource('/api/events');
    es.addEventListener('connected', function(){
      elLivePill.className = 'live-pill on';
      elLivePill.textContent = '● 实时双向已连接';
    });
    es.addEventListener('media', function(){ loadAll(true); });
    es.addEventListener('files', function(){
      loadFiles();
      if (tab === 'files') toast('手机端已更新共享文件');
    });
    es.addEventListener('chat', function(e){
      try {
        var msg = JSON.parse(e.data);
        if (!chatMsgs.some(function(m){ return m.id === msg.id; })){
          chatMsgs.push(msg);
          if (tab === 'chat') renderChat();
          else if (msg.sender === 'phone') toast('收到手机消息：' + msg.text.slice(0, 30));
        }
      } catch (_){}
    });
    es.addEventListener('chat_clear', function(){ chatMsgs = []; if (tab === 'chat') renderChat(); });
    es.onerror = function(){
      elLivePill.className = 'live-pill off';
      elLivePill.textContent = '○ 实时连接断开，重连中…';
    };
  }

  loadAll(true);
  loadChat();
  connectSse();
})();
</script>
</body>
</html>"""
    }

    companion object {
        private const val DEFAULT_PORT = 8080
        private const val THUMB_SIZE = 480
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_API_BODY_BYTES = 1024 * 1024
        private const val MAX_UPLOAD_BYTES = 500L * 1024 * 1024
        private const val AUTH_COOKIE = "photolistxw_pin"
        private const val MAX_PIN_FAILURES = 8          // 连续输错 8 次进入冷却
        private const val PIN_LOCK_MS = 30_000L          // 冷却 30 秒
    }
}

/** 获取本机在局域网里的 IPv4 地址（Wi-Fi / 热点通常返回 192.168.x.x），拿不到返回 null */
fun getLocalIpAddress(): String? {
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        var fallback: String? = null
        for (ni in interfaces) {
            if (!ni.isUp || ni.isLoopback) continue
            for (addr in ni.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    if (addr.isSiteLocalAddress) return addr.hostAddress
                    if (fallback == null) fallback = addr.hostAddress
                }
            }
        }
        return fallback
    } catch (_: Exception) {
        return null
    }
}
