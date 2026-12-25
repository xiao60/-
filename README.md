# Photo-ListXW

一款运行在 Android 上的**本地相册 + 局域网相册共享**应用：手机端管理照片/视频，同一个 Wi-Fi 下电脑或其他手机扫二维码即可在浏览器里浏览、上传、下载、编辑和管理相册。

- **应用名**：Photo-ListXW
- **包名 / applicationId**：`com.example.photolistxw`
- **技术栈**：Kotlin 2.2 + Jetpack Compose（Material 3）+ 纯 `ServerSocket` 手写 HTTP/SSE 服务（零第三方网络库），`minSdk = 29`（Android 10），`targetSdk = 36`（Android 16），`compileSdk = 36`，同时兼容 Android 17 (API 37)
- **无需任何存储权限**：导入使用系统照片选择器，导出使用 MediaStore

> 主要实现同一局域网相册上传共享的功能。

---

## 界面预览

| 照片时间线 | 图集 | 收藏 |
| --- | --- | --- |
| ![照片页](ui-preview/01-照片页.png) | ![图集页](ui-preview/02-图集页.png) | ![收藏页](ui-preview/03-收藏页.png) |

| 局域网共享弹窗（二维码 + 访问口令） |
| --- |
| ![局域网共享](ui-preview/04-局域网共享弹窗.png) |

---

## 功能特性

### 1. 照片时间线（首页）
- 从系统相册选择器批量导入图片与视频，自动按上传日期分组（今天 / 昨天 / 12 月 24 日…）
- 5 列 / 4 列网格切换，最新在前 / 最旧在前排序
- 关键词搜索（日期、月份、文件名、收藏）
- 多选管理：全选、移到相册、移入回收站

### 2. 图集与自定义相册
- 置顶图集：最近项目、收藏、视频
- 自定义相册：新建、重命名、删除（保留照片）、批量移动、按相册筛选
- 手机端与电脑网页端相册数据实时同步，网页上传时可指定目标相册
- 按日期自动生成日期图集

### 3. 收藏页
- 大图页一键收藏 / 取消收藏，收藏内容集中展示

### 4. 全屏查看器
- 左右滑动切换、双击放大、底部渐变遮罩
- 收藏、存相册、详情与管理（重命名、改相册）、移入回收站
- 视频使用系统 `VideoView` 播放

### 5. 回收站（软删除）
- 删除操作先移入 `filesDir/.trash`，默认保留 **30 天**，应用启动时自动清理过期项
- 手机端「回收站」弹窗与网页端均可**一键恢复**、彻底删除、一键清空
- 避免网页端误删后无法找回

### 6. SHA-256 去重
- 导入相册、网页上传前先计算文件 SHA-256，已存在的重复文件自动跳过并提示
- 网页上传支持「自动跳过重复文件」开关
- 「查重清理」弹窗：按哈希分组展示重复文件，一键清理（每组保留最早 1 份，其余移入回收站）

### 7. 媒体详情：重命名与 EXIF
- 大图页「详情」可查看并修改文件名（保留扩展名）、更改所属相册
- 展示 EXIF 与媒体信息：类型、大小、分辨率、时长、拍摄时间、厂商、型号、焦距、光圈、ISO、快门、SHA-256

### 8. 视频与 HTTP Range 播放
- 支持 MP4 / MOV 等常见视频格式，自动识别扩展名，提取首帧作为缩略图
- 局域网网页端播放视频支持 `Range` 请求（`206 Partial Content` + `Accept-Ranges: bytes`），可拖动进度条

### 9. 导出到系统相册
- 大图页「存相册」按钮通过 MediaStore 导出原图/视频，无需存储权限
- 保存位置：`Pictures/Photo-ListXW`（图片）、`Movies/Photo-ListXW`（视频）

### 10. 局域网共享与访问口令
- 首页右上角 `⋮` →「同一 WiFi 访问照片」→ 开启共享，前台服务监听 `8080` 端口
- **访问地址实时检测（按 Wi-Fi IP，无写死）**：`LanShareService` 注册 `ConnectivityManager.NetworkCallback`（Wi-Fi 连接 / 断开 / 切换 / DHCP 重新分配 IP 立即触发刷新）+ 每 1 秒轮询网卡地址兜底，始终实时读取当前 Wi-Fi / 局域网网卡的 IPv4；真机与模拟器一视同仁，不再固定显示 `127.0.0.1`；IP 变化后弹窗地址、二维码与常驻通知同步更新；无可用网络时提示「未获取到局域网 IP，请检查 WiFi」，重连后自动恢复
- **访问口令**：可开关的 6 位安全随机访问码，支持「换一个」；扫码链接自动携带 `?pin=` 直接登录
- 口令校验采用常量时间比较 + SHA-256 派生 `HttpOnly` Cookie 会话（24 小时）
- **防暴力尝试**：连续输错 8 次进入 30 秒冷却期，期间返回 429
- 开启 VPN / Clash TUN 时自动把监听 socket 绑定到非 VPN 的 Wi-Fi 网络

### 11. 二维码扫码打开
- 弹窗内用纯 Kotlin 实现的二维码生成器实时渲染访问地址二维码（无第三方依赖）
- 扫码即开，无需手动输入 IP；模拟器同样显示二维码与实时 IP，仅在需要从电脑浏览器访问时额外提示先执行 `adb forward tcp:8080 tcp:8080` 再访问 `http://127.0.0.1:8080/`

### 12. 前台服务 + 常驻通知
- `LanShareService` 以前台服务方式保持后台运行，切到后台不会被系统杀进程断连
- 常驻通知显示访问地址、访问码与在线设备数，并提供「停止共享」按钮
- 服务类型使用 `specialUse`，避免 Android 15+ 对 `dataSync` 类型前台服务的 6 小时运行上限

### 13. 电脑网页端（局域网相册共享）
- 纯手写 HTTP + SSE 服务，网页单文件内嵌，无需额外部署
- 能力：照片/视频浏览与分页、视频拖动播放、Canvas 在线修图（裁剪/旋转/翻转/亮度/对比度/饱和度并保存回原图）、上传（目标相册 + 去重）、批量下载 ZIP、删除（进入回收站）、收藏、重命名、回收站恢复/清空、相册增删改与移动、查重清理、EXIF 查看
- SSE 实时推送：手机端与网页端的照片、相册、回收站变更实时同步刷新

### 14. 界面美化
- 品牌主题：靛蓝紫主色 + 湖蓝绿辅助色 + 珊瑚橙点缀，完整 Material 3 浅色 / 深色色板，统一圆角（8–32dp）与排版
- 自定义底部导航：选中项胶囊指示底色 + 主色图标文字
- 照片网格 10dp 圆角卡片、多选主色描边、胶囊视频时长角标、多选勾选圈
- 图集封面 18dp 圆角 + 数量胶囊角标；空状态品牌插画 + 胶囊按钮
- 全部弹窗统一 26dp 圆角；局域网弹窗状态胶囊 + 二维码卡片 + 胶囊操作按钮；大图页渐变遮罩

### 15. 品牌启动页（Splash）
- **系统启动阶段**：`Theme.PhotoListXW.Launch` 接管冷启动——Android 12+ 通过 `windowSplashScreenBackground` / `windowSplashScreenAnimatedIcon` 显示品牌靛蓝底色 + 叠放照片卡片 Logo；Android 10~11 使用 `splash_window_background` 渐变 + Logo 窗口背景，避免白屏闪烁
- **Compose 启动页**（`SplashScreen.kt`）：品牌靛蓝紫渐变背景 + 柔光光斑装饰，玻璃质感圆角 Logo 弹性缩放入场，「Photo-ListXW」标题与「本地相册 · 局域网共享」副标题淡入上移，底部进度条与「正在加载相册…」提示
- 启动页展示期间主界面已在后台同步加载相册数据，约 1.4 秒后淡出无缝进入首页；旋转屏幕或页面重建不重复播放
- 启动页期间状态栏自动切换为浅色图标，退出后恢复

---

## 技术架构

```
app/src/main/java/com/example/photolistxw/
├── MainActivity.kt        Compose UI：照片时间线 / 图集 / 收藏 / 查看器 / 各类管理弹窗 / 底部导航
├── PhotoStore.kt          媒体存储与业务核心：导入、缩略图/视频帧解码缓存、回收站、SHA-256 去重、
│                          自定义相册、重命名、EXIF、导出系统相册
├── LanServer.kt           纯 ServerSocket HTTP + SSE 服务：Range 播放、Canvas 修图、上传去重、
│                          回收站/相册/查重接口、PIN 鉴权防爆破、ZIP 流式打包
├── LanShareService.kt     前台服务（specialUse）与全局状态流 StateFlow
├── QrCode.kt              纯 Kotlin 二维码生成器（无第三方依赖）
├── SplashScreen.kt        品牌启动页：渐变背景、Logo 弹入、标题淡入与进度条动画
└── ui/theme/              Color.kt / Theme.kt / Type.kt：品牌配色、圆角体系、排版
```

### 数据存储
- `filesDir/photos`：照片与视频原文件
- `filesDir/.trash`：回收站文件
- `SharedPreferences("photo_store")`：收藏、SHA-256 哈希缓存、回收站元数据（原始文件名/删除时间/大小）、自定义相册、照片↔相册映射
- 内存 `LruCache`：缩略图 / 大图缩放解码缓存

### 权限说明
| 权限 | 用途 |
| --- | --- |
| `INTERNET`、`ACCESS_NETWORK_STATE` | 局域网监听与 Wi-Fi 探测 |
| `ACCESS_LOCAL_NETWORK` | Android 17 (API 37)+ 访问/开放本地网络（运行时按系统版本申请；Android 16 及以下无需此权限） |
| `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE` | 局域网共享前台服务常驻 |
| `POST_NOTIFICATIONS` | 前台服务常驻通知（Android 13+ 运行时申请） |

无需存储读写权限：导入走系统照片选择器（Photo Picker），导出走 MediaStore。

---

## 构建与运行

1. 使用 Android Studio（支持 AGP 9.5 / Android SDK 36+）打开项目，等待 Gradle Sync 完成。
2. 连接 Android 10 ~ Android 17 设备或模拟器（已实测 Android 16 / API 36 与 Android 17 / API 37），点击 Run。
3. 命令行构建（仓库已包含 Gradle Wrapper）：

```bash
# macOS / Linux
./gradlew assembleDebug
# Windows
gradlew.bat assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

---

## 使用说明

1. **导入照片**：首页右上角上传按钮 → 从系统相册选择图片/视频，重复文件自动跳过。
2. **开启局域网共享**：首页右上角 `⋮` →「同一 WiFi 访问照片」→ 可选开启「访问口令保护」→ 点击「开启共享」。
3. **电脑访问**：与手机处于同一 Wi-Fi 的电脑浏览器输入弹窗显示的地址（如 `http://192.168.x.x:8080/`），或另一台手机扫描二维码直接打开。
4. **模拟器调试**：先执行 `adb forward tcp:8080 tcp:8080`，再在电脑浏览器打开 `http://127.0.0.1:8080/`。
5. **停止共享**：弹窗中点击「关闭共享」，或在系统通知栏点击「停止共享」。
6. **保存到系统相册**：打开任意图片/视频 → 底部「存相册」，导出至 `Pictures/Photo-ListXW` 或 `Movies/Photo-ListXW`。
7. **回收站**：首页右上角 `⋮` →「回收站」，可恢复或彻底删除；网页端也可在「回收站」页操作。

---

## 版本说明

### v1.0
- 应用改名 **Photo-ListXW**，包名 / applicationId 变更为 `com.example.photolistxw`
- 完成 8 项功能核对与补齐：回收站、访问口令、二维码扫码、前台服务、SHA-256 去重、相册同步 / 重命名 / EXIF、视频 Range 播放、导出到系统相册
- 前台服务由 `dataSync` 改为 `specialUse`，规避 Android 15+ 6 小时运行上限
- 访问口令增加连续输错冷却（8 次 → 30 秒）
- UI 全面美化：品牌主题、自定义底部导航、圆角网格卡片、统一弹窗形状、渐变遮罩等

### v1.1
- 移除手机 ↔ 电脑互通模块（消息 / 剪贴板同步、共享文本文件在线编辑）：手机端移除「手机↔电脑互通」入口与对应弹窗，网页端移除「文件/笔记」「双向消息」页签及相关接口（`/api/files`、`/api/chat`、`/api/events` 的 files/chat 事件）
- 手机 ↔ 电脑只保留「同一 WiFi 访问照片」一套局域网相册共享：浏览 / 上传下载 / 在线修图 / 相册同步 / 回收站 / 查重
- 删除 `SharedFiles.kt` 与 `LanAppState` 中的消息、文件状态字段

### v1.2
- 局域网访问地址改为实时检测：`LanShareService` 新增网络监测线程，动态刷新 `baseUrl`（弹窗地址、二维码、通知栏同步更新）；`getLocalIpAddress()` 优先识别 wlan / ap / eth 等局域网网卡并跳过 VPN、蜂窝等虚拟网卡

### v1.3
- **兼容 Android 16（API 36）**：`compileSdk` / `targetSdk` 调整为 36，`minSdk` 降至 29（覆盖 Android 10 ~ Android 17）
- `ACCESS_LOCAL_NETWORK` 运行时权限仅 Android 17 (API 37)+ 申请；Android 16 及以下跳过该权限检查，避免无法开启共享
- `POST_NOTIFICATIONS` 权限按 Android 13+ 判断；`startForeground()` 在 Android 14+ 使用 `specialUse` 类型，Android 10~13 回退两参重载
- 在 Android 16（API 36）模拟器实测：安装启动、照片页渲染、开启共享（前台服务 `specialUse` + 常驻通知）、网页与 `/api/photos` 访问均正常；Android 17 模拟器回归通过

### v1.4
- **修复局域网访问地址写死 / 检测不准**：移除模拟器强制 `127.0.0.1` 的逻辑，`currentBaseUrl()` 统一实时读取当前 Wi-Fi 网卡 IPv4；`LanShareDialog` 在模拟器上同样显示真实 IP 与二维码
- `LanShareService` 新增 `ConnectivityManager.NetworkCallback` 监听 Wi-Fi 连接 / 断开 / 切换 / IP 变化事件，立即刷新地址；轮询间隔缩短为 1 秒兜底；修复快速「关→开」共享时监测线程不启动的竞态（generation 计数 + 停止时注销 callback）
- `getLocalIpAddress()` 跳过 `p2p` / `ipsec` / `vti` / `sit` / `gre` 及点对点网卡，并优先选择局域网私有地址（192.168 / 10 / 172.16）
- 实测（Android 17 模拟器）：开启共享显示真实网卡 IP `http://10.0.2.15:8080/` 与二维码；开启飞行模式后 3 秒内变为「未获取到局域网 IP，请检查 WiFi」，关闭后自动恢复为实际 IP；`/api/photos` 返回 200

### v1.5
- **网页端删除入口更明显**：缩略图卡片底部操作栏改为常驻显示（不再仅鼠标悬停才出现），原隐藏的 `✕` 图标改为醒目的红色「删除」文字按钮；相册标签位置调整避免被操作栏遮挡
- 单张删除、多选批量删除与大图页「移入回收站」统一增加二次确认提示，说明 30 天内可在回收站恢复，避免网页端误删

### v1.6
- **新增品牌启动页**：`Theme.PhotoListXW.Launch` 系统启动主题（Android 12+ SplashScreen API 与 Android 10~11 渐变窗口背景双适配）+ `SplashScreen.kt` Compose 启动页（靛蓝紫渐变、柔光光斑、照片卡片 Logo 弹性入场、标题淡入、进度条动画），约 1.4 秒后淡出进入首页
- 新增品牌 Logo 矢量资源 `ic_splash_logo.xml`、启动窗口背景 `splash_window_background.xml` 与 `splash_*` 品牌色
- 实测 Android 17 模拟器：冷启动品牌启动页渲染正常、无崩溃，动画结束后自动进入照片页

### v1.7
- **优化大图页按钮布局**：底部原来的四个横向胶囊按钮在窄屏上会挤压换行（「删除」被挤成竖排），改为通栏玻璃胶囊操作栏内四等分（图标在上、文字在下），收藏 / 存相册 / 详情 / 删除 间距均匀且不换行，删除按钮使用珊瑚红强调色
- 顶部栏改为 Box 三层对齐：返回居左、拍摄时间居中（限制最大宽度并单行省略，避免与两侧按钮重叠）、序号居右