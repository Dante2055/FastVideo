# FastVideo for Android

<p align="center">
  <img src="docs/images/01-hero-banner.png" alt="FastVideo - Native 3-in-1 Android Video Suite" width="100%" />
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
  <b>English</b> &nbsp;|&nbsp; <a href="README_CN.md"><b>简体中文</b></a>
</p>

**FastVideo** is an ultra-lightweight (**4.4 MB** APK via R8 shrinking, Baseline Profile, and zero-copy DEX `mmap`), zero-telemetry, zero-ad **native 3-in-1 Android video utility** written in pure Kotlin. It combines an **ad-free web video sniffer browser**, a **1–32 thread HLS (`.m3u8`) / `.mp4` download & zero-re-encode muxing engine**, and a **1x–8x pitch-preserving hardware-accelerated player**.

---

## Key Features & Real Device Previews

### 1. Ad-Free Video Sniffer Browser · Top-Right Popover Navigation

<p align="center">
  <img src="docs/images/02-browser-sniffer.png" alt="Ad-Free Video Sniffer Browser & Top-Right Popover Navigation" width="100%" />
</p>

- **Millisecond Multi-Bitrate Sniffing & Separate A/V Track Pairing**: Concurrently parses HLS (`.m3u8` Master & Media Playlists, including `#EXT-X-MEDIA:TYPE=AUDIO` demuxed audio/video streams, CMAF/fMP4 `.m4s` segments, AES-128 decryption, and disguised image-header stripping) alongside direct `.mp4` links (instant duration probing via initial 64 KB HTTP `Range` `moov/mvhd` parsing). Automatically groups `1080P / 720P / 480P / 360P` variants with estimated file sizes, suppresses audio-only noise tracks, and marks locally downloaded resolutions.
- **Smart Feature-Length Prioritization & Short Ad-Clip Filtering**: Sorts multiple detected streams on a page by duration descending; once a primary video (`≥ 60s` or `≥ 20 MB`) is detected, short preview/bumper clips (`≤ 15s`) are automatically filtered out.
- **Multi-Layer Ad Blocking & User-Gesture Popup Guard**: Blocks third-party ad networks, analytics trackers, and redirect traps at the WebView network layer, paired with DOM `MutationObserver` overlay cleanup (compatible with streaming SSR first-paint rendering while allowing genuine user-initiated `<a target="_blank">` and `window.open` navigation).
- **In-Place Top-Right Rounded Popovers**: Tapping the `[1]` tab badge or `⋮` quick menu opens a crisp rounded popover right in the top-right thumb zone, supporting multi-level in-place navigation for tab switching, bookmark drag-reordering, adding/editing, and confirmations without jumping to bottom drawers.
- **Zero-Disk Instant Stream Playback**: Tap **Play** in the sniff sheet to stream any detected variant directly in the built-in hardware player, automatically forwarding live session `Referer / Origin / Cookie / User-Agent` headers.

### 2. 1–32 Thread Dual-Mode Download Engine · Full-Screen Capsule Settings

<p align="center">
  <img src="docs/images/03-downloader-engine.png" alt="1-32 Thread Dual-Mode Download Engine & Full-Screen Settings" width="100%" />
</p>

- **Two Storage & Muxing Strategies (One-Tap Toggle in Settings)**:
  - **Streaming Direct-Write Muxing (Enabled by Default)**: Downloads and muxes HLS segments sequentially straight into the target `.mp4` on the fly while immediately releasing segment buffers—delivering zero post-download merge wait and minimal storage overhead.
  - **64-Segment Indexed `.pack` Compaction (Resumable Mode)**: Packs every 64 segments atomically into an indexed `.pack` volume with an offset table and 8-byte integrity trailer; eliminates small-file filesystem overhead during final remuxing, preserves resume checkpoints across pauses/restarts, and provides **3-stage corrupt-segment self-healing** (head/tail payload verification → targeted single-segment network re-fetch → byte-offset skip fallback).
- **Adaptive Rate-Limit Self-Healing**: Supports live switching across `1 / 4 / 8 / 16 / 24 / 32` concurrent threads; automatically triggers exponential backoff cooldown and `1–2` thread probe recovery upon `HTTP 429 / 503 / 403` throttling without altering your global thread preference.
- **One-Tap Origin Webpage Jump (`来源 ›`)**: Persists the originating webpage URL for every task; tap the non-truncating inline `来源 ›` tag at the end of a task title (or long-press any download card) to jump straight back to the source page (focusing an existing tab, loading in an idle home tab, or opening a new tab without overwriting active browsing) to refresh expired signed URLs and resume.
- **Full-Screen Segmented Capsule Settings**: Accessed via `⋮ → Settings`, presenting thread count, default decoder, loop mode, and long-press fast-forward speed as flat inline segmented capsule bars that apply immediately in a single tap.

### 3. 1x–8x Pitch-Preserving Hardware Player & Full-Storage Video Library

<p align="center">
  <img src="docs/images/04-hardware-player.png" alt="1x-8x Pitch-Preserving Hardware Player & Playlist Drawer" width="100%" />
</p>

- **Deep `MediaCodec` Hardware Tuning + Seamless HW/SW Live Switch**: Prioritizes unrestricted hardware decoders with asynchronous frame queueing and resolution-tiered `OperatingRate` hints (`720P → 240fps`, `1080P → 120fps`, `4K → 60fps`). Switch between **Hardware / CPU Software** decoding live from the top bar without losing playback position.
- **Clear Pitch-Corrected Audio Across 1x–8x**: Built-in `1x / 2x / 3x / 4x / 6x / 8x` speed selector plus press-and-hold temporary boost (default `3x`, configurable to `2x / 3x / 4x / 6x` with zero center-screen HUD clutter). Powered by the `Sonic` audio processor so even `6x / 8x` retains intelligible speech while automatically dropping late non-reference frames to prevent stalls.
- **Quick-Jump Bar & Distraction-Free Touch Gestures**: Bottom `<< 10m / < 1m / < 10s / 10s > / 1m > / 10m >>` jump pills, center double-tap pause/resume without center overlay occlusion, left/right double-tap `15s` seek, duration-adaptive horizontal scrub, and vertical brightness/volume gestures.
- **Hybrid Device + USB OTG Scanner & Multi-Select Folder Visibility**: Scans internal storage and mounted Type-C USB drives / SD cards via a dual `MediaStore` + filesystem engine (automatically skipping `< 1 MB` cache fragments, with optional `.nomedia` scanning), adapts to a 2-column grid on tablets (`≥ 600dp`), dynamically updates the header title to the active scope/folder, and supports batch multi-select folder show/hide filtering.
- **Context-Aware Playlist Drawer & 3 Loop Modes**: Slide-out translucent playlist drawer locked to the current video's folder context (thumbnails, resolution badges, watch-progress bars, and newest/size/name sorting) with crisp vector toggles for **List Loop / Shuffle (full-round non-repeating) / Single Loop**.

---

## Download & Installation

Download the latest signed release `FastVideo-vX.Y.Z.apk` from the [**Releases Page**](https://github.com/Dante2055/FastVideo-Android/releases) (requires **Android 10 / API 29+**).

> **Note on Android Unknown-Source Prompts**:
> - Release APKs are signed with the developer's dedicated RSA release certificate using **APK Signature Scheme v1/v2/v3**.
> - Because FastVideo is an independent open-source utility distributed directly via GitHub rather than commercial app stores, custom ROMs (HyperOS/MIUI, ColorOS, OriginOS, HarmonyOS, Play Protect) may show a standard sideload prompt on first install.
> - FastVideo runs **100% locally on your device with zero analytics SDKs, zero background uploads, and zero user accounts**. Storage permission is requested solely to read/write local video files (default download path: `/sdcard/Download/FastVideo`). You can inspect the full source code and build the APK yourself at any time.

---

## Build from Source

### Prerequisites
- **JDK 17** or **JDK 21**
- **Android SDK** (`compileSdk = 35`, `minSdk = 29`)

### Build Commands

```bash
git clone https://github.com/Dante2055/FastVideo-Android.git
cd FastVideo-Android

# Build Debug APK
./gradlew assembleDebug

# Build Release APK (automatically falls back to debug signing if keystore.properties is absent)
./gradlew assembleRelease
```

To sign release builds with your own keystore, create an untracked `keystore.properties` in the project root:

```properties
storeFile=keystore/release.jks
storePassword=your_store_password
keyAlias=fastvideo
keyPassword=your_key_password
```

---

## Project Structure

```text
app/src/main/java/com/jinbit/fastvideo/
├── FastVideoApp.kt                 # Application entry & global repository initialization
├── download/
│   ├── DownloadRepository.kt       # Task persistence, bookmarks, folder visibility & settings state
│   ├── DownloadService.kt          # Foreground download service & live notification progress
│   └── HlsMuxDownloader.kt         # 1-32 thread HLS/MP4 engine, streaming mux, 64-seg .pack & 3-stage self-healing
├── model/
│   ├── LocalVideoScanner.kt        # Hybrid MediaStore + filesystem (incl. USB OTG / SD) video scanner
│   └── Models.kt                   # Media variants, download task models (with origin pageUrl) & storage paths
├── net/
│   ├── HttpClients.kt              # Shared high-concurrency OkHttp connection pool & header forwarding
│   ├── MpegTsSanitizer.kt          # Disguised image-header stripper & TS/fMP4/AAC payload integrity validator
│   └── StreamingMediaSupport.kt    # Streaming session headers & direct-link helpers
├── sniffer/
│   ├── AdBlocker.kt                # Network-layer ad/tracker blocker & anti-redirect guard
│   └── HlsSniffer.kt               # Concurrent HLS master/media playlist parser & MP4 Range duration prober
└── ui/
    ├── MainActivity.kt             # 3-tab shell (Browser / Downloads / Video Library) & external intent router
    ├── BrowserViewController.kt    # Multi-tab sniffer WebView, origin-page tab focus & flash-free DOM cleanup
    ├── BrowserSheets.kt            # Top-right multi-level popover stack & full-screen segmented settings
    ├── SniffBottomSheet.kt         # Multi-resolution sheet (instant stream / download / expired-link resume)
    ├── DownloadsViewController.kt  # Download queue cards, inline '来源 ›' jump & thread-picker popover
    ├── VideosViewController.kt     # Video library search, folder scope filter, tablet 2-col grid & jank-free thumbs
    └── PlayerActivity.kt           # Hardware-accelerated ExoPlayer, 1x-8x Sonic audio, jump bar & playlist drawer
```

---

## Disclaimer & License

1. This project is developed strictly for learning and researching Android streaming media protocols, multi-threaded network transport, and Media3 hardware decoding.
2. Please comply with applicable local laws and the terms of service of target websites. Only download media for personal study or where you hold proper authorization; never use this software for copyright infringement or commercial piracy.
3. Released under the [MIT License](LICENSE).
