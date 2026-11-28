# FastVideo

<p align="center">
  <img src="docs/images/01-hero-banner.png" alt="FastVideo - Android 原生三合一极速视频工具" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/Dante2055/FastVideo/releases/latest">
    <img src="https://img.shields.io/github/v/release/Dante2055/FastVideo?color=18B368&label=Latest%20Release&logo=github" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(API%2029--35)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Media3-ExoPlayer%201.5.1-0284C7" alt="Media3 ExoPlayer" />
  <img src="https://img.shields.io/badge/License-MIT-F59E0B" alt="MIT License" />
</p>

**FastVideo** 是一款轻量化、零遥测、零广告的 **Android 原生三合一视频工具**：集成了**纯净网页视频嗅探浏览器**、**1–32 线程断点续传 HLS/MP4 下载引擎**与**支持 1x–8x 原声变速的硬件加速播放器**。

---

## 核心特性与界面预览

### 1. 纯净去广告视频嗅探浏览器与书签拖拽管理

<p align="center">
  <img src="docs/images/02-browser-sniffer.png" alt="纯净视频嗅探浏览器与书签拖拽排序" width="100%" />
</p>

- **毫秒级多清晰度嗅探与音画分离自动配对**：并发解析网页中的 HLS (`.m3u8` Master/Media Playlist，原生支持 **X/Twitter、Vimeo、Reddit 等 `#EXT-X-MEDIA:TYPE=AUDIO` 音画分离流与 CMAF/fMP4 `.m4s` 分片**，以及 AES-128 解密与伪装图片头清洗) 与直链 `.mp4`（通过首包 64KB `Range` 秒读 `moov/mvhd` 真实时长），自动汇总 `1080P / 720P / 480P / 360P` 清晰度及预估体积，隐藏干扰性纯音频子流并标记本地已下载状态 `✓✓`。
- **智能长片置顶与短贴片过滤**：同一页面存在多个媒体流时按有效时长自动降序排列；识别到正片（`≥ 60s` 或 `≥ 20 MB`）后自动过滤 `≤ 15s` 的预览贴片与滚动直播流干扰。
- **多层广告与弹窗拦截引擎**：网络层拦截第三方广告联盟、恶意弹窗与诱导跳转请求，配合 DOM `MutationObserver` 自动隐藏悬浮横幅与透明点击劫持遮罩，支持单手顶部下拉刷新（自动避让网页双指缩放与播放器进度条拖动）。
- **零磁盘占用在线秒播**：无需等待下载，点击嗅探面板中的「播放」即可自动携带当前会话 `Referer / Origin / Cookie / User-Agent` 直接调起内置播放器流畅秒播。
- **书签自由排序与编辑**：起始页「`⇅ 排序管理`」或右上角 `⋮ → 管理书签与排序` 支持按住上下拖拽自由排序、一键置顶、修改名称/网址与新增书签；长按起始页书签卡片亦可直接置顶或前后微调。

### 2. 双模防风控高速下载器（1–32 线程实时可调）与统一设置中心

<p align="center">
  <img src="docs/images/03-downloader-engine.png" alt="1-32线程双模防风控下载引擎与设置中心" width="100%" />
</p>

- **两种封装落盘策略（可在「设置中心」一键切换）**：
  - **流式直写封装模式（默认开启）**：按序边下载边实时写入目标 `.mp4` 并即时释放已写分片缓存，下载完成最后一秒直接出片，零合成等待且最大化节省手机存储空间。
  - **分片暂存保断点模式**：关闭「流式直写封装」后启用，所有 HLS 分片与完成标记独立持久化在工作目录，全部校验完成后无损重封装为标准 `.mp4`；遇到断网、强退或链接过期重抓可 100% 继承已完成分片。
- **自适应风控降速自愈**：支持 `1 / 4 / 8 / 16 / 24 / 32` 并发线程热切换；遇到源站 `HTTP 429 / 503 / 403` 限流时自动触发指数退避冷却与单线程探活，恢复后平滑限速续传，不污染全局线程配置。
- **统一设置中心**：浏览器右上角 `⋮ → 设置中心` 集中管理并发线程数、流式直写封装开关、风控自动降速自愈、默认软硬解、默认连播模式、长按倍速档位、广告拦截开关、超短预览过滤以及安全清理已完成任务的残留临时缓存。

### 3. 1x–8x 原声高倍速播放器（基于 Media3 ExoPlayer）

<p align="center">
  <img src="docs/images/04-hardware-player.png" alt="1x-8x 原声高倍速硬件加速播放器" width="100%" />
</p>

- **硬件解码深度优化 + 软硬解实时原位切换**：优先调度芯片原生非受限硬件解码通道并启用 `MediaCodec` 异步帧队列与分档 `OperatingRate`（`720P → 240fps`、`1080P → 120fps`、`4K → 60fps`）；遇到特殊编码片源可在播放顶栏一键原位秒切 `硬解 / 软解`，不断流不丢进度。
- **1x–8x 全程有声不静音**：内置 `1x / 2x / 3x / 4x / 6x / 8x` 倍速菜单与屏幕长按临时倍速（默认 `3x`，可在设置中改为 `2x / 3x / 4x / 6x`，无中央遮挡弹窗），`6x / 8x` 超高倍速下依然通过 `Sonic` 音频引擎保留清晰原声并自动丢弃超时非关键帧防卡死。
- **右侧抽屉选集与三模连播**：支持右侧滑出半透明视频库选集抽屉（缩略图 + 观看进度条 + 最新/大小/名称排序），支持 **列表循环 / 随机循环（全轮不重复） / 单集循环**，切集自动保持当前倍速与记忆播放位置。

---

## 下载与安装说明

前往 [**Releases 页面**](https://github.com/Dante2055/FastVideo/releases) 下载最新正式签名版 `FastVideo-vX.Y.Z.apk`（要求 **Android 10 / API 29 及以上**）。

> **关于国产 Android 系统安装提示的说明**：
> - Release 安装包已使用开发者专属 RSA 正式发布证书完成 **APK Signature Scheme v3** 完整签名。
> - 由于本项目为个人独立开源工具，未在国内商业应用商店上架备案，小米 HyperOS/MIUI、华为、OPPO、vivo 等系统首次离线安装 GitHub 开源 APK 时会例行弹出「未经应用商店安全审核 / 未知来源应用」提示，属于正常系统机制。
> - 本应用 **100% 纯本地运行，无任何统计 SDK、无后台上传、无账号体系**；首次启动仅按需申请本地存储权限以读写公开目录 `/sdcard/Download/FastVideo` 中的 `.mp4` 视频文件。你也可以随时克隆本仓库源码自行编译验证。

---

## 从源码编译

### 环境要求
- **JDK 17** 或 **JDK 21**
- **Android SDK**（`compileSdk = 35`，`minSdk = 29`）

### 编译步骤

```bash
git clone https://github.com/Dante2055/FastVideo.git
cd FastVideo

# 编译 Debug 安装包
./gradlew assembleDebug

# 编译 Release 安装包（未配置 keystore.properties 时自动回退为本地构建签名，开箱即编）
./gradlew assembleRelease
```

如需使用自己的正式证书签名，可在项目根目录新建 `keystore.properties`（已在 `.gitignore` 中排除，切勿提交私钥）：

```properties
storeFile=keystore/release.jks
storePassword=your_store_password
keyAlias=fastvideo
keyPassword=your_key_password
```

---

## 项目结构

```text
app/src/main/java/com/jinbit/fastvideo/
├── FastVideoApp.kt                 # Application 入口与全局仓库初始化
├── download/
│   ├── DownloadRepository.kt       # 下载队列持久化、书签与全局设置中心状态管理
│   ├── DownloadService.kt          # 前台下载保活服务与通知栏实时进度更新
│   ├── HlsMuxDownloader.kt         # 1-32线程 HLS/MP4 下载、断点续传、流式直写与风控自愈引擎
│   └── TsToMp4Muxer.kt             # 纯原生 MPEG-TS 转标准 MP4 (H.264/HEVC + AAC) 零重编码合成器
├── model/
│   └── Models.kt                   # 媒体变体、下载任务模型与本地目录路径工具
├── net/
│   ├── HttpClients.kt              # 高并发共享 OkHttp 连接池与请求头透传
│   └── MpegTsSanitizer.kt          # 伪装图片头/垃圾字节剥离清洗器（保障 0x47 同步字对齐）
├── sniffer/
│   ├── AdBlocker.kt                # 网络层广告域名/弹窗请求拦截与防诱导跳转
│   └── HlsSniffer.kt               # HLS 多码率清单并发解析与 MP4 Range 时长秒探
└── ui/
    ├── MainActivity.kt             # 三栏主框架（浏览器 / 下载队列 / 本地视频库）与外部链接接收
    ├── BrowserViewController.kt    # 多标签嗅探 WebView、DOM 广告净化与防误触下拉刷新
    ├── BrowserSheets.kt            # 浏览器圆角操作面板与统一设置中心
    ├── SniffBottomSheet.kt         # 多清晰度选择弹窗（一键流式秒播 / 下载 / 断点换源续传）
    ├── DownloadsViewController.kt  # 下载队列管理界面
    ├── VideosViewController.kt     # 本地视频库检索、排序、重命名与管理
    └── PlayerActivity.kt           # 硬件加速播放器、1x-8x 有声变速与右侧选集抽屉
```

---

## 免责声明与开源协议

1. 本项目仅用于 Android 音视频流媒体协议解析、多线程网络传输与 Media3 硬件解码技术学习交流。
2. 请遵守所在地区法律法规及目标网站服务条款，下载内容仅限个人学习或已获合法授权的媒体资源，请勿用于任何侵犯版权或商业盗版用途。
3. 本项目基于 [MIT License](LICENSE) 开源。
