package com.jinbit.fastvideo.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.LocalVideoScanner
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.StorageVolumeRoot
import com.jinbit.fastvideo.model.VideoFolderBucket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class VideosViewController(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val MODE_DOWNLOADED = "downloaded"
        private const val MODE_ALL_ENABLED = "all_enabled"
        private const val MODE_SINGLE_FOLDER = "single_folder"
    }

    private enum class SortMode { NEWEST, LARGEST, NAME }

    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvHeaderTitle: TextView
    private val tvSummary: TextView
    private val searchInput: EditText
    private val btnScopeFilter: FrameLayout
    private val ivScopeFilter: ImageView
    private val btnSort: TextView
    private val btnRefresh: TextView
    private val tvPermMsg: TextView
    private val btnPermGrant: TextView
    private val emptyView: TextView
    private val permBanner: LinearLayout
    private val gridManager: GridLayoutManager
    private val adapter = VideoAdapter()

    private var currentMode: String = DownloadRepository.getVideoLibraryMode()
    private var selectedFolderCanon: String = DownloadRepository.getSelectedVideoFolder()
    private var hiddenFolders: Set<String> = DownloadRepository.getHiddenVideoFolders()
    private var sortMode: SortMode = SortMode.NEWEST
    private var filterQuery: String = ""

    private var downloadedVideos: List<LocalVideoItem> = emptyList()
    private var allDeviceVideos: List<LocalVideoItem> = emptyList()
    private var folderBuckets: List<VideoFolderBucket> = emptyList()
    private var storageRoots: List<StorageVolumeRoot> = emptyList()
    private var hasScannedAllOnce: Boolean = false
    private var reloadJob: Job? = null

    private val memCache = object : LruCache<String, Bitmap>(28 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val durationCache = HashMap<String, Long>()
    private val metaDecodeSemaphore = Semaphore(3)

    init {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(10))
            isFocusable = true
            isFocusableInTouchMode = true
        }

        // Row 1: Title + Summary + Sort + Refresh
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        tvHeaderTitle = TextView(context).apply {
            text = resolveHeaderTitle()
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvHeaderTitle)
        tvSummary = TextView(context).apply {
            text = tr("正在扫描视频...", "Scanning videos...")
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvSummary)

        btnSort = chipBtn(sortChipText()) {
            val labels = listOf(
                tr("按最新时间排序", "Sort by newest"),
                tr("按文件大小排序", "Sort by size"),
                tr("按名称排序", "Sort by name")
            )
            BrowserSheets.showSingleChoicePopover(
                context = context,
                anchorView = btnSort,
                title = tr("排序方式", "Sort By"),
                options = labels,
                selectedIndex = sortMode.ordinal,
                widthDp = 264
            ) { which ->
                sortMode = SortMode.entries[which]
                btnSort.text = sortChipText()
                applyFilterAndSort()
            }
        }
        btnRefresh = chipBtn(tr("↻ 刷新", "↻ Refresh")) { reloadVideos(forceFullRescan = true) }

        titleRow.addView(
            titleCol,
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        )
        titleRow.addView(btnSort)
        titleRow.addView(btnRefresh, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        header.addView(titleRow)

        // Row 2: Search Input + Right-side Folder Scope & Filter Button (no middle capsule row!)
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }

        searchInput = EditText(context).apply {
            hint = tr("🔍 搜索视频名称...", "🔍 Search video name...")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor("#1A1D1F"))
            setHintTextColor(Color.parseColor("#8A9099"))
            isSingleLine = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F1F3F6"))
                cornerRadius = dp(18).toFloat()
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    filterQuery = s?.toString()?.trim().orEmpty()
                    applyFilterAndSort()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        ivScopeFilter = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
        }
        btnScopeFilter = FrameLayout(context).apply {
            contentDescription = tr("切换视频目录范围", "Switch video folder scope")
            isClickable = true
            isFocusable = true
            addView(ivScopeFilter, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnClickListener { openScopePopover() }
        }
        syncScopeFilterButtonUi()

        searchRow.addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        searchRow.addView(
            btnScopeFilter,
            LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                leftMargin = dp(8)
            }
        )
        header.addView(searchRow)

        rootView.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Optional All-Files-Access Permission Banner (shown only if full storage permission is missing in all-videos mode)
        permBanner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FEF3C7"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#FDE68A"))
            }
            visibility = View.GONE
            tvPermMsg = TextView(context).apply {
                text = tr("未开启所有文件访问权限，部分目录及外接 U 盘视频可能无法显示", "All-files access not granted; some folders or USB drives may be hidden")
                setTextColor(Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            }
            btnPermGrant = TextView(context).apply {
                text = tr("去开启", "Grant")
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#D97706"))
                    cornerRadius = dp(12).toFloat()
                }
                setOnClickListener { openAllFilesAccessSettings() }
            }
            addView(tvPermMsg, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            addView(btnPermGrant)
        }
        rootView.addView(permBanner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            topMargin = dp(8)
        })

        // Main RecyclerView (Adaptive 1-column on phones, 2-column grid on tablets >= 600dp)
        val bodyFrame = FrameLayout(context)
        gridManager = GridLayoutManager(context, computeSpanCount())
        val rv = RecyclerView(context).apply {
            layoutManager = gridManager
            adapter = this@VideosViewController.adapter
            setPadding(dp(8), dp(8), dp(8), dp(16))
            clipToPadding = false
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State
                ) {
                    val gap = dp(4)
                    outRect.left = gap
                    outRect.right = gap
                    outRect.top = gap
                    outRect.bottom = gap
                }
            })
        }

        rootView.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val wPx = right - left
            if (wPx > 0 && wPx != (oldRight - oldLeft)) {
                val wDp = wPx / context.resources.displayMetrics.density
                val desiredSpans = if (wDp >= 600f) 2 else 1
                if (gridManager.spanCount != desiredSpans) {
                    gridManager.spanCount = desiredSpans
                    adapter.notifyDataSetChanged()
                }
            }
        }

        emptyView = TextView(context).apply {
            text = tr("目录中暂无视频文件", "No videos in this folder")
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
        }
        bodyFrame.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(emptyView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootView.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    fun handleBackPressed(): Boolean {
        if (currentMode == MODE_SINGLE_FOLDER) {
            currentMode = MODE_ALL_ENABLED
            selectedFolderCanon = ""
            DownloadRepository.setVideoLibraryMode(currentMode, "")
            syncScopeFilterButtonUi()
            applyFilterAndSort()
            return true
        }
        return false
    }

    private fun computeSpanCount(): Int {
        return if (context.resources.configuration.screenWidthDp >= 600) 2 else 1
    }

    private fun sortChipText(): String = when (sortMode) {
        SortMode.NEWEST -> tr("最新 ▾", "Newest ▾")
        SortMode.LARGEST -> tr("大小 ▾", "Size ▾")
        SortMode.NAME -> tr("名称 ▾", "Name ▾")
    }

    fun refreshLanguageTexts() {
        btnSort.text = sortChipText()
        btnRefresh.text = tr("↻ 刷新", "↻ Refresh")
        searchInput.hint = tr("🔍 搜索视频名称...", "🔍 Search video name...")
        btnScopeFilter.contentDescription = tr("切换视频目录范围", "Switch video folder scope")
        tvPermMsg.text = tr("未开启所有文件访问权限，部分目录及外接 U 盘视频可能无法显示", "All-files access not granted; some folders or USB drives may be hidden")
        btnPermGrant.text = tr("去开启", "Grant")
        applyFilterAndSort()
    }

    private fun resolveHeaderTitle(): String {
        return when (currentMode) {
            MODE_DOWNLOADED -> tr("FastVideo 下载", "FastVideo Downloads")
            MODE_SINGLE_FOLDER -> {
                val bucketName = folderBuckets.firstOrNull { it.canonicalPath == selectedFolderCanon }?.folderName
                bucketName?.takeIf { it.isNotBlank() }
                    ?: File(selectedFolderCanon).name.ifBlank { tr("所有视频", "All Videos") }
            }
            else -> tr("所有视频", "All Videos")
        }
    }

    private fun syncScopeFilterButtonUi() {
        val isCustom = (currentMode != MODE_DOWNLOADED)
        val tint = Color.parseColor(if (isCustom) "#18B368" else "#475569")
        ivScopeFilter.setImageDrawable(createFolderFilterIconDrawable(tint))
        btnScopeFilter.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (isCustom) "#E6F8EE" else "#F1F3F6"))
            cornerRadius = dp(12).toFloat()
            if (isCustom) {
                setStroke(dp(1), Color.parseColor("#9CE5BF"))
            }
        }
    }

    private fun openScopePopover() {
        if (!hasScannedAllOnce) {
            scope.launch {
                val (roots, full) = withContext(Dispatchers.IO) {
                    val rts = LocalVideoScanner.discoverStorageRoots(context)
                    val list = LocalVideoScanner.scanAllDeviceVideos(
                        context = context,
                        includeHiddenAndNomedia = DownloadRepository.isScanHiddenDirsEnabled(),
                        durationFallback = durationCache
                    )
                    rts to list
                }
                storageRoots = roots
                allDeviceVideos = full
                folderBuckets = LocalVideoScanner.groupVideosByFolder(full, roots)
                hasScannedAllOnce = true
                showScopePopoverInternal()
            }
        } else {
            showScopePopoverInternal()
        }
    }

    private fun showScopePopoverInternal() {
        BrowserSheets.showVideoLibraryScopePopover(
            context = context,
            anchorView = btnScopeFilter,
            currentModeProvider = { currentMode },
            selectedFolderProvider = { selectedFolderCanon },
            allBucketsProvider = { folderBuckets },
            hiddenFoldersProvider = { hiddenFolders },
            onSelectDownloaded = {
                currentMode = MODE_DOWNLOADED
                selectedFolderCanon = ""
                DownloadRepository.setVideoLibraryMode(currentMode, "")
                syncScopeFilterButtonUi()
                applyFilterAndSort()
            },
            onSelectAllEnabled = {
                currentMode = MODE_ALL_ENABLED
                selectedFolderCanon = ""
                DownloadRepository.setVideoLibraryMode(currentMode, "")
                syncScopeFilterButtonUi()
                applyFilterAndSort()
            },
            onSelectSingleFolder = { bucket ->
                currentMode = MODE_SINGLE_FOLDER
                selectedFolderCanon = bucket.canonicalPath
                DownloadRepository.setVideoLibraryMode(currentMode, selectedFolderCanon)
                syncScopeFilterButtonUi()
                applyFilterAndSort()
            },
            onSaveHiddenFolders = { updatedHidden ->
                hiddenFolders = updatedHidden
                DownloadRepository.setHiddenVideoFolders(updatedHidden)
                if (currentMode == MODE_DOWNLOADED ||
                    (currentMode == MODE_SINGLE_FOLDER && selectedFolderCanon in updatedHidden)
                ) {
                    currentMode = MODE_ALL_ENABLED
                    selectedFolderCanon = ""
                    DownloadRepository.setVideoLibraryMode(currentMode, "")
                }
                syncScopeFilterButtonUi()
                applyFilterAndSort()
            }
        )
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            } catch (_: Exception) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }
    }

    fun reloadVideos(forceFullRescan: Boolean = false) {
        reloadJob?.cancel()
        hiddenFolders = DownloadRepository.getHiddenVideoFolders()
        tvHeaderTitle.text = resolveHeaderTitle()
        reloadJob = scope.launch {
            if (downloadedVideos.isEmpty() && allDeviceVideos.isEmpty()) {
                tvSummary.text = tr("正在扫描视频...", "Scanning videos...")
            }

            // Stage 1: Instant scan of FastVideo's own download folder (<3ms) so default view paints immediately
            if (currentMode == MODE_DOWNLOADED) {
                val dl = withContext(Dispatchers.IO) {
                    LocalVideoScanner.scanDownloadedVideos(durationCache)
                }
                downloadedVideos = dl
                applyFilterAndSort()

                // Stage 2: Pre-warm full device folder list once quietly on IO (avoid re-walking 256GB on every onResume!)
                if (!hasScannedAllOnce || forceFullRescan) {
                    val (roots, full) = withContext(Dispatchers.IO) {
                        val rts = LocalVideoScanner.discoverStorageRoots(context)
                        val list = LocalVideoScanner.scanAllDeviceVideos(
                            context = context,
                            includeHiddenAndNomedia = DownloadRepository.isScanHiddenDirsEnabled(),
                            durationFallback = durationCache
                        )
                        rts to list
                    }
                    storageRoots = roots
                    allDeviceVideos = full
                    folderBuckets = LocalVideoScanner.groupVideosByFolder(full, roots)
                    hasScannedAllOnce = true
                }
            } else {
                val (dl, roots, full) = withContext(Dispatchers.IO) {
                    val d = LocalVideoScanner.scanDownloadedVideos(durationCache)
                    val rts = LocalVideoScanner.discoverStorageRoots(context)
                    val list = LocalVideoScanner.scanAllDeviceVideos(
                        context = context,
                        includeHiddenAndNomedia = DownloadRepository.isScanHiddenDirsEnabled(),
                        durationFallback = durationCache
                    )
                    Triple(d, rts, list)
                }
                downloadedVideos = dl
                storageRoots = roots
                allDeviceVideos = full
                folderBuckets = LocalVideoScanner.groupVideosByFolder(full, roots)
                hasScannedAllOnce = true
                applyFilterAndSort()
            }
        }
    }

    private fun applyFilterAndSort() {
        val hasFullPerm = LocalVideoScanner.hasAllFilesAccess(context)
        permBanner.visibility = if (currentMode != MODE_DOWNLOADED && !hasFullPerm) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val statPath = if (currentMode == MODE_SINGLE_FOLDER && selectedFolderCanon.isNotBlank() && File(selectedFolderCanon).exists()) {
            selectedFolderCanon
        } else {
            Environment.getExternalStorageDirectory().path
        }
        val freeBytes = try {
            StatFs(statPath).availableBytes
        } catch (_: Exception) {
            0L
        }
        val q = filterQuery.lowercase()

        when (currentMode) {
            MODE_DOWNLOADED -> {
                tvHeaderTitle.text = tr("FastVideo 下载", "FastVideo Downloads")
                val list = sortVideos(
                    if (q.isEmpty()) downloadedVideos
                    else downloadedVideos.filter { it.name.lowercase().contains(q) }
                )
                adapter.submit(list, showFolderTag = false)
                emptyView.text = if (q.isNotEmpty()) {
                    tr("未找到匹配「$filterQuery」的视频", "No videos matching \"$filterQuery\"")
                } else {
                    tr("FastVideo 下载目录暂无视频\n点击搜索框右侧目录图标可切换查看全机与外接 U 盘视频", "No downloaded videos yet\nTap the folder icon on the right to view all device & USB videos")
                }
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                val totalBytes = downloadedVideos.sumOf { it.sizeBytes }
                tvSummary.text = tr(
                    "共 ${downloadedVideos.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                    "${downloadedVideos.size} videos (${StoragePaths.formatBytes(totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                )
            }

            MODE_SINGLE_FOLDER -> {
                val activeBucket = folderBuckets.firstOrNull {
                    it.canonicalPath == selectedFolderCanon && it.canonicalPath !in hiddenFolders
                }
                if (activeBucket == null) {
                    currentMode = MODE_ALL_ENABLED
                    selectedFolderCanon = ""
                    DownloadRepository.setVideoLibraryMode(currentMode, "")
                    syncScopeFilterButtonUi()
                    applyFilterAndSort()
                    return
                }
                tvHeaderTitle.text = activeBucket.folderName
                val list = sortVideos(
                    if (q.isEmpty()) activeBucket.videos
                    else activeBucket.videos.filter { it.name.lowercase().contains(q) }
                )
                adapter.submit(list, showFolderTag = false)
                emptyView.text = if (q.isNotEmpty()) {
                    tr("该目录下未找到匹配视频", "No matching videos in this folder")
                } else {
                    tr("该目录暂无视频", "No videos in this folder")
                }
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                tvSummary.text = tr(
                    "共 ${activeBucket.videos.size} 部 (${StoragePaths.formatBytes(activeBucket.totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                    "${activeBucket.videos.size} videos (${StoragePaths.formatBytes(activeBucket.totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                )
            }

            else -> {
                tvHeaderTitle.text = tr("所有视频", "All Videos")
                val enabledBuckets = folderBuckets.filter { it.canonicalPath !in hiddenFolders }
                val enabledRaw = enabledBuckets.flatMap { it.videos }
                val list = sortVideos(
                    if (q.isEmpty()) enabledRaw
                    else enabledRaw.filter {
                        it.name.lowercase().contains(q) || it.folderLabel.lowercase().contains(q)
                    }
                )
                adapter.submit(list, showFolderTag = true)
                emptyView.text = when {
                    q.isNotEmpty() -> tr("未找到匹配「$filterQuery」的视频", "No videos matching \"$filterQuery\"")
                    folderBuckets.isNotEmpty() && enabledBuckets.isEmpty() ->
                        tr("所有目录均已被隐藏\n点击搜索框右侧目录按钮可重新勾选要显示的文件夹", "All folders are hidden\nTap the folder filter icon to re-enable folders")
                    else -> tr("设备中暂无可播放的视频文件", "No playable video files on device")
                }
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                val totalBytes = enabledRaw.sumOf { it.sizeBytes }
                tvSummary.text = tr(
                    "共 ${enabledRaw.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}",
                    "${enabledRaw.size} videos (${StoragePaths.formatBytes(totalBytes)}) · Free ${StoragePaths.formatBytes(freeBytes)}"
                )
            }
        }
    }

    private fun sortVideos(input: List<LocalVideoItem>): List<LocalVideoItem> {
        return when (sortMode) {
            SortMode.NEWEST -> input.sortedByDescending { it.lastModified }
            SortMode.LARGEST -> input.sortedByDescending { it.sizeBytes }
            SortMode.NAME -> input.sortedBy { it.name.lowercase() }
        }
    }

    private fun launchVideoWithCurrentScope(item: LocalVideoItem) {
        when (currentMode) {
            MODE_DOWNLOADED -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_DOWNLOADED
                )
            }
            MODE_SINGLE_FOLDER -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_FOLDER,
                    playlistFolder = item.file.parentFile?.absolutePath
                )
            }
            else -> {
                // When playing from "所有视频", lock playlist to that video's own folder so episode/series auto-next stays clean
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_FOLDER,
                    playlistFolder = item.file.parentFile?.absolutePath
                )
            }
        }
    }

    private inner class VideoAdapter : RecyclerView.Adapter<VideoVH>() {
        private var items: List<LocalVideoItem> = emptyList()
        private var showFolder: Boolean = false

        fun submit(newItems: List<LocalVideoItem>, showFolderTag: Boolean) {
            items = newItems
            showFolder = showFolderTag
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoVH {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#ECEFF3"))
                }
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            return VideoVH(row)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VideoVH, position: Int) {
            holder.bind(items[position], showFolder)
        }
    }

    private inner class VideoVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val ivThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#1E2228"))
        }
        private val resBadgeBg = GradientDrawable().apply {
            cornerRadius = dp(4).toFloat()
        }
        private val tvResBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.6f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(5), dp(2), dp(5), dp(2))
            background = resBadgeBg
            visibility = View.GONE
        }
        private val tvDurBadge = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                setColor(0xAA000000.toInt())
                cornerRadius = dp(4).toFloat()
            }
            visibility = View.GONE
        }
        private val tvName = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val tvMeta = TextView(context).apply {
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        private val btnMore = TextView(context).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        private var boundPath: String = ""
        private var thumbJob: Job? = null

        init {
            val thumbWrap = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E2228"))
                    cornerRadius = dp(8).toFloat()
                }
                clipToOutline = true
            }
            thumbWrap.addView(ivThumb, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            thumbWrap.addView(
                tvResBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(5)
                    topMargin = dp(5)
                }
            )
            thumbWrap.addView(
                tvDurBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(5)
                    bottomMargin = dp(5)
                }
            )

            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(6), 0)
            }
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)

            row.addView(thumbWrap, LinearLayout.LayoutParams(dp(132), dp(76)))
            row.addView(infoCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(btnMore)
        }

        fun bind(item: LocalVideoItem, showFolderTag: Boolean) {
            boundPath = item.file.absolutePath
            tvName.text = item.name
            val resumeMs = DownloadRepository.getResumePosition(boundPath)
            val resumeText = if (resumeMs > 5_000L) {
                tr(" · 上次看到 ${StoragePaths.formatDurationSec(resumeMs / 1000L)}", " · Watched ${StoragePaths.formatDurationSec(resumeMs / 1000L)}")
            } else ""
            val folderPart = if (showFolderTag && item.folderLabel.isNotBlank()) {
                " · ${item.folderLabel}"
            } else ""
            tvMeta.text = "${StoragePaths.formatBytes(item.sizeBytes)} · ${item.file.extension.uppercase()}$folderPart$resumeText"

            val cachedMeta = DownloadRepository.getCachedVideoMeta(boundPath, item.sizeBytes)
            val cachedBmp = memCache.get(boundPath)
            val cachedDur = cachedMeta?.durationMs?.takeIf { it > 0L }
                ?: durationCache[boundPath]?.takeIf { it > 0L }
                ?: item.durationMs
            val resLabel = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: item.resolution
            thumbJob?.cancel()
            thumbJob = null
            if (cachedBmp != null && (cachedDur > 0L || cachedMeta != null)) {
                ivThumb.setImageBitmap(cachedBmp)
            } else {
                if (cachedBmp != null) ivThumb.setImageBitmap(cachedBmp) else ivThumb.setImageDrawable(null)
                thumbJob = decodeThumbnailForView(item, boundPath) { bmp, durMs, decodedRes ->
                    if (boundPath == item.file.absolutePath) {
                        if (bmp != null) ivThumb.setImageBitmap(bmp)
                        bindResolutionBadge(item.resolution.ifBlank { decodedRes })
                        if (durMs > 0L) {
                            tvDurBadge.text = StoragePaths.formatDurationSec(durMs / 1000L)
                            tvDurBadge.visibility = View.VISIBLE
                        }
                    }
                }
            }

            bindResolutionBadge(resLabel)
            if (cachedDur > 0L) {
                tvDurBadge.text = StoragePaths.formatDurationSec(cachedDur / 1000L)
                tvDurBadge.visibility = View.VISIBLE
            } else {
                tvDurBadge.visibility = View.GONE
            }

            row.setOnClickListener {
                launchVideoWithCurrentScope(item)
            }
            btnMore.setOnClickListener {
                showVideoMenu(item, btnMore)
            }
        }

        private fun bindResolutionBadge(res: String) {
            if (res.isBlank()) {
                tvResBadge.visibility = View.GONE
                return
            }
            tvResBadge.text = res
            val strokePx = dp(1).coerceAtLeast(1)
            val (textColor, fillColor, strokeColor) = when (res) {
                "4K", "2K" -> Triple(0xFFFFD166.toInt(), 0xCC0D1117.toInt(), 0x55FFD166)
                "1080P" -> Triple(0xFF38F29B.toInt(), 0xCC0B1411.toInt(), 0x5022E58A)
                else -> Triple(0xFFE6ECF2.toInt(), 0xC80E1318.toInt(), 0x36FFFFFF)
            }
            tvResBadge.setTextColor(textColor)
            resBadgeBg.setColor(fillColor)
            resBadgeBg.setStroke(strokePx, strokeColor)
            tvResBadge.visibility = View.VISIBLE
        }
    }

    private fun decodeThumbnailForView(
        item: LocalVideoItem,
        path: String,
        onReady: (Bitmap?, Long, String) -> Unit
    ): Job {
        return scope.launch {
            val (bmp, durMs, resLabel) = withContext(Dispatchers.IO) {
                val thumbDir = File(context.cacheDir, "video_thumbs").apply { mkdirs() }
                val cacheFile = File(thumbDir, "th_${path.hashCode()}_${item.sizeBytes}.jpg")
                val cachedMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
                var dur = cachedMeta?.durationMs?.takeIf { it > 0L }
                    ?: durationCache[path]?.takeIf { it > 0L }
                    ?: item.durationMs
                var res = cachedMeta?.resolution?.takeIf { it.isNotBlank() } ?: item.resolution
                var bitmap: Bitmap? = memCache.get(path) ?: if (cacheFile.exists()) {
                    BitmapFactory.decodeFile(cacheFile.absolutePath)
                } else null

                if (bitmap == null || dur <= 0L || res.isBlank()) {
                    metaDecodeSemaphore.withPermit {
                        val mmr = MediaMetadataRetriever()
                        try {
                            mmr.setDataSource(path)
                            if (dur <= 0L) {
                                dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                            }
                            var vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                            var vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                            if (bitmap == null || vw <= 0 || vh <= 0) {
                                val frameAt = if (dur > 20_000L) 10_000_000L else 1_000_000L
                                val targetW = 320
                                val targetH = if (vw > 0 && vh > 0) {
                                    ((vh.toFloat() / vw) * targetW).toInt().coerceAtLeast(180)
                                } else 180
                                val scaled = if (vw > 0 && vh > 0) {
                                    mmr.getScaledFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH)
                                } else {
                                    val raw = mmr.getFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                    if (raw != null) {
                                        vw = raw.width
                                        vh = raw.height
                                        val h2 = ((vh.toFloat() / vw.coerceAtLeast(1)) * targetW).toInt().coerceAtLeast(180)
                                        val s = Bitmap.createScaledBitmap(raw, targetW, h2, true)
                                        if (s !== raw) raw.recycle()
                                        s
                                    } else null
                                }
                                if (scaled != null && bitmap == null) {
                                    bitmap = scaled
                                    FileOutputStream(cacheFile).use { fos ->
                                        scaled.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                                    }
                                }
                            }
                            val computedRes = StoragePaths.resolutionLabelOf(vw, vh)
                            if (computedRes.isNotBlank()) {
                                res = computedRes
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { mmr.release() } catch (_: Exception) {}
                        }
                    }
                }
                if (res.isBlank()) {
                    res = StoragePaths.guessResolutionFromName(item.name)
                }
                if (dur > 0L || res.isNotBlank()) {
                    DownloadRepository.putCachedVideoMeta(path, item.sizeBytes, dur.coerceAtLeast(0L), res)
                }
                Triple(bitmap, dur, res)
            }
            if (bmp != null) memCache.put(path, bmp)
            if (durMs > 0L) durationCache[path] = durMs
            item.durationMs = durMs
            if (resLabel.isNotBlank()) item.resolution = resLabel
            onReady(bmp, durMs, resLabel)
        }
    }

    private fun showVideoMenu(item: LocalVideoItem, anchorView: View) {
        BrowserSheets.showVideoItemActionsPopover(
            context = context,
            anchorView = anchorView,
            videoName = item.name,
            fileDisplayName = item.file.name,
            fileSizeLabel = StoragePaths.formatBytes(item.sizeBytes),
            onPlay = {
                launchVideoWithCurrentScope(item)
            },
            onRename = { rawName ->
                val newBase = StoragePaths.sanitizeFileName(rawName)
                val dest = File(item.file.parentFile, "$newBase.${item.file.extension}")
                if (item.file.renameTo(dest)) {
                    reloadVideos()
                } else {
                    Toast.makeText(context, tr("重命名失败", "Rename failed"), Toast.LENGTH_SHORT).show()
                }
            },
            onDelete = {
                val srt = File(item.file.parentFile, "${item.file.nameWithoutExtension}.srt")
                if (srt.exists()) srt.delete()
                if (item.file.delete()) {
                    Toast.makeText(context, tr("已删除并释放空间", "File deleted"), Toast.LENGTH_SHORT).show()
                    reloadVideos()
                } else {
                    Toast.makeText(context, tr("删除失败，请检查所有文件管理权限", "Delete failed · Check storage permission"), Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun createFolderFilterIconDrawable(color: Int): Drawable {
        val density = context.resources.displayMetrics.density
        fun dpF(v: Float) = v * density
        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.7f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val path = Path()

            override fun getIntrinsicWidth(): Int = (20 * density).toInt()
            override fun getIntrinsicHeight(): Int = (20 * density).toInt()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                // Crisp folder outline with two subtle filter sliders inside
                path.reset()
                path.moveTo(cx - dpF(6.8f), cy - dpF(5.2f))
                path.lineTo(cx - dpF(1.8f), cy - dpF(5.2f))
                path.lineTo(cx + dpF(0.2f), cy - dpF(3.2f))
                path.lineTo(cx + dpF(6.8f), cy - dpF(3.2f))
                path.lineTo(cx + dpF(6.8f), cy + dpF(5.4f))
                path.lineTo(cx - dpF(6.8f), cy + dpF(5.4f))
                path.close()
                canvas.drawPath(path, stroke)

                canvas.drawLine(cx - dpF(3.4f), cy + dpF(0.2f), cx + dpF(3.4f), cy + dpF(0.2f), stroke)
                canvas.drawLine(cx - dpF(3.4f), cy + dpF(2.8f), cx + dpF(1.4f), cy + dpF(2.8f), stroke)
            }

            override fun setAlpha(alpha: Int) {
                stroke.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                stroke.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun chipBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8F8F0"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
