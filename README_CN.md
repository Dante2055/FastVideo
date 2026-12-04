# FastVideo for Android

<p align="center">
  <img src="docs/images/01-hero-banner.png" alt="FastVideo - Android 原生三合一极速视频工具" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/Dante2055/FastVideo-Android/releases/latest">
    <img src="https://img.shields.io/github/v/release/Dante2055/FastVideo-Android?color=18B368&label=Latest%20Release&logo=github" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/APK%20Size-4.4%20MB-18B368" alt="APK Size 4.4 MB" />
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(API%2029--35)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Media3-ExoPlayer%201.5.1-0284C7" alt="Media3 ExoPlayer" />
  <img src="https://img.shields.io/badge/License-MIT-F59E0B" alt="MIT License" />
</p>

<p align="center">
  <a href="README.md"><b>English</b></a> &nbsp;|&nbsp; <b>简体中文</b>
</p>

**FastVideo** 是一款极致轻量化（经 R8 压缩、Baseline Profile 与零拷贝 DEX `mmap` 优化仅 **4.4 MB**）、零遥测、零广告的 **Android 原生三合一视频工具**：集成了**纯净网页视频嗅探浏览器**、**支持流式直写与 64 片合卷断点续传的 1–32 线程下载引擎**，以及**支持 1x–8x 原声变速的硬件加速播放器**。

---

## 核心特性与真实真机界面预览

### 1. 纯净去广告视频嗅探浏览器 · 右上角圆角浮窗导航

<p align="center">
  <img src="docs/images/02-browser-sniffer.png" alt="纯净视频嗅探浏览器与右上角书签浮窗导航" width="100%" />
</p>

- **毫秒级多清晰度嗅探与音画分离自动配对**：并发解析网页中的 HLS (`.m3u8` Master/Media Playlist，原生支持 `#EXT-X-MEDIA:TYPE=AUDIO` 音画分离流、CMAF/fMP4 `.m4s` 分片、AES-128 解密与伪装图片头剥离) 与直链 `.mp4`（通过首包 64KB `Range` 秒读 `moov/mvhd` 真实时长），自动汇总 `1080P / 720P / 480P / 360P` 清晰度及预估体积，隐藏干扰性纯音频子流并标记本地已下载状态。
- **智能长片置顶与短贴片过滤**：同一页面存在多个媒体流时按有效时长自动降序排列；识别到正片（`≥ 60s` 或 `≥ 20 MB`）后自动过滤 `≤ 15s` 的预览贴片与滚动流干扰。
- **多层广告拦截与新窗口智能路由**：网络层拦截第三方广告联盟、统计埋点与恶意诱导跳转，配合 DOM `MutationObserver` 实时净化悬浮遮罩（兼容流式 SSR 网页首包零白屏加载，并精准识别用户真实点击触发的 `<a target="_blank">` 与 `window.open` 外链跳转）。
- **右上角圆角浮窗多级原位导航**：点击右上角 `[1]` 标签页或 `⋮` 快捷菜单直接在同热区展开圆角悬浮卡片，进入书签管理、新增/编辑/删除确认均在浮窗内原位切换回退，告别跨屏跳到底部抽屉的割裂感。
- **零磁盘占用在线秒播**：无需等待下载，点击嗅探面板中的「播放」即可自动携带当前会话 `Referer / Origin / Cookie / User-Agent` 直接调起内置硬件播放器流畅秒播。

### 2. 1–32 线程双模防风控下载引擎 · 全屏胶囊设置中心

<p align="center">
  <img src="docs/images/03-downloader-engine.png" alt="1-32线程双模下载引擎与全屏胶囊设置中心" width="100%" />
</p>

- **两种封装落盘策略（可在「设置中心」一键切换）**：
  - **流式直写封装模式（默认开启）**：M3U8 按序边下载边实时写入目标 `.mp4` 并即时释放已写分片内存，下载完成即直接出片，零合并等待且最大化节省手机存储空间（中断不保留断点）。
  - **64 片索引合卷保断点模式**：关闭「流式直写封装」后启用，每满 64 个分片自动原子打包为带偏移索引表与 8 字节完整性校验尾标的 `.pack` 合卷文件；合并阶段通过单文件描述符整包直读消除海量碎文件元数据开销，支持暂停或强退后断点续传，并内置**落盘头尾载荷双检 → 合并坏片单分片网络重拉 → 按偏移降级跳过坏片**三级自愈保护。
- **自适应风控降速自愈**：支持 `1 / 4 / 8 / 16 / 24 / 32` 并发线程热切换；遇到源站 `HTTP 429 / 503 / 403` 限流时自动触发指数退避冷却与 `1–2` 线程探路续传，不污染全局线程配置。
- **来源网页一键回跳（`来源 ›`）**：下载任务自动持久化记录来源页面 URL，卡片标题末尾内联防截断 `来源 ›` 轻标签（长按卡片亦可打开/复制来源链接），遇到动态签名链接过期中断时可一键跳回原页面（已开标签自动聚焦、空闲首页原位打开、浏览其他网页时新建标签不打断）重新嗅探续传。
- **全屏设置中心与分段胶囊直选**：浏览器右上角 `⋮ → 设置中心` 采用独立全屏页面（右上角同热区一键关闭），并发下载线程数、默认解码方式、默认连播模式、长按快进倍速全部平铺为卡片内等宽分段胶囊条，一点即选实时生效，无需三级弹窗跳转。

### 3. 1x–8x 原声高倍速硬件加速播放器与全盘视频库（基于 Media3 ExoPlayer）

<p align="center">
  <img src="docs/images/04-hardware-player.png" alt="1x-8x 原声高倍速硬件加速播放器与右侧选集抽屉" width="100%" />
</p>

- **硬件解码深度优化 + 软硬解实时原位切换**：优先调度芯片原生非受限硬件解码通道并启用 `MediaCodec` 异步帧队列与分档 `OperatingRate`（`720P → 240fps`、`1080P → 120fps`、`4K → 60fps`）；遇到特殊编码片源可在播放顶栏一键原位秒切 `硬解 / 软解`，不断流不丢进度。
- **1x–8x 全程有声不静音**：内置 `1x / 2x / 3x / 4x / 6x / 8x` 倍速浮层与屏幕长按临时倍速（默认 `3x`，可在设置中改为 `2x / 3x / 4x / 6x`，无中央遮挡提示），`6x / 8x` 超高倍速下依然通过 `Sonic` 音频引擎保留清晰原声并自动丢弃超时非关键帧防卡死。
- **高频跳段栏与全屏盲操手势**：底部内置 `<< 10m / < 1m / < 10s / 10s > / 1m > / 10m >>` 快速跳段胶囊，配合**双击画面中间区域无提示直接暂停/继续**、双击左右两侧快退/快进 `15s`、时长自适应非线性横向滑动调进度以及左右侧纵向调亮度/音量，保持画面中心零遮挡。
- **全盘与外接 U 盘混合扫描 + 目录多选显隐过滤**：本地视频库支持 `MediaStore` 与文件系统双引擎扫描（含外接 Type-C U 盘/SD 卡及可选 `.nomedia` 目录，自动过滤 `<1 MB` 缓存碎视频），平板横竖屏（`≥ 600dp`）自适应双列网格；顶栏标题随当前范围实时显示 `FastVideo 下载 / 所有视频 / 文件夹名称`，搜索框右侧支持批量多选勾选或隐藏任意视频文件夹。
- **右侧选集抽屉与三模连播**：支持右侧滑出半透明视频库选集抽屉（自动锁定当前视频所属目录上下文，展示缩略图 + 清晰度角标 + 观看进度条 + 最新/大小/名称排序），内置自绘等比矢量图标切换 **列表循环 / 随机循环（全轮不重复） / 单循环**，切集自动保持当前倍速与记忆播放位置。

---

## 下载与安装说明

前往 [**Releases 页面**](https://github.com/Dante2055/FastVideo-Android/releases) 下载最新正式签名版 `FastVideo-vX.Y.Z.apk`（要求 **Android 10 / API 29 及以上**）。

> **关于国产 Android 系统安装提示的说明**：
> - Release 安装包已使用开发者专属 RSA 正式发布证书完成 **APK Signature Scheme v1/v2/v3** 完整签名。
> - 由于本项目为个人独立开源工具，未在国内商业应用商店上架备案，小米 HyperOS/MIUI、华为、OPPO ColorOS、vivo OriginOS 等系统首次离线安装 GitHub 开源 APK 时会例行弹出「未经应用商店安全审核 / 未知来源应用」提示，属于正常系统机制。
> - 本应用 **100% 纯本地运行，无任何统计 SDK、无后台上传、无账号体系**；首次启动仅按需申请本地存储权限以读写公开目录 `/sdcard/Download/FastVideo` 中的 `.mp4` 视频文件。你也可以随时克隆本仓库源码自行编译验证。

---

## 从源码编译

### 环境要求
- **JDK 17** 或 **JDK 21**
- **Android SDK**（`compileSdk = 35`，`minSdk = 29`）

### 编译步骤

```bash
git clone https://github.com/Dante2055/FastVideo-Android.git
cd FastVideo-Android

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
│   ├── DownloadRepository.kt       # 下载队列持久化、书签、目录过滤状态与全局设置中心管理
│   ├── DownloadService.kt          # 前台下载保活服务与通知栏实时进度更新
│   └── HlsMuxDownloader.kt         # 1-32线程 HLS/MP4 下载、流式直写、64片索引合卷、零重编码合成与三级坏片自愈引擎
├── model/
│   ├── LocalVideoScanner.kt        # MediaStore + 文件系统（含外接 U 盘/SD 卡）全盘混合视频扫描引擎
│   └── Models.kt                   # 媒体变体、下载任务模型（含来源页面 URL）与本地目录路径工具
├── net/
│   ├── HttpClients.kt              # 高并发共享 OkHttp 连接池与请求头透传
│   ├── MpegTsSanitizer.kt          # 伪装图片头剥离与 TS/fMP4/AAC 载荷头尾完整性校验器
│   └── StreamingMediaSupport.kt    # 流媒体会话请求头与直链辅助工具
├── sniffer/
│   ├── AdBlocker.kt                # 网络层广告域名/统计请求拦截与防诱导跳转
│   └── HlsSniffer.kt               # HLS 多码率清单并发解析与 MP4 Range 时长秒探
└── ui/
    ├── MainActivity.kt             # 三栏主框架（浏览器 / 下载队列 / 本地视频库）与外部链接接收
    ├── BrowserViewController.kt    # 多标签嗅探 WebView、来源网页聚焦回跳与无白屏样式净化
    ├── BrowserSheets.kt            # 右上角圆角多级浮窗栈（标签/菜单/书签/目录显隐多选）与全屏胶囊设置中心
    ├── SniffBottomSheet.kt         # 多清晰度选择面板（一键流式秒播 / 下载 / 断点换源续传）
    ├── DownloadsViewController.kt  # 下载队列管理界面、标题内联「来源 ›」回跳与并发线程选择浮窗
    ├── VideosViewController.kt     # 本地视频库检索、目录范围过滤、平板双列网格与零卡顿缩略图加载
    └── PlayerActivity.kt           # 硬件加速播放器、1x-8x 有声变速、跳段栏与上下文跟随右侧选集抽屉
```

---

## 免责声明与开源协议

1. 本项目仅用于 Android 音视频流媒体协议解析、多线程网络传输与 Media3 硬件解码技术学习交流。
2. 请遵守所在地区法律法规及目标网站服务条款，下载内容仅限个人学习或已获合法授权的媒体资源，请勿用于任何侵犯版权或商业盗版用途。
3. 本项目基于 [MIT License](LICENSE) 开源。
