package com.example.photolistxw

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.lang.ref.WeakReference
import java.net.Inet4Address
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

/** 局域网共享运行状态 */
data class LanShareState(
    val running: Boolean = false,
    val baseUrl: String? = null,
    val port: Int = 0,
    val pin: String? = null,
    val emulator: Boolean = false,
    val onlineClients: Int = 0,
    val changeTick: Long = 0L,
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
 * 局域网照片共享前台服务：
 * - 保持 HTTP + SSE 服务在后台存活；
 * - 网页端上传 / 删除 / 相册变更后实时通知手机端刷新；
 * - 通知栏显示在线设备数并提供「停止共享」按钮。
 */
class LanShareService : Service() {

    private var server: LanServer? = null

    /** 局域网地址实时监测线程开关：Wi-Fi 断开 / 切换 / 重新分配 IP 后自动刷新访问地址 */
    @Volatile
    private var networkWatcherRunning = false
    private val networkWatchGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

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
        val lan = LanServer(
            store = store,
            context = applicationContext,
            initialPin = pin,
            onPhotosChanged = {
                _state.update { it.copy(changeTick = it.changeTick + 1L) }
            },
            onClientsChanged = { count ->
                _state.update { it.copy(onlineClients = count) }
                if (_state.value.running) updateNotification(_state.value)
            },
        )
        server = lan
        activeServerRef = WeakReference(lan)

        Thread(
            {
                val port = lan.start()
                if (port > 0) {
                    val emu = isEmulatorDevice()
                    val baseUrl = currentBaseUrl(port)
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
                    startNetworkWatcher(port)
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
        networkWatcherRunning = false
        networkWatchGeneration.incrementAndGet()
        unregisterNetworkCallback()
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

    private fun unregisterNetworkCallback() {
        val cb = networkCallback
        networkCallback = null
        if (cb != null) {
            try {
                val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 实时检测当前局域网访问地址（始终取自真实 Wi-Fi/局域网网卡 IPv4，不使用任何写死的地址）：
     * - 注册 ConnectivityManager.NetworkCallback：Wi-Fi 连接、断开、切换、DHCP 重新分配 IP 时毫秒级触发刷新；
     * - 同时每 1 秒轮询一次网卡地址作为兜底，任何 IP 变化都会立即刷新 StateFlow，弹窗地址、二维码与通知栏同步更新；
     * - Wi-Fi 断开时地址回退到其他局域网网卡（如异常情况下），完全没有可用地址时置空并提示「未获取到局域网 IP」。
     */
    private fun startNetworkWatcher(port: Int) {
        networkWatcherRunning = true
        val generation = networkWatchGeneration.incrementAndGet()
        unregisterNetworkCallback()
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = refreshLanUrl(port, generation)
                    override fun onLost(network: Network) = refreshLanUrl(port, generation)
                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                        refreshLanUrl(port, generation)
                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                        refreshLanUrl(port, generation)
                }
                cm.registerDefaultNetworkCallback(cb)
                networkCallback = cb
            }
        } catch (_: Exception) {
        }
        Thread(
            {
                while (networkWatcherRunning && networkWatchGeneration.get() == generation) {
                    refreshLanUrl(port, generation)
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            },
            "LanNetworkWatcher",
        ).apply { isDaemon = true }.start()
    }

    /** 重新读取当前 Wi-Fi IP 并在变化时更新全部界面状态（任意线程调用均可） */
    private fun refreshLanUrl(port: Int, generation: Int) {
        if (generation != networkWatchGeneration.get() || !networkWatcherRunning) return
        try {
            val current = _state.value
            if (!current.running) return
            val latestUrl = currentBaseUrl(port)
            if (current.baseUrl != latestUrl) {
                _state.update { it.copy(baseUrl = latestUrl) }
                updateNotification(_state.value)
            }
        } catch (_: Exception) {
        }
    }

    /** 计算当前可用的访问地址：实时读取 Wi-Fi 网卡 IPv4（模拟器同样显示其真实 Wi-Fi IP），无网络时返回 null */
    private fun currentBaseUrl(port: Int): String? {
        val ip = currentLanIp() ?: return null
        return "http://$ip:$port/"
    }

    /** 优先从当前 Wi-Fi 网络的 LinkProperties 取 IPv4，取不到再回退到网卡遍历 */
    private fun currentLanIp(): String? {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            try {
                val candidates = LinkedHashSet<Network>()
                // 当前活动网络优先
                cm.activeNetwork?.let { candidates.add(it) }
                @Suppress("DEPRECATION")
                cm.allNetworks?.let { candidates.addAll(it) }
                for (n in candidates) {
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) continue
                    val lp = cm.getLinkProperties(n) ?: continue
                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr is Inet4Address && !addr.isLoopbackAddress &&
                            !addr.isLinkLocalAddress && addr.isSiteLocalAddress
                        ) {
                            return addr.hostAddress
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return getLocalIpAddress()
    }

    override fun onDestroy() {
        stopSharing()
        super.onDestroy()
    }

    private fun startAsForeground(notification: Notification) {
        // Android 14 (API 34) 起支持并需要 specialUse 前台服务类型；Android 10~13 使用两参重载
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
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
                description = "保持局域网照片共享服务在后台运行"
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_ID = "lan_share_channel"
        private const val NOTIF_ID = 10086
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
