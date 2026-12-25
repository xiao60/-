package com.example.photolistxw

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.photolistxw.ui.theme.PhotoListXWTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val THUMB_SIZE = 400      // 网格缩略图解码尺寸（像素）
private const val FULL_SIZE = 2048      // 大图查看解码尺寸（像素）
private const val PERM_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"   // Android 16+ 本地网络权限
private const val PERM_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"       // 通知权限（前台服务通知栏）

/**
 * Photo-ListXW 本地相册与局域网双向互通应用模块总览（包 com.example.photolistxw）：
 * - [MainActivity]    Compose UI（照片时间线 / 图集 / 收藏 / 全屏查看器 / 管理与互通弹窗）
 * - [PhotoStore]      图片与视频存储、LruCache 缩放解码、回收站、SHA-256 去重、自定义相册、重命名、EXIF、系统相册导出
 * - [SharedFileStore] 共享纯文本文件仓库（手机与电脑网页双端在线编辑）
 * - [LanShareService] 前台服务与全局状态流（后台保活、在线设备数、消息/文件变更通知）
 * - [LanServer]       轻量 HTTP + SSE 服务（Range 视频播放、Canvas 修图、PIN 鉴权、ZIP 流式打包、实时推送）
 * - [QrCode]          纯 Kotlin 二维码生成器（无第三方依赖）
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PhotoListXWTheme {
                PhotoListXWApp()
            }
        }
    }
}

/** 底部三个按钮：照片（首页，右上角可上传） / 图集 / 收藏 */
enum class AppDestinations(
    val label: String,
    val icon: Int,
) {
    ALBUM("照片", R.drawable.home_7_fill),
    COLLECTIONS("图集", R.drawable.ic_album),
    FAVORITES("收藏", R.drawable.chat_upload_line),
}

/** 全局弹窗统一圆角 */
private val PhotoListXWDialogShape = RoundedCornerShape(26.dp)

/**
 * 底部导航栏：选中项使用胶囊指示底色 + 主色图标文字，未选中项为柔和灰，整体更轻盈。
 */
@Composable
private fun PhotoListXWBottomBar(
    current: AppDestinations,
    onSelect: (AppDestinations) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(
            thickness = 0.6.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppDestinations.entries.forEach { destination ->
                val selected = destination == current
                val tint by animateColorAsState(
                    targetValue = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "navTint"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onSelect(destination) }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .width(54.dp)
                            .height(30.dp)
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer
                                else Color.Transparent
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(destination.icon),
                            contentDescription = destination.label,
                            tint = tint,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = destination.label,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = tint
                    )
                }
            }
        }
    }
}

/** 查看大图时需要的数据：当前图片列表 + 起始下标 */
private data class ViewerState(val names: List<String>, val index: Int)

/** 时间线分组：一个分组可以是单天（今天 / 昨天 / 12月24日），也可以是连续多天（2026年12月23日至25日） */
private data class PhotoGroup(val title: String, val photos: List<PhotoItem>)

@Composable
fun PhotoListXWApp() {
    val context = LocalContext.current
    val store = remember { AppStore.get(context) }
    val scope = rememberCoroutineScope()

    var currentDestination by rememberSaveable { mutableStateOf(AppDestinations.ALBUM) }
    var photos by remember { mutableStateOf(store.listPhotos()) }
    var favorites by remember { mutableStateOf(store.loadFavorites()) }
    var customAlbums by remember { mutableStateOf(store.listAlbums()) }
    var photoAlbumMap by remember { mutableStateOf(store.loadPhotoAlbumMap()) }
    var trashItems by remember { mutableStateOf(store.listTrash()) }
    var importing by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<ViewerState?>(null) }
    var gridColumns by rememberSaveable { mutableIntStateOf(5) }
    var newestFirst by rememberSaveable { mutableStateOf(true) }

    // 弹窗开关
    var showLanDialog by remember { mutableStateOf(false) }
    var showCommDialog by remember { mutableStateOf(false) }
    var showTrashDialog by remember { mutableStateOf(false) }
    var showDupDialog by remember { mutableStateOf(false) }
    var pinEnabled by rememberSaveable { mutableStateOf(false) }
    var draftPin by rememberSaveable { mutableStateOf(LanShareService.generatePin()) }

    // 局域网共享前台服务状态
    val lanState by LanShareService.state.collectAsState()
    val fileStore = remember { AppFiles.get(context) }

    fun refreshAll(pushToPc: Boolean = false) {
        photos = store.listPhotos()
        favorites = store.loadFavorites()
        customAlbums = store.listAlbums()
        photoAlbumMap = store.loadPhotoAlbumMap()
        trashItems = store.listTrash()
        if (pushToPc) LanShareService.notifyMediaChanged()
    }

    // 网页端上传 / 删除 / 收藏 / 改名 / 编辑图片 / 相册变更后自动同步 UI
    LaunchedEffect(lanState.changeTick) {
        if (lanState.changeTick > 0L) {
            refreshAll(pushToPc = false)
        }
    }

    // 收到电脑端实时消息时弹出提示
    LaunchedEffect(lanState.lastPcMessage?.id) {
        val msg = lanState.lastPcMessage
        if (msg != null && !showCommDialog) {
            val preview = if (msg.text.length > 28) msg.text.take(28) + "…" else msg.text
            Toast.makeText(context, "收到电脑消息：$preview", Toast.LENGTH_SHORT).show()
        }
    }

    // 同步前台服务启动失败提示
    LaunchedEffect(lanState.error) {
        lanState.error?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    // 系统相册选择器（支持图片和视频，无需存储权限）
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            importing = true
            scope.launch {
                val res = withContext(Dispatchers.IO) { store.importPhotos(uris, skipDuplicates = true) }
                refreshAll(pushToPc = res.imported > 0)
                importing = false
                val msg = when {
                    res.imported > 0 && res.skippedDuplicates > 0 ->
                        "已导入 ${res.imported} 项，跳过 ${res.skippedDuplicates} 个重复文件"
                    res.imported > 0 -> "已导入 ${res.imported} 项"
                    res.skippedDuplicates > 0 -> "所选 ${res.skippedDuplicates} 项均已存在，已跳过"
                    else -> "导入失败，请重试"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                if (res.imported > 0) currentDestination = AppDestinations.ALBUM
            }
        }
    }

    fun openPicker() {
        picker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        )
    }

    // 在大图查看器里移入回收站（软删除）
    fun trashPhoto(name: String) {
        scope.launch {
            withContext(Dispatchers.IO) { store.trashPhotos(listOf(name)) }
            refreshAll(pushToPc = true)
            val vs = viewer
            if (vs != null) {
                val remaining = vs.names.filter { it != name }
                viewer = if (remaining.isEmpty()) null else ViewerState(remaining, vs.index.coerceAtMost(remaining.lastIndex))
            }
            Toast.makeText(context, "已移入回收站（30 天内可恢复）", Toast.LENGTH_SHORT).show()
        }
    }

    fun startLanService() {
        LanShareService.start(context, if (pinEnabled) draftPin else null)
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // 无论是否允许通知权限，均继续启动服务
        startLanService()
    }

    val lanPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(PERM_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { notifPermLauncher.launch(PERM_NOTIFICATIONS) }.onFailure { startLanService() }
            } else {
                startLanService()
            }
        } else {
            Toast.makeText(context, "没有「本地网络」权限，同一 WiFi 的设备无法访问，请在系统设置里允许", Toast.LENGTH_LONG).show()
        }
    }

    fun toggleLan(enable: Boolean) {
        if (enable) {
            if (lanState.running) return
            if (context.checkSelfPermission(PERM_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                runCatching { lanPermLauncher.launch(PERM_LOCAL_NETWORK) }.onFailure { startLanService() }
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(PERM_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { notifPermLauncher.launch(PERM_NOTIFICATIONS) }.onFailure { startLanService() }
                return
            }
            startLanService()
        } else {
            LanShareService.stop(context)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            PhotoListXWBottomBar(
                current = currentDestination,
                onSelect = { currentDestination = it }
            )
        }
    ) { innerPadding ->
        Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (currentDestination) {
                    AppDestinations.ALBUM -> AlbumScreen(
                        store = store,
                        photos = photos,
                        favorites = favorites,
                        customAlbums = customAlbums,
                        trashCount = trashItems.size,
                        gridColumns = gridColumns,
                        newestFirst = newestFirst,
                        onColumnsChange = { gridColumns = it },
                        onSortChange = { newestFirst = it },
                        onOpen = { names, index -> viewer = ViewerState(names, index) },
                        onUploadClick = { openPicker() },
                        onPhotosChanged = { refreshAll(pushToPc = true) },
                        onLanShare = { showLanDialog = true },
                        onOpenComm = { showCommDialog = true },
                        onOpenTrash = {
                            trashItems = store.listTrash()
                            showTrashDialog = true
                        },
                        onOpenDuplicates = { showDupDialog = true }
                    )

                    AppDestinations.COLLECTIONS -> CollectionsScreen(
                        store = store,
                        photos = photos,
                        favorites = favorites,
                        customAlbums = customAlbums,
                        photoAlbumMap = photoAlbumMap,
                        trashCount = trashItems.size,
                        onOpen = { names, index -> viewer = ViewerState(names, index) },
                        onUploadClick = { openPicker() },
                        onOpenTrash = {
                            trashItems = store.listTrash()
                            showTrashDialog = true
                        },
                        onAlbumsChanged = { refreshAll(pushToPc = true) }
                    )

                    AppDestinations.FAVORITES -> {
                        val favoritePhotos = photos.filter { it.name in favorites }
                        FavoriteScreen(
                            store = store,
                            favoritePhotos = favoritePhotos,
                            favorites = favorites,
                            gridColumns = gridColumns,
                            onOpen = { names, index -> viewer = ViewerState(names, index) },
                            onGoAlbum = { currentDestination = AppDestinations.ALBUM }
                        )
                    }
                }
        }
    }

    // 全屏查看大图 / 视频
    viewer?.let { state ->
        PhotoViewer(
            store = store,
            names = state.names,
            startIndex = state.index,
            favorites = favorites,
            customAlbums = customAlbums,
            onToggleFavorite = { name ->
                favorites = store.toggleFavorite(name)
                LanShareService.notifyMediaChanged()
            },
            onDelete = { name -> trashPhoto(name) },
            onRenamed = { oldName, newName ->
                refreshAll(pushToPc = true)
                val vs = viewer
                if (vs != null) {
                    viewer = vs.copy(names = vs.names.map { if (it == oldName) newName else it })
                }
            },
            onAlbumChanged = { refreshAll(pushToPc = true) },
            onClose = { viewer = null }
        )
    }

    // 上传中提示
    if (importing) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = {},
            title = { Text("正在导入…") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("正在校验去重并保存到相册")
                }
            },
            confirmButton = {}
        )
    }

    // 同一 WiFi 访问照片（含二维码 + 访问口令 + 在线设备数）
    if (showLanDialog) {
        LanShareDialog(
            lanState = lanState,
            photoCount = photos.size,
            pinEnabled = pinEnabled,
            draftPin = draftPin,
            onPinToggle = { enabled ->
                pinEnabled = enabled
                if (enabled && draftPin.isEmpty()) draftPin = LanShareService.generatePin()
                if (lanState.running) LanShareService.updatePin(context, if (enabled) draftPin else null)
            },
            onRegeneratePin = {
                draftPin = LanShareService.generatePin()
                if (lanState.running && pinEnabled) LanShareService.updatePin(context, draftPin)
            },
            onOpenComm = {
                showLanDialog = false
                showCommDialog = true
            },
            onToggle = { enable -> toggleLan(enable) },
            onDismiss = { showLanDialog = false }
        )
    }

    // 手机 ↔ 电脑 实时互通（消息/剪贴板 + 共享文本文件在线编辑）
    if (showCommDialog) {
        LanCommDialog(
            lanState = lanState,
            fileStore = fileStore,
            onDismiss = { showCommDialog = false }
        )
    }

    // 回收站弹窗
    if (showTrashDialog) {
        TrashDialog(
            items = trashItems,
            onRestore = { name ->
                scope.launch {
                    withContext(Dispatchers.IO) { store.restoreFromTrash(listOf(name)) }
                    refreshAll(pushToPc = true)
                    Toast.makeText(context, "已恢复", Toast.LENGTH_SHORT).show()
                }
            },
            onDeleteForever = { name ->
                scope.launch {
                    withContext(Dispatchers.IO) { store.deleteTrashPermanently(listOf(name)) }
                    refreshAll(pushToPc = true)
                    Toast.makeText(context, "已彻底删除", Toast.LENGTH_SHORT).show()
                }
            },
            onEmpty = {
                scope.launch {
                    val count = withContext(Dispatchers.IO) { store.emptyTrash() }
                    refreshAll(pushToPc = true)
                    Toast.makeText(context, "已清空 $count 项", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { showTrashDialog = false }
        )
    }

    // 查重清理弹窗
    if (showDupDialog) {
        DuplicatesDialog(
            store = store,
            onCleaned = { removed ->
                refreshAll(pushToPc = true)
                Toast.makeText(context, "已将 $removed 个重复文件移入回收站", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { showDupDialog = false }
        )
    }
}

// ==================== 照片页（OPPO 相册风格：大标题 + 搜索 + 更多 + 时间线分组） ====================

@Composable
private fun AlbumScreen(
    store: PhotoStore,
    photos: List<PhotoItem>,
    favorites: Set<String>,
    customAlbums: List<CustomAlbum>,
    trashCount: Int,
    gridColumns: Int,
    newestFirst: Boolean,
    onColumnsChange: (Int) -> Unit,
    onSortChange: (Boolean) -> Unit,
    onOpen: (names: List<String>, index: Int) -> Unit,
    onUploadClick: () -> Unit,
    onPhotosChanged: () -> Unit,
    onLanShare: () -> Unit,
    onOpenComm: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenDuplicates: () -> Unit,
) {
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showMoveAlbum by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val filtered = remember(photos, favorites, query) {
        val q = query.trim()
        if (q.isEmpty()) photos
        else photos.filter { matchesQuery(it, it.name in favorites, q) }
    }

    val groups = remember(filtered, newestFirst) {
        val base = filtered.sortedByDescending { it.dateMillis }
        val g = buildPhotoGroups(base)
        if (newestFirst) g else g.reversed().map { it.copy(photos = it.photos.reversed()) }
    }
    val displayNames = remember(groups) { groups.flatMap { g -> g.photos.map { it.name } } }

    Column(modifier = Modifier.fillMaxSize()) {
        when {
            searchActive -> SearchBar(
                query = query,
                onQueryChange = { query = it },
                onCancel = { searchActive = false; query = "" }
            )

            selecting -> SelectionTopBar(
                count = selected.size,
                onCancel = { selecting = false; selected = emptySet() }
            )

            else -> PhotoTopBar(
                photoCount = photos.size,
                newestFirst = newestFirst,
                onSortChange = onSortChange,
                columns = gridColumns,
                onColumnsChange = onColumnsChange,
                trashCount = trashCount,
                onSearch = { searchActive = true },
                onUpload = onUploadClick,
                onSelectMode = { selecting = true; selected = emptySet() },
                onLanShare = onLanShare,
                onOpenComm = onOpenComm,
                onOpenTrash = onOpenTrash,
                onOpenDuplicates = onOpenDuplicates
            )
        }

        if (searchActive && query.isNotBlank()) {
            Text(
                text = "找到 ${filtered.size} 项相关媒体",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, bottom = 4.dp)
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            when {
                photos.isEmpty() -> EmptyHint(
                    title = "还没有图片或视频",
                    subtitle = "点击右上角的上传按钮，从系统相册选择照片或视频导入",
                    actionText = "选择媒体导入",
                    onAction = onUploadClick
                )

                filtered.isEmpty() -> EmptyHint(
                    title = "没有找到相关内容",
                    subtitle = "换个关键词试试，例如「12月」「今天」「收藏」",
                    actionText = "清除搜索",
                    onAction = { query = "" }
                )

                else -> PhotoTimelineGrid(
                    store = store,
                    groups = groups,
                    columns = gridColumns,
                    favorites = favorites,
                    selecting = selecting,
                    selected = selected,
                    onPhotoClick = { name ->
                        if (selecting) {
                            selected = if (name in selected) selected - name else selected + name
                        } else {
                            val idx = displayNames.indexOf(name)
                            if (idx >= 0) onOpen(displayNames, idx)
                        }
                    },
                    onPhotoLongClick = { name ->
                        if (!selecting) {
                            selecting = true
                            selected = setOf(name)
                        } else {
                            selected = if (name in selected) selected - name else selected + name
                        }
                    }
                )
            }
        }

        if (selecting) {
            val allSelected = filtered.isNotEmpty() && selected.size == filtered.size
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = {
                    selected = if (allSelected) emptySet() else filtered.map { it.name }.toSet()
                }) {
                    Text(if (allSelected) "取消全选" else "全选")
                }
                if (customAlbums.isNotEmpty()) {
                    TextButton(
                        enabled = selected.isNotEmpty(),
                        onClick = { showMoveAlbum = true }
                    ) {
                        Text("移到相册")
                    }
                }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { confirmDelete = true },
                    enabled = selected.isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(if (selected.isEmpty()) "删除" else "删除 (${selected.size})")
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = { confirmDelete = false },
            title = { Text("移入回收站") },
            text = { Text("确定把选中的 ${selected.size} 项移入回收站吗？30 天内可随时恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val toDelete = selected.toSet()
                    val count = toDelete.size
                    scope.launch {
                        withContext(Dispatchers.IO) { store.trashPhotos(toDelete) }
                        selected = emptySet()
                        selecting = false
                        onPhotosChanged()
                        Toast.makeText(context, "已移入回收站 $count 项", Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Text("移入回收站", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            }
        )
    }

    if (showMoveAlbum) {
        AlbumPickerDialog(
            albums = customAlbums,
            currentAlbumId = null,
            onPick = { albumId ->
                showMoveAlbum = false
                val target = selected.toSet()
                scope.launch {
                    withContext(Dispatchers.IO) { store.setPhotosAlbum(target, albumId) }
                    selected = emptySet()
                    selecting = false
                    onPhotosChanged()
                    Toast.makeText(context, "已更新相册归属", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { showMoveAlbum = false }
        )
    }
}

/** OPPO 相册风格顶栏：大标题「照片」+ 右侧圆形搜索 / 上传 / 更多按钮 */
@Composable
private fun PhotoTopBar(
    photoCount: Int,
    newestFirst: Boolean,
    onSortChange: (Boolean) -> Unit,
    columns: Int,
    onColumnsChange: (Int) -> Unit,
    trashCount: Int,
    onSearch: () -> Unit,
    onUpload: () -> Unit,
    onSelectMode: () -> Unit,
    onLanShare: () -> Unit,
    onOpenComm: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenDuplicates: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "照片",
                fontSize = 30.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = if (photoCount > 0) "共 $photoCount 项媒体" else "还没有媒体，点右侧上传",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        CircleIconButton(R.drawable.ic_search, "搜索", onSearch)
        Spacer(Modifier.width(8.dp))
        CircleIconButton(R.drawable.chat_upload_fill, "上传照片或视频", onUpload)
        Spacer(Modifier.width(8.dp))
        Box {
            CircleIconButton(R.drawable.ic_more_vert, "更多") { menuOpen = true }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("同一 WiFi 访问照片") },
                    onClick = { menuOpen = false; onLanShare() }
                )
                DropdownMenuItem(
                    text = { Text("手机↔电脑互通（消息/文件）") },
                    onClick = { menuOpen = false; onOpenComm() }
                )
                DropdownMenuItem(
                    text = { Text("查重清理（SHA-256）") },
                    onClick = { menuOpen = false; onOpenDuplicates() }
                )
                DropdownMenuItem(
                    text = { Text(if (trashCount > 0) "回收站 ($trashCount)" else "回收站") },
                    onClick = { menuOpen = false; onOpenTrash() }
                )
                DropdownMenuItem(
                    text = { Text("多选管理") },
                    onClick = { menuOpen = false; onSelectMode() }
                )
                DropdownMenuItem(
                    text = { Text(if (newestFirst) "✓ 最新在前" else "最新在前") },
                    onClick = { menuOpen = false; onSortChange(true) }
                )
                DropdownMenuItem(
                    text = { Text(if (!newestFirst) "✓ 最旧在前" else "最旧在前") },
                    onClick = { menuOpen = false; onSortChange(false) }
                )
                DropdownMenuItem(
                    text = { Text(if (columns == 5) "✓ 5 列网格" else "5 列网格") },
                    onClick = { menuOpen = false; onColumnsChange(5) }
                )
                DropdownMenuItem(
                    text = { Text(if (columns == 4) "✓ 4 列网格" else "4 列网格") },
                    onClick = { menuOpen = false; onColumnsChange(4) }
                )
            }
        }
    }
}

@Composable
private fun CircleIconButton(iconRes: Int, contentDescription: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(21.dp)
        )
    }
}

@Composable
private fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onCancel: () -> Unit,
    placeholder: String = "搜索日期、月份或「收藏」",
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                    textStyle = TextStyle(
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant)
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Text("×", color = MaterialTheme.colorScheme.surface, fontSize = 12.sp)
                }
            }
        }
        TextButton(onClick = onCancel) { Text("取消") }
    }
}

@Composable
private fun SelectionTopBar(count: Int, onCancel: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "已选 $count 项",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onCancel) { Text("取消") }
    }
}

/** 「同一 WiFi 访问照片」弹窗：显示访问地址，一键开启 / 关闭局域网共享 */
@Composable
private fun LanShareDialog(
    lanState: LanShareState,
    photoCount: Int,
    pinEnabled: Boolean,
    draftPin: String,
    onPinToggle: (Boolean) -> Unit,
    onRegeneratePin: () -> Unit,
    onOpenComm: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val running = lanState.running
    val url = lanState.accessUrl
    val port = lanState.port
    val qrBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = url, key2 = running) {
        value = if (running && url != null && !lanState.emulator) {
            withContext(Dispatchers.Default) { QrCode.toBitmap(url, 420)?.asImageBitmap() }
        } else {
            null
        }
    }

    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = { Text("同一 WiFi 访问照片") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (running) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(
                                if (running) MaterialTheme.colorScheme.secondary
                                else MaterialTheme.colorScheme.outline
                            )
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (running) "共享已开启 · 在线设备 ${lanState.onlineClients}" else "共享未开启",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (running) MaterialTheme.colorScheme.onSecondaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(12.dp))

                // 访问口令设置
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启用访问口令保护", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        Text("防止同网段陌生人访问或删除", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = pinEnabled, onCheckedChange = onPinToggle)
                }
                if (pinEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "访问码：$draftPin",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRegeneratePin) { Text("换一个") }
                    }
                }
                Spacer(Modifier.height(6.dp))

                if (running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = lanState.baseUrl ?: "未获取到局域网 IP，请检查 WiFi",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        if (url != null) {
                            TextButton(
                                onClick = {
                                    copyToClipboard(
                                        context = context,
                                        text = url,
                                        toastMessage = if (pinEnabled) "已复制含访问码的链接" else "已复制访问地址",
                                    )
                                },
                            ) {
                                Text("复制")
                            }
                        }
                    }

                    // 扫码直达二维码
                    qrBitmap?.let { bmp ->
                        Spacer(Modifier.height(10.dp))
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color.White)
                                    .border(
                                        1.dp,
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                        RoundedCornerShape(20.dp)
                                    )
                                    .padding(10.dp)
                            ) {
                                Image(
                                    bitmap = bmp,
                                    contentDescription = "扫码访问二维码",
                                    modifier = Modifier.size(160.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = if (pinEnabled) "扫码直达（自动填入访问码）" else "另一台手机扫码即可打开",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(Modifier.height(6.dp))
                    if (lanState.emulator) {
                        val effectivePort = if (port > 0) port else 8080
                        Text(
                            text = "检测到模拟器，请先在电脑执行端口转发：",
                            fontSize = 12.sp
                        )
                        Text(
                            text = "adb forward tcp:$effectivePort tcp:$effectivePort",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "电脑浏览器打开 ${url ?: "http://127.0.0.1:$effectivePort/"}",
                            fontSize = 12.sp
                        )
                    } else {
                        Text(
                            text = "当前共 $photoCount 项。电脑浏览器支持图片在线编辑、共享文本文件编辑、实时双向消息/剪贴板同步。",
                            fontSize = 12.sp
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = onOpenComm) {
                        Text("打开双向消息与共享文件 →")
                    }
                    Text(
                        text = "提示：切到后台后服务仍会保持运行，可在通知栏随时点击「停止共享」。",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = "开启后将在后台前台服务中运行：支持二维码扫码、口令保护、图片在线编辑、文本文件在线编辑与实时双向消息同步（当前 $photoCount 项）。",
                        fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onToggle(!running) },
                shape = RoundedCornerShape(50),
                colors = if (running) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Text(if (running) "关闭共享" else "开启共享")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("收起") }
        }
    )
}

// ==================== 图集页（OPPO 相册风格：置顶 + 更多图集 + 图集详情） ====================

/** 一个图集：最近项目 / 收藏 / 按上传日期自动生成的图集 */
private data class PhotoAlbum(
    val id: String,
    val name: String,
    val photos: List<PhotoItem>,
)

@Composable
private fun CollectionsScreen(
    store: PhotoStore,
    photos: List<PhotoItem>,
    favorites: Set<String>,
    customAlbums: List<CustomAlbum>,
    photoAlbumMap: Map<String, String>,
    trashCount: Int,
    onOpen: (names: List<String>, index: Int) -> Unit,
    onUploadClick: () -> Unit,
    onOpenTrash: () -> Unit,
    onAlbumsChanged: () -> Unit,
) {
    val context = LocalContext.current
    var openedAlbumId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchActive by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var newestFirst by rememberSaveable { mutableStateOf(true) }
    var showCreateAlbum by remember { mutableStateOf(false) }
    var newAlbumName by remember { mutableStateOf("") }

    val sortedPhotos = remember(photos) { photos.sortedByDescending { it.dateMillis } }

    val resolveAlbum: (String) -> PhotoAlbum? = { id ->
        when {
            id == "recent" -> PhotoAlbum("recent", "最近项目", sortedPhotos)
            id == "fav" -> PhotoAlbum("fav", "收藏", sortedPhotos.filter { it.name in favorites })
            id == "video" -> PhotoAlbum("video", "视频", sortedPhotos.filter { store.isVideo(it.name) })
            id.startsWith("custom:") -> {
                val cid = id.removePrefix("custom:")
                val ca = customAlbums.firstOrNull { it.id == cid }
                if (ca == null) null else {
                    PhotoAlbum(id, ca.name, sortedPhotos.filter { photoAlbumMap[it.name] == cid })
                }
            }
            id.startsWith("date:") -> {
                val date = runCatching { LocalDate.parse(id.removePrefix("date:")) }.getOrNull()
                if (date == null) null else {
                    val list = sortedPhotos.filter {
                        Instant.ofEpochMilli(it.dateMillis).atZone(ZoneId.systemDefault()).toLocalDate() == date
                    }
                    PhotoAlbum(id, dateSectionTitle(date, date), list)
                }
            }
            else -> null
        }
    }

    val opened = openedAlbumId?.let(resolveAlbum)
    if (opened != null) {
        val customId = if (opened.id.startsWith("custom:")) opened.id.removePrefix("custom:") else null
        AlbumDetailScreen(
            store = store,
            album = opened,
            favorites = favorites,
            isCustom = customId != null,
            onRenameAlbum = { newName ->
                if (customId != null && store.renameAlbum(customId, newName)) {
                    onAlbumsChanged()
                    Toast.makeText(context, "已重命名相册", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "重命名失败", Toast.LENGTH_SHORT).show()
                }
            },
            onDeleteAlbum = {
                if (customId != null && store.deleteAlbum(customId)) {
                    openedAlbumId = null
                    onAlbumsChanged()
                    Toast.makeText(context, "已删除相册（照片已保留）", Toast.LENGTH_SHORT).show()
                }
            },
            onBack = { openedAlbumId = null },
            onOpen = onOpen,
            onUploadClick = onUploadClick,
            onOpenRecent = { openedAlbumId = "recent" }
        )
        return
    }

    val pinnedAlbums = remember(sortedPhotos, favorites) {
        listOf(
            PhotoAlbum("recent", "最近项目", sortedPhotos),
            PhotoAlbum("fav", "收藏", sortedPhotos.filter { it.name in favorites }),
            PhotoAlbum("video", "视频", sortedPhotos.filter { store.isVideo(it.name) }),
        )
    }
    val customAlbumCards = remember(sortedPhotos, customAlbums, photoAlbumMap) {
        customAlbums.map { ca ->
            PhotoAlbum("custom:${ca.id}", ca.name, sortedPhotos.filter { photoAlbumMap[it.name] == ca.id })
        }
    }
    val dateAlbums = remember(sortedPhotos, newestFirst) { buildDateAlbums(sortedPhotos, newestFirst) }

    val q = query.trim()
    val shownPinned = if (q.isEmpty()) pinnedAlbums else pinnedAlbums.filter { it.name.contains(q, ignoreCase = true) }
    val shownCustom = if (q.isEmpty()) customAlbumCards else customAlbumCards.filter { it.name.contains(q, ignoreCase = true) }
    val shownDates = if (q.isEmpty()) dateAlbums else dateAlbums.filter { it.name.contains(q, ignoreCase = true) }

    Column(modifier = Modifier.fillMaxSize()) {
        if (searchActive) {
            SearchBar(
                query = query,
                onQueryChange = { query = it },
                onCancel = { searchActive = false; query = "" },
                placeholder = "搜索图集名称"
            )
        } else {
            CollectionsTopBar(
                newestFirst = newestFirst,
                onSortChange = { newestFirst = it },
                onSearch = { searchActive = true }
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            item(key = "h_pinned", span = { GridItemSpan(maxLineSpan) }) {
                CollectionsSectionHeader("置顶")
            }
            itemsIndexed(shownPinned, key = { _, a -> a.id }) { _, album ->
                AlbumCard(store, album) { openedAlbumId = album.id }
            }
            item(key = "h_custom", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("自定义相册", fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { newAlbumName = ""; showCreateAlbum = true }) {
                        Text("+ 新建")
                    }
                    TextButton(onClick = onOpenTrash) {
                        Text(if (trashCount > 0) "回收站($trashCount)" else "回收站")
                    }
                }
            }
            if (shownCustom.isEmpty()) {
                item(key = "custom_empty", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = "点击「+ 新建」创建相册，网页端与手机端实时同步",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                itemsIndexed(shownCustom, key = { _, a -> a.id }) { _, album ->
                    AlbumCard(store, album) { openedAlbumId = album.id }
                }
            }
            item(key = "h_more", span = { GridItemSpan(maxLineSpan) }) {
                CollectionsSectionHeader("按日期")
            }
            if (shownDates.isEmpty()) {
                item(key = "more_empty", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = if (q.isEmpty()) "上传媒体后会自动按日期生成图集" else "没有匹配的日期图集",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
            itemsIndexed(shownDates, key = { _, a -> a.id }) { _, album ->
                AlbumCard(store, album) { openedAlbumId = album.id }
            }
        }
    }

    if (showCreateAlbum) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = { showCreateAlbum = false },
            title = { Text("新建相册") },
            text = {
                OutlinedTextField(
                    value = newAlbumName,
                    onValueChange = { newAlbumName = it },
                    label = { Text("相册名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val created = store.createAlbum(newAlbumName)
                    if (created != null) {
                        showCreateAlbum = false
                        onAlbumsChanged()
                        Toast.makeText(context, "已创建相册「${created.name}」", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "名称为空或已存在", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateAlbum = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun CollectionsTopBar(newestFirst: Boolean, onSortChange: (Boolean) -> Unit, onSearch: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "图集",
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f)
        )
        CircleIconButton(R.drawable.ic_search, "搜索图集", onSearch)
        Spacer(Modifier.width(8.dp))
        Box {
            CircleIconButton(R.drawable.ic_more_vert, "更多") { menuOpen = true }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(if (newestFirst) "✓ 最新图集在前" else "最新图集在前") },
                    onClick = { menuOpen = false; onSortChange(true) }
                )
                DropdownMenuItem(
                    text = { Text(if (!newestFirst) "✓ 最旧图集在前" else "最旧图集在前") },
                    onClick = { menuOpen = false; onSortChange(false) }
                )
            }
        }
    }
}

@Composable
private fun CollectionsSectionHeader(title: String) {
    Text(
        text = title,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
    )
}

/** 图集卡片：圆角方形封面 + 名称 + 数量 */
@Composable
private fun AlbumCard(store: PhotoStore, album: PhotoAlbum, onClick: () -> Unit) {
    Column(
        modifier = Modifier.clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val cover = album.photos.firstOrNull()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (cover != null) {
                AlbumCover(store, cover.name)
            } else {
                Icon(
                    painter = painterResource(if (album.id == "fav") R.drawable.ic_favorite_border else R.drawable.ic_album),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(44.dp)
                )
            }
            if (album.photos.isNotEmpty()) {
                Text(
                    text = album.photos.size.toString(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color(0xB3000000))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = album.name,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun AlbumCover(store: PhotoStore, name: String) {
    key(name) {
        val bitmap by produceState(initialValue = store.getCached(name, THUMB_SIZE)?.asImageBitmap()) {
            if (value == null) {
                value = withContext(Dispatchers.IO) { store.loadBitmap(name, THUMB_SIZE) }?.asImageBitmap()
            }
        }
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        }
    }
}

/** 图集详情：返回 + 图集名 + 照片网格，点图看大图 */
@Composable
private fun AlbumDetailScreen(
    store: PhotoStore,
    album: PhotoAlbum,
    favorites: Set<String>,
    isCustom: Boolean,
    onRenameAlbum: (String) -> Unit,
    onDeleteAlbum: () -> Unit,
    onBack: () -> Unit,
    onOpen: (names: List<String>, index: Int) -> Unit,
    onUploadClick: () -> Unit,
    onOpenRecent: () -> Unit,
) {
    val names = remember(album.photos) { album.photos.map { it.name } }
    var menuOpen by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf(album.name) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircleIconButton(R.drawable.ic_arrow_back, "返回", onBack)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(album.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("${album.photos.size} 项媒体", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isCustom) {
                Box {
                    CircleIconButton(R.drawable.ic_more_vert, "相册选项") { menuOpen = true }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("重命名相册") },
                            onClick = { menuOpen = false; renameText = album.name; showRename = true }
                        )
                        DropdownMenuItem(
                            text = { Text("删除相册（保留照片）", color = MaterialTheme.colorScheme.error) },
                            onClick = { menuOpen = false; onDeleteAlbum() }
                        )
                    }
                }
            }
        }
        if (album.photos.isEmpty()) {
            val isFav = album.id == "fav"
            EmptyHint(
                title = if (isFav) "还没有收藏的内容" else "这个图集是空的",
                subtitle = if (isFav) "在查看大图时点「收藏」加入这里" else "可在照片多选或详情中将媒体移入此相册",
                actionText = if (isFav) "看看全部照片" else "上传媒体",
                onAction = if (isFav) onOpenRecent else onUploadClick
            )
        } else {
            PhotoTimelineGrid(
                store = store,
                groups = listOf(PhotoGroup("", album.photos)),
                columns = 4,
                favorites = favorites,
                selecting = false,
                selected = emptySet(),
                onPhotoClick = { name ->
                    val idx = names.indexOf(name)
                    if (idx >= 0) onOpen(names, idx)
                },
                onPhotoLongClick = {}
            )
        }
    }

    if (showRename) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = { showRename = false },
            title = { Text("重命名相册") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("新名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showRename = false
                    onRenameAlbum(renameText)
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showRename = false }) { Text("取消") }
            }
        )
    }
}

/** 按上传日期自动生成图集（今天 / 昨天 / 12月24日 …） */
private fun buildDateAlbums(sortedPhotosDesc: List<PhotoItem>, newestFirst: Boolean): List<PhotoAlbum> {
    if (sortedPhotosDesc.isEmpty()) return emptyList()
    val zone = ZoneId.systemDefault()
    val byDate = LinkedHashMap<LocalDate, MutableList<PhotoItem>>()
    sortedPhotosDesc.forEach { item ->
        val d = Instant.ofEpochMilli(item.dateMillis).atZone(zone).toLocalDate()
        byDate.getOrPut(d) { mutableListOf() }.add(item)
    }
    val dates = if (newestFirst) byDate.keys.sortedDescending() else byDate.keys.sorted()
    return dates.map { d ->
        PhotoAlbum("date:$d", dateSectionTitle(d, d), byDate.getValue(d))
    }
}

// ==================== 收藏页 ====================

@Composable
private fun FavoriteScreen(
    store: PhotoStore,
    favoritePhotos: List<PhotoItem>,
    favorites: Set<String>,
    gridColumns: Int,
    onOpen: (names: List<String>, index: Int) -> Unit,
    onGoAlbum: () -> Unit,
) {
    val sorted = remember(favoritePhotos) { favoritePhotos.sortedByDescending { it.dateMillis } }
    val groups = remember(sorted) { buildPhotoGroups(sorted) }
    val names = remember(sorted) { sorted.map { it.name } }

    Column(modifier = Modifier.fillMaxSize()) {
        ScreenHeader(
            title = "收藏",
            subtitle = "共 ${sorted.size} 张 · 查看大图时点「收藏」加入这里"
        )
        if (sorted.isEmpty()) {
            EmptyHint(
                title = "还没有收藏的图片",
                subtitle = "在「照片」里打开图片，点击底部「收藏」即可收藏到这里",
                actionText = "去照片页看看",
                onAction = onGoAlbum
            )
        } else {
            PhotoTimelineGrid(
                store = store,
                groups = groups,
                columns = gridColumns,
                favorites = favorites,
                selecting = false,
                selected = emptySet(),
                onPhotoClick = { name ->
                    val idx = names.indexOf(name)
                    if (idx >= 0) onOpen(names, idx)
                },
                onPhotoLongClick = {}
            )
        }
    }
}

// ==================== 通用组件 ====================

@Composable
private fun ScreenHeader(title: String, subtitle: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 10.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EmptyHint(
    title: String,
    subtitle: String,
    actionText: String,
    onAction: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(96.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.8f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_album),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(42.dp)
            )
        }
        Spacer(Modifier.height(18.dp))
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(22.dp))
        Button(onClick = onAction, shape = RoundedCornerShape(50)) {
            Text(actionText)
        }
    }
}

/** 带日期分组标题的时间线网格（OPPO 相册风格：紧凑列 + 分组标题） */
@Composable
private fun PhotoTimelineGrid(
    store: PhotoStore,
    groups: List<PhotoGroup>,
    columns: Int,
    favorites: Set<String>,
    selecting: Boolean,
    selected: Set<String>,
    onPhotoClick: (String) -> Unit,
    onPhotoLongClick: (String) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        groups.forEach { group ->
            if (group.title.isNotEmpty()) {
                item(key = "header_${group.title}", span = { GridItemSpan(maxLineSpan) }) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 13.dp, end = 13.dp, top = 14.dp, bottom = 8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 3.dp, height = 14.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = group.title,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            itemsIndexed(group.photos, key = { _, item -> item.name }) { _, item ->
                PhotoCell(
                    store = store,
                    name = item.name,
                    isFavorite = item.name in favorites,
                    selecting = selecting,
                    isSelected = item.name in selected,
                    onClick = { onPhotoClick(item.name) },
                    onLongClick = { onPhotoLongClick(item.name) }
                )
            }
        }
    }
}

@Composable
private fun PhotoCell(
    store: PhotoStore,
    name: String,
    isFavorite: Boolean,
    selecting: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val fileStamp = remember(name, store.photoDate(name)) { store.photoDate(name) }
    val bitmap by produceState<ImageBitmap?>(
        initialValue = store.getCached(name, THUMB_SIZE)?.asImageBitmap(),
        key1 = name,
        key2 = fileStamp
    ) {
        if (value == null || fileStamp > 0L) {
            value = withContext(Dispatchers.IO) { store.loadBitmap(name, THUMB_SIZE) }?.asImageBitmap()
        }
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_album),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier
                    .size(22.dp)
                    .align(Alignment.Center)
            )
        }

        val isVideo = remember(name) { store.isVideo(name) }
        val durationMs by produceState(initialValue = 0L, key1 = name, key2 = isVideo) {
            if (isVideo) {
                value = withContext(Dispatchers.IO) { store.videoDurationMs(name) }
            }
        }
        if (isVideo) {
            Text(
                text = "▶ ${formatDuration(durationMs)}",
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xAA000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }

        if (selecting) {
            // 多选模式：左上角勾选圈
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) MaterialTheme.colorScheme.primary else Color(0x66000000))
                    .border(1.5.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) Text("✓", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            if (isSelected) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .border(2.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                )
            }
        } else if (isFavorite) {
            // 已收藏角标
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000)),
                contentAlignment = Alignment.Center
            ) {
                Text("♥", color = Color(0xFFFF4D6A), fontSize = 12.sp)
            }
        }
    }
}

// ==================== 全屏大图 / 视频查看 ====================

@Composable
private fun PhotoViewer(
    store: PhotoStore,
    names: List<String>,
    startIndex: Int,
    favorites: Set<String>,
    customAlbums: List<CustomAlbum>,
    onToggleFavorite: (String) -> Unit,
    onDelete: (String) -> Unit,
    onRenamed: (oldName: String, newName: String) -> Unit,
    onAlbumChanged: () -> Unit,
    onClose: () -> Unit,
) {
    if (names.isEmpty()) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val pagerState = rememberPagerState(
            initialPage = startIndex.coerceIn(0, names.lastIndex),
            pageCount = { names.size }
        )
        val safeIndex = pagerState.currentPage.coerceIn(0, names.lastIndex)
        val currentName = names[safeIndex]
        val isFavorite = currentName in favorites
        var confirmDelete by remember { mutableStateOf(false) }
        var showInfo by remember { mutableStateOf(false) }

        LaunchedEffect(names.size) {
            if (names.isNotEmpty() && pagerState.currentPage > names.lastIndex) {
                pagerState.scrollToPage(names.lastIndex)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                FullMedia(store = store, name = names[page], isActive = (page == safeIndex))
            }

            // 顶部 / 底部渐变遮罩，提升文字与按钮可读性
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent)))
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
            )

            // 顶部：返回 + 时间 + 序号
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OverlayAction(iconRes = R.drawable.ic_arrow_back, text = "返回", onClick = onClose)
                Spacer(Modifier.weight(1f))
                Text(
                    text = formatPhotoTime(store.photoDate(currentName)),
                    color = Color.White,
                    fontSize = 14.sp
                )
                Spacer(Modifier.weight(1f))
                OverlayAction(iconRes = R.drawable.ic_more_vert, text = "${safeIndex + 1}/${names.size}", onClick = { showInfo = true })
            }

            // 底部：收藏 + 保存 + 详情 + 删除
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 8.dp, end = 8.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OverlayAction(
                    iconRes = if (isFavorite) R.drawable.ic_favorite_fill else R.drawable.ic_favorite_border,
                    text = if (isFavorite) "已收藏" else "收藏",
                    tint = if (isFavorite) Color(0xFFFF5A76) else Color.White,
                    onClick = { onToggleFavorite(currentName) }
                )
                OverlayAction(
                    iconRes = R.drawable.ic_download,
                    text = "存相册",
                    onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { store.exportToGallery(currentName) }
                            Toast.makeText(
                                context,
                                if (ok) "已保存到系统相册" else "保存失败",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
                OverlayAction(
                    iconRes = R.drawable.ic_more_vert,
                    text = "详情",
                    onClick = { showInfo = true }
                )
                OverlayAction(
                    iconRes = R.drawable.ic_delete,
                    text = "删除",
                    onClick = { confirmDelete = true }
                )
            }
        }

        if (confirmDelete) {
            AlertDialog(
                shape = PhotoListXWDialogShape,
                onDismissRequest = { confirmDelete = false },
                title = { Text("移入回收站") },
                text = { Text("确定把此项移入回收站吗？30 天内可随时恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        onDelete(currentName)
                    }) {
                        Text("移入回收站", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) { Text("取消") }
                }
            )
        }

        if (showInfo) {
            MediaInfoDialog(
                store = store,
                name = currentName,
                customAlbums = customAlbums,
                onRenamed = { newName ->
                    showInfo = false
                    onRenamed(currentName, newName)
                    Toast.makeText(context, "已重命名为 $newName", Toast.LENGTH_SHORT).show()
                },
                onAlbumChanged = {
                    onAlbumChanged()
                    Toast.makeText(context, "已更新所属相册", Toast.LENGTH_SHORT).show()
                },
                onDismiss = { showInfo = false }
            )
        }
    }
}

@Composable
private fun FullMedia(store: PhotoStore, name: String, isActive: Boolean) {
    val isVideo = remember(name) { store.isVideo(name) }
    if (isVideo) {
        key(name) {
            val videoFile = remember(name) { store.photoFile(name) }
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (isActive) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setVideoURI(Uri.fromFile(videoFile))
                                setOnPreparedListener { mp ->
                                    mp.isLooping = false
                                    start()
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    FullPhoto(store = store, name = name)
                }
            }
        }
    } else {
        FullPhoto(store = store, name = name)
    }
}

@Composable
private fun FullPhoto(store: PhotoStore, name: String) {
    val fileStamp = remember(name, store.photoDate(name)) { store.photoDate(name) }
    key(name, fileStamp) {
        val bitmap by produceState<ImageBitmap?>(
            initialValue = store.getCached(name, FULL_SIZE)?.asImageBitmap(),
            key1 = name,
            key2 = fileStamp
        ) {
            if (value == null || fileStamp > 0L) {
                value = withContext(Dispatchers.IO) { store.loadBitmap(name, FULL_SIZE) }?.asImageBitmap()
            }
        }
        var zoomed by remember { mutableStateOf(false) }
        val scale by animateFloatAsState(
            targetValue = if (zoomed) 2.2f else 1f,
            label = "zoom"
        )

        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val bmp = bitmap
            if (bmp == null) {
                CircularProgressIndicator(color = Color.White)
            } else {
                Image(
                    bitmap = bmp,
                    contentDescription = name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { zoomed = !zoomed })
                        }
                )
            }
        }
    }
}

/** 大图页底部的半透明胶囊按钮：图标 + 文字 */
@Composable
private fun OverlayAction(
    iconRes: Int,
    text: String,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xB3000000))
            .border(0.8.dp, Color(0x33FFFFFF), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = text,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(text = text, color = tint, fontSize = 13.sp)
    }
}

// ==================== 回收站 / 查重 / EXIF 详情 / 移动相册 弹窗 ====================

@Composable
private fun TrashDialog(
    items: List<TrashItem>,
    onRestore: (String) -> Unit,
    onDeleteForever: (String) -> Unit,
    onEmpty: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmEmpty by remember { mutableStateOf(false) }
    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = { Text("回收站 (${items.size})") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "项目在回收站中保留 ${PhotoStore.TRASH_RETENTION_DAYS} 天，到期自动彻底删除。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                if (items.isEmpty()) {
                    Text("回收站是空的", fontSize = 14.sp, modifier = Modifier.padding(vertical = 18.dp))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(items, key = { it.name }) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.originalName, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${formatPhotoTime(item.deletedAtMillis)} · ${formatBytes(item.sizeBytes)}",
                                        fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { onRestore(item.name) }) { Text("恢复") }
                                TextButton(onClick = { onDeleteForever(item.name) }) {
                                    Text("彻底删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (items.isNotEmpty()) {
                TextButton(onClick = { confirmEmpty = true }) {
                    Text("清空回收站", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    if (confirmEmpty) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = { confirmEmpty = false },
            title = { Text("清空回收站") },
            text = { Text("确定彻底删除回收站内的全部 ${items.size} 项吗？此操作无法撤销。") },
            confirmButton = {
                TextButton(onClick = { confirmEmpty = false; onEmpty() }) {
                    Text("确认清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmEmpty = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun DuplicatesDialog(
    store: PhotoStore,
    onCleaned: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val groups by produceState<List<List<PhotoItem>>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { store.findDuplicates() }
    }
    val extraCount = remember(groups) { groups?.sumOf { (it.size - 1).coerceAtLeast(0) } ?: 0 }

    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = { Text("查重清理（SHA-256）") },
        text = {
            when (val list = groups) {
                null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("正在扫描文件内容哈希…", fontSize = 13.sp)
                }

                else -> if (list.isEmpty()) {
                    Text("没有检测到重复文件。", fontSize = 14.sp)
                } else {
                    Column {
                        Text("发现 ${list.size} 组重复文件，共 $extraCount 个多余副本（清理时每组保留最早上传的 1 个，其余移入回收站）。", fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                            items(list) { group ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(8.dp)
                                ) {
                                    group.forEachIndexed { idx, item ->
                                        Text(
                                            text = (if (idx == 0) "[保留] " else "[多余] ") + item.name,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (extraCount > 0) {
                Button(
                    onClick = {
                        scope.launch {
                            val removed = withContext(Dispatchers.IO) { store.removeDuplicates() }
                            onDismiss()
                            onCleaned(removed)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("一键清理 ($extraCount)")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}

@Composable
private fun MediaInfoDialog(
    store: PhotoStore,
    name: String,
    customAlbums: List<CustomAlbum>,
    onRenamed: (String) -> Unit,
    onAlbumChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val info by produceState<MediaInfo?>(initialValue = null, key1 = name) {
        value = withContext(Dispatchers.IO) { store.getMediaInfo(name) }
    }
    val initialBase = remember(name) { name.substringBeforeLast('.', name) }
    var renameText by remember(name) { mutableStateOf(initialBase) }
    var showAlbumPick by remember { mutableStateOf(false) }

    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = { Text("媒体详情与管理") },
        text = {
            val data = info
            if (data == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在读取信息…", fontSize = 13.sp)
                }
            } else {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        label = { Text("文件名（保留原扩展名）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(
                        onClick = {
                            scope.launch {
                                val renamed = withContext(Dispatchers.IO) { store.renamePhoto(name, renameText) }
                                if (renamed != null && renamed != name) onRenamed(renamed)
                                else if (renamed == null) Toast.makeText(context, "重命名失败（可能存在同名文件）", Toast.LENGTH_SHORT).show()
                            }
                        }
                    ) { Text("应用重命名") }

                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "所属相册：${data.albumName ?: "未归类"}",
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        if (customAlbums.isNotEmpty()) {
                            TextButton(onClick = { showAlbumPick = true }) { Text("更改") }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    InfoLine("类型", if (data.isVideo) "视频" else "图片")
                    InfoLine("大小", formatBytes(data.sizeBytes))
                    if (data.width > 0 && data.height > 0) InfoLine("分辨率", "${data.width} × ${data.height}")
                    if (data.durationMs > 0) InfoLine("时长", formatDuration(data.durationMs))
                    data.dateTaken?.takeIf { it.isNotBlank() }?.let { InfoLine("拍摄时间", it) }
                    data.make?.takeIf { it.isNotBlank() }?.let { InfoLine("厂商", it) }
                    data.model?.takeIf { it.isNotBlank() }?.let { InfoLine("型号", it) }
                    data.focalLength?.takeIf { it.isNotBlank() }?.let { InfoLine("焦距", it) }
                    data.fNumber?.takeIf { it.isNotBlank() }?.let { InfoLine("光圈", "f/$it") }
                    data.iso?.takeIf { it.isNotBlank() }?.let { InfoLine("ISO", it) }
                    data.exposureTime?.takeIf { it.isNotBlank() }?.let { InfoLine("快门", it) }
                    data.sha256?.let { InfoLine("SHA-256", "${it.take(24)}…") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        }
    )

    if (showAlbumPick) {
        AlbumPickerDialog(
            albums = customAlbums,
            currentAlbumId = info?.albumId,
            onPick = { albId ->
                showAlbumPick = false
                store.setPhotosAlbum(listOf(name), albId)
                onAlbumChanged()
            },
            onDismiss = { showAlbumPick = false }
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(modifier = Modifier.padding(vertical = 2.dp)) {
        Text("$label：", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 12.sp)
    }
}

@Composable
private fun AlbumPickerDialog(
    albums: List<CustomAlbum>,
    currentAlbumId: String?,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = { Text("移动到相册") },
        text = {
            Column {
                TextButton(
                    onClick = { onPick(null) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (currentAlbumId == null) "✓ 未归类（移出相册）" else "未归类（移出相册）")
                }
                albums.forEach { album ->
                    TextButton(
                        onClick = { onPick(album.id) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (album.id == currentAlbumId) "✓ ${album.name}" else album.name)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return "$min:${String.format("%02d", sec)}"
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

/** 手机 ↔ 电脑 双向实时互通弹窗（消息/剪贴板 + 共享文本文件在线编辑） */
@Composable
private fun LanCommDialog(
    lanState: LanShareState,
    fileStore: SharedFileStore,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var activeTab by remember { mutableIntStateOf(0) } // 0 = 消息/剪贴板, 1 = 共享文件
    var msgInput by remember { mutableStateOf("") }

    var files by remember(lanState.filesTick) { mutableStateOf(fileStore.listFiles()) }
    var editingName by remember { mutableStateOf<String?>(null) }
    var editingContent by remember { mutableStateOf("") }
    var newFileName by remember { mutableStateOf("") }
    var showCreate by remember { mutableStateOf(false) }

    LaunchedEffect(lanState.filesTick, editingName) {
        val cur = editingName
        if (cur != null) {
            fileStore.readText(cur)?.let { editingContent = it }
        }
    }

    AlertDialog(
        shape = PhotoListXWDialogShape,
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("手机 ↔ 电脑实时互通")
                Text(
                    text = if (lanState.running) "在线设备：${lanState.onlineClients} 台" else "提示：开启局域网共享后可与电脑实时互推",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { activeTab = 0 }) {
                        Text(if (activeTab == 0) "● 消息/剪贴板" else "消息/剪贴板")
                    }
                    TextButton(onClick = { files = fileStore.listFiles(); activeTab = 1 }) {
                        Text(if (activeTab == 1) "● 共享文件" else "共享文件")
                    }
                }
                Spacer(Modifier.height(6.dp))

                if (activeTab == 0) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 260.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (lanState.messages.isEmpty()) {
                            item {
                                Text(
                                    "发送文字、链接或剪贴板内容，电脑浏览器会立即收到。",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            items(lanState.messages, key = { it.id }) { m ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(
                                            if (m.sender == "phone") MaterialTheme.colorScheme.primaryContainer
                                            else MaterialTheme.colorScheme.surface
                                        )
                                        .clickable {
                                            copyToClipboard(context, m.text, "已复制消息内容")
                                        }
                                        .padding(8.dp)
                                ) {
                                    Text(m.text, fontSize = 13.sp)
                                    Text(
                                        "${if (m.sender == "phone") "手机" else "电脑"} · ${formatPhotoTime(m.timestampMillis)}（点按复制）",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = msgInput,
                        onValueChange = { msgInput = it },
                        placeholder = { Text("输入发给电脑的内容…") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TextButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!clip.isNullOrBlank()) {
                                LanShareService.sendPhoneMessage(clip)
                                Toast.makeText(context, "已将剪贴板发送给电脑", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                            }
                        }) { Text("发送剪贴板") }
                        Button(onClick = {
                            if (msgInput.isNotBlank()) {
                                LanShareService.sendPhoneMessage(msgInput)
                                msgInput = ""
                            }
                        }) { Text("发送") }
                    }
                } else {
                    val current = editingName
                    if (current == null) {
                        TextButton(onClick = { newFileName = ""; showCreate = true }) {
                            Text("+ 新建文本文件")
                        }
                        LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                            if (files.isEmpty()) {
                                item {
                                    Text("暂无共享文件", fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                                }
                            } else {
                                items(files, key = { it.name }) { f ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                editingName = f.name
                                                editingContent = fileStore.readText(f.name) ?: ""
                                            }
                                            .padding(vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(f.name, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                            Text(formatBytes(f.sizeBytes), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        TextButton(onClick = {
                                            if (fileStore.delete(f.name)) {
                                                files = fileStore.listFiles()
                                                LanShareService.notifyFilesChanged()
                                            }
                                        }) {
                                            Text("删除", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text("正在编辑：$current", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = editingContent,
                            onValueChange = { editingContent = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp, max = 260.dp),
                            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TextButton(onClick = { editingName = null }) { Text("← 返回列表") }
                            Button(onClick = {
                                if (fileStore.writeText(current, editingContent) != null) {
                                    LanShareService.notifyFilesChanged()
                                    files = fileStore.listFiles()
                                    Toast.makeText(context, "已保存并同步到电脑", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "保存失败", Toast.LENGTH_SHORT).show()
                                }
                            }) { Text("保存同步") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (activeTab == 0 && lanState.messages.isNotEmpty()) {
                TextButton(onClick = { LanShareService.clearMessages() }) { Text("清空消息") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    if (showCreate) {
        AlertDialog(
            shape = PhotoListXWDialogShape,
            onDismissRequest = { showCreate = false },
            title = { Text("新建共享文本文件") },
            text = {
                OutlinedTextField(
                    value = newFileName,
                    onValueChange = { newFileName = it },
                    label = { Text("文件名（如 笔记.md）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val created = fileStore.writeText(newFileName, "")
                    if (created != null) {
                        showCreate = false
                        files = fileStore.listFiles()
                        editingName = created
                        editingContent = ""
                        LanShareService.notifyFilesChanged()
                    } else {
                        Toast.makeText(context, "文件名无效", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("取消") }
            }
        )
    }
}

// ==================== 时间线分组 & 搜索 工具函数 ====================

/** 把按时间倒序排列的照片按“日期段”分组：相邻日期合并，单个日期显示 今天/昨天/日期 */
private fun buildPhotoGroups(itemsDesc: List<PhotoItem>): List<PhotoGroup> {
    if (itemsDesc.isEmpty()) return emptyList()
    val zone = ZoneId.systemDefault()
    val byDate = LinkedHashMap<LocalDate, MutableList<PhotoItem>>()
    itemsDesc.forEach { item ->
        val date = Instant.ofEpochMilli(item.dateMillis).atZone(zone).toLocalDate()
        byDate.getOrPut(date) { mutableListOf() }.add(item)
    }
    val dates = byDate.keys.sortedDescending()
    val sections = mutableListOf<MutableList<LocalDate>>()
    for (d in dates) {
        val last = sections.lastOrNull()
        if (last != null && last.last().minusDays(1) == d) last.add(d) else sections.add(mutableListOf(d))
    }
    return sections.map { section ->
        val photos = section.flatMap { byDate[it].orEmpty() }
        PhotoGroup(title = dateSectionTitle(section.first(), section.last()), photos = photos)
    }
}

/** 今天 / 昨天 / 12月24日 / 2026年12月23日 / 2026年12月23日至25日 */
private fun dateSectionTitle(latest: LocalDate, earliest: LocalDate): String {
    val today = LocalDate.now()
    if (latest == earliest) {
        return when (latest) {
            today -> "今天"
            today.minusDays(1) -> "昨天"
            else -> if (latest.year == today.year) "${latest.monthValue}月${latest.dayOfMonth}日"
            else "${latest.year}年${latest.monthValue}月${latest.dayOfMonth}日"
        }
    }
    return when {
        latest.year == earliest.year && latest.monthValue == earliest.monthValue ->
            "${latest.year}年${latest.monthValue}月${earliest.dayOfMonth}日至${latest.dayOfMonth}日"

        latest.year == earliest.year ->
            "${latest.year}年${latest.monthValue}月${earliest.dayOfMonth}日至${latest.monthValue}月${latest.dayOfMonth}日"

        else ->
            "${latest.year}年${latest.monthValue}月${latest.dayOfMonth}日至${earliest.year}年${earliest.monthValue}月${earliest.dayOfMonth}日"
    }
}

private fun formatPhotoTime(millis: Long): String {
    if (millis <= 0L) return ""
    val zdt = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
    val date = zdt.toLocalDate()
    val today = LocalDate.now()
    val dayText = when (date) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> if (date.year == today.year) "${date.monthValue}月${date.dayOfMonth}日"
        else "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
    }
    return "$dayText ${String.format("%02d:%02d", zdt.hour, zdt.minute)}"
}

/** 将文本写入系统剪贴板并弹出简短提示 */
private fun copyToClipboard(context: Context, text: String, toastMessage: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("Photo-ListXW", text))
    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
}

/** 搜索匹配：日期、月份、"今天"、"昨天"、"收藏"、文件名 都能搜到 */
private fun matchesQuery(item: PhotoItem, isFavorite: Boolean, q: String): Boolean {
    val zdt = Instant.ofEpochMilli(item.dateMillis).atZone(ZoneId.systemDefault())
    val d = zdt.toLocalDate()
    val today = LocalDate.now()
    val text = buildString {
        append("${d.year}年${d.monthValue}月${d.dayOfMonth}日 ")
        append(String.format("%04d-%02d-%02d ", d.year, d.monthValue, d.dayOfMonth))
        append("${d.monthValue}月${d.dayOfMonth}日 ${d.monthValue}-${d.dayOfMonth} ")
        append("${d.year}${String.format("%02d%02d", d.monthValue, d.dayOfMonth)} ")
        if (d == today) append("今天 ")
        if (d == today.minusDays(1)) append("昨天 ")
        if (isFavorite) append("收藏 已收藏 ")
        append(item.name)
    }
    return text.contains(q, ignoreCase = true)
}