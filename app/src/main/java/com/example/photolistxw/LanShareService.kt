package com.example.photolistxw

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference
import java.security.SecureRandom

/** 全局共享的 PhotoStore 单例，确保 UI 与前台服务共用同一个缓存与锁 */
object AppStore {
    @Volatile
    private var instance: PhotoStore? = null

    fun get(context: Context): PhotoStore =
        instance ?: synchronized(this) {
            instance ?: PhotoStore(context.applicationContext).also { instance = it }
        }
}

/** 全局共享的 SharedFileStore 单例（纯文本文件/笔记双向在线编辑） */
object AppFiles {
    @Volatile
    private var instance: SharedFileStore? = null

    fun get(context: Context): SharedFileStore =
        instance ?: synchronized(this) {
            instance ?: SharedFileStore(context.applicationContext).also { instance = it }
        }
}

/** 局域网共享运行状态（同时承载实时双向通信数据） */
data class LanShareState(
    val running: Boolean = false,
    val baseUrl: String? = null,
    val port: Int = 0,
    val pin: String? = null,
    val emulator: Boolean = false,
    val onlineClients: Int = 0,
    val changeTick: Long = 0L,
    val filesTick: Long = 0L,
    val messages: List<LanChatMessage> = emptyList(),
    val lastPcMessage: LanChatMessage? = null,
    val error: String? = null,
) {
    /** 含访问码的完整 URL（用于二维码和复制链接一键免输入登录） */
    val accessUrl: String?
        get() {
            val base = baseUrl ?: return null
            return if (!pin.isNullOrEmpty()) "$base?pin=$pin" else base
        }
}

/**
 * 局域网照片共享与双向实时互通前台服务：
 * - 保持 HTTP + SSE 长连接服务在后台存活；
 * - 手机 ↔ 电脑 实时推送相册变更、文件编辑与剪贴板/聊天消息；
 * - 通知栏显示在线设备数并提供「停止共享」按钮。
 */
class LanShareService : Service() {

    private var server: LanServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharing()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_PIN -> {
                val pin = intent.getStringExtra(EXTRA_PIN)?.takeIf { it.isNotBlank() }
                server?.updatePin(pin)
                _state.update { it.copy(pin = pin) }
                if (_state.value.running) updateNotification(_state.value)
                return START_STICKY
            }

            else -> {
                val pin = intent?.getStringExtra(EXTRA_PIN)?.takeIf { it.isNotBlank() }
                startSharing(pin)
                return START_STICKY
            }
        }
    }

    private fun startSharing(pin: String?) {
        startAsForeground(buildNotification("正在启动局域网共享…", null))

        val current = server
        if (current?.isRunning == true) {
            current.updatePin(pin)
            _state.update { it.copy(pin = pin, error = null) }
            updateNotification(_state.value)
            return
        }

        val store = AppStore.get(this)
        val fileStore = AppFiles.get(this)
        val lan = LanServer(
            store = store,
            fileStore = fileStore,
            context = applicationContext,
            initialPin = pin,
            onPhotosChanged = {
                _state.update { it.copy(changeTick = it.changeTick + 1L) }
            },
            onFilesChanged = {
                _state.update { it.copy(filesTick = it.filesTick + 1L) }
            },
            onChatMessage = { msg ->
                _state.update { st ->
                    val updated = (st.messages + msg).takeLast(MAX_MESSAGES)
                    st.copy(
                        messages = updated,
                        lastPcMessage = if (msg.sender == "pc") msg else st.lastPcMessage,
                    )
                }
            },
            onClientsChanged = { count ->
                _state.update { it.copy(onlineClients = count) }
                if (_state.value.running) updateNotification(_state.value)
            },
        ) { _state.value.messages }
        server = lan
        activeServerRef = WeakReference(lan)

        Thread(
            {
                val port = lan.start()
                if (port > 0) {
                    val emu = isEmulatorDevice()
                    val baseUrl = if (emu) "http://127.0.0.1:$port/"
                    else "http://${getLocalIpAddress() ?: "127.0.0.1"}:$port/"
                    val newState = _state.value.copy(
                        running = true,
                        baseUrl = baseUrl,
                        port = port,
                        pin = pin,
                        emulator = emu,
                        onlineClients = 0,
                        error = null,
                    )
                    _state.value = newState
                    updateNotification(newState)
                } else {
                    activeServerRef = null
                    _state.value = _state.value.copy(
                        running = false,
                        onlineClients = 0,
                        error = "启动共享失败，请检查网络",
                    )
                    stopSelf()
                }
            },
            "LanServiceStarter",
        ).apply { isDaemon = true }.start()
    }

    private fun stopSharing() {
        val s = server
        server = null
        activeServerRef = null
        if (s != null) {
            Thread({ s.stop() }, "LanServiceStopper").apply { isDaemon = true }.start()
        }
        _state.update {
            it.copy(running = false, baseUrl = null, port = 0, onlineClients = 0)
        }
    }

    override fun onDestroy() {
        stopSharing()
        super.onDestroy()
    }

    private fun startAsForeground(notification: Notification) {
        startForeground(
            NOTIF_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun updateNotification(st: LanShareState) {
        val title = if (st.running) {
            if (st.onlineClients > 0) "局域网共享中（${st.onlineClients} 台设备在线）"
            else "局域网照片共享运行中"
        } else {
            "局域网照片共享"
        }
        val body = buildString {
            append(st.baseUrl ?: "未获取到地址")
            if (!st.pin.isNullOrEmpty()) append(" · 访问码 ").append(st.pin)
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIF_ID, buildNotification(title, body))
    }

    private fun buildNotification(title: String, text: String?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, LanShareService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_album)
            .setContentTitle(title)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "停止共享", stopPi).build())
        if (!text.isNullOrEmpty()) builder.setContentText(text)
        return builder.build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "局域网照片共享",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持局域网照片共享与双向实时互通服务在后台运行"
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_ID = "lan_share_channel"
        private const val NOTIF_ID = 10086
        private const val MAX_MESSAGES = 200
        private const val ACTION_START = "com.example.photolistxw.action.START_LAN"
        private const val ACTION_STOP = "com.example.photolistxw.action.STOP_LAN"
        private const val ACTION_UPDATE_PIN = "com.example.photolistxw.action.UPDATE_PIN"
        private const val EXTRA_PIN = "extra_pin"

        private val _state = MutableStateFlow(LanShareState())
        val state: StateFlow<LanShareState> = _state.asStateFlow()

        // 使用 WeakReference 避免静态字段长期持有 LanServer 引用
        @Volatile
        private var activeServerRef: WeakReference<LanServer>? = null

        fun generatePin(): String = "%06d".format(SecureRandom().nextInt(1_000_000))

        /** 手机端变更相册/照片后调用：实时推送 SSE 给所有已连接的电脑浏览器 */
        fun notifyMediaChanged() {
            activeServerRef?.get()?.broadcastEvent("media", "{\"reason\":\"phone\"}")
        }

        /** 手机端修改共享文本文件后调用：实时推送 SSE 给所有已连接的电脑浏览器 */
        fun notifyFilesChanged() {
            _state.update { it.copy(filesTick = it.filesTick + 1L) }
            activeServerRef?.get()?.broadcastEvent("files", "{\"reason\":\"phone\"}")
        }

        /** 手机端发送一条消息/剪贴板给所有已连接的电脑浏览器 */
        fun sendPhoneMessage(text: String) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            val msg = LanChatMessage(sender = "phone", text = clean)
            _state.update { st ->
                st.copy(messages = (st.messages + msg).takeLast(MAX_MESSAGES))
            }
            activeServerRef?.get()?.broadcastChatMessage(msg)
        }

        fun clearMessages() {
            _state.update { it.copy(messages = emptyList(), lastPcMessage = null) }
            activeServerRef?.get()?.broadcastEvent("chat_clear", "{}")
        }

        fun start(context: Context, pin: String?) {
            val intent = Intent(context, LanShareService::class.java).apply {
                action = ACTION_START
                if (!pin.isNullOrEmpty()) putExtra(EXTRA_PIN, pin)
            }
            context.startForegroundService(intent)
        }

        fun updatePin(context: Context, pin: String?) {
            if (!_state.value.running) return
            val intent = Intent(context, LanShareService::class.java).apply {
                action = ACTION_UPDATE_PIN
                putExtra(EXTRA_PIN, pin ?: "")
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LanShareService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}

/** 是否运行在 Android 模拟器里（模拟器内网 IP 电脑访问不到，需要 adb forward 走 127.0.0.1） */
fun isEmulatorDevice(): Boolean {
    val fp = Build.FINGERPRINT ?: ""
    return fp.startsWith("generic") ||
        fp.contains("emulator", ignoreCase = true) ||
        Build.MODEL.contains("sdk_gphone", ignoreCase = true) ||
        Build.HARDWARE.contains("ranchu", ignoreCase = true) ||
        Build.HARDWARE.contains("goldfish", ignoreCase = true) ||
        Build.PRODUCT.contains("sdk_", ignoreCase = true)
}
