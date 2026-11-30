package com.jinbit.fastvideo.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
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
    private enum class LibraryScope { DOWNLOADED, FOLDERS, ALL_VIDEOS }
    private enum class SortMode { NEWEST, LARGEST, NAME }

    private sealed class GridEntry {
        data class FolderEntry(val bucket: VideoFolderBucket) : GridEntry()
        data class VideoEntry(val item: LocalVideoItem, val showFolderTag: Boolean) : GridEntry()
    }

    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvSummary: TextView
    private val searchInput: EditText
    private val btnSort: TextView
    private val emptyView: TextView
    private val permBanner: LinearLayout
    private val folderBackBar: LinearLayout
    private val tvFolderBackTitle: TextView
    private val scopePills = ArrayList<TextView>(3)
    private val gridManager: GridLayoutManager
    private val adapter = LibraryAdapter()

    private var currentScope: LibraryScope =
        LibraryScope.entries[DownloadRepository.getVideoLibraryScope()]
    private var sortMode: SortMode = SortMode.NEWEST
    private var filterQuery: String = ""
    private var openedFolderCanonical: String? = null

    private var downloadedVideos: List<LocalVideoItem> = emptyList()
    private var allDeviceVideos: List<LocalVideoItem> = emptyList()
    private var folderBuckets: List<VideoFolderBucket> = emptyList()
    private var storageRoots: List<StorageVolumeRoot> = emptyList()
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
        titleCol.addView(TextView(context).apply {
            text = "本地视频库"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        tvSummary = TextView(context).apply {
            text = "正在扫描视频..."
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        titleCol.addView(tvSummary)

        btnSort = chipBtn("最新 ▾") {
            val labels = listOf("按最新时间排序", "按文件大小排序", "按名称排序")
            BrowserSheets.showSingleChoicePopover(
                context = context,
                anchorView = btnSort,
                title = "排序方式",
                options = labels,
                selectedIndex = sortMode.ordinal,
                widthDp = 264
            ) { which ->
                sortMode = SortMode.entries[which]
                btnSort.text = when (sortMode) {
                    SortMode.NEWEST -> "最新 ▾"
                    SortMode.LARGEST -> "大小 ▾"
                    SortMode.NAME -> "名称 ▾"
                }
                applyFilterAndSort()
            }
        }
        val btnRefresh = chipBtn("↻ 刷新") { reloadVideos() }

        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        titleRow.addView(btnSort)
        titleRow.addView(btnRefresh, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        header.addView(titleRow)

        // Row 2: 3-Scope Segmented Capsule Bar (FastVideo 下载 | 按文件夹 | 全部视频)
        val scopeTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F6"))
                cornerRadius = dp(11).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        val scopeLabels = listOf("FastVideo 下载", "按文件夹", "全部视频")
        scopeLabels.forEachIndexed { idx, label ->
            val pill = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val targetScope = LibraryScope.entries[idx]
                    if (currentScope != targetScope || (targetScope == LibraryScope.FOLDERS && openedFolderCanonical != null)) {
                        currentScope = targetScope
                        openedFolderCanonical = null
                        DownloadRepository.setVideoLibraryScope(idx)
                        syncScopeCapsuleStyles()
                        if (targetScope != LibraryScope.DOWNLOADED && allDeviceVideos.isEmpty()) {
                            reloadVideos()
                        } else {
                            applyFilterAndSort()
                        }
                    }
                }
            }
            scopePills.add(pill)
            scopeTrack.addView(
                pill,
                LinearLayout.LayoutParams(0, dp(33), 1f).apply {
                    if (idx > 0) leftMargin = dp(2)
                }
            )
        }
        syncScopeCapsuleStyles()
        header.addView(scopeTrack)

        // Row 3: Search Input
        searchInput = EditText(context).apply {
            hint = "🔍 搜索视频或文件夹名称..."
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
        header.addView(searchInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(9)
        })

        rootView.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Optional All-Files-Access Permission Banner (shown only if full storage permission is missing)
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
            val tvMsg = TextView(context).apply {
                text = "未开启所有文件访问权限，部分目录及外接 U 盘视频可能无法显示"
                setTextColor(Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            }
            val btnGrant = TextView(context).apply {
                text = "去开启"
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
            addView(tvMsg, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            addView(btnGrant)
        }
        rootView.addView(permBanner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            topMargin = dp(8)
        })

        // In-place Folder Breadcrumb Back Bar (when inside a folder in 按文件夹 mode)
        folderBackBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(11).toFloat()
                setStroke(dp(1), Color.parseColor("#E6ECF2"))
            }
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                openedFolderCanonical = null
                applyFilterAndSort()
            }
        }
        val tvBackChip = TextView(context).apply {
            text = "‹ 返回目录"
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(2), dp(10), dp(2))
        }
        tvFolderBackTitle = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        folderBackBar.addView(tvBackChip)
        folderBackBar.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#E6ECF2"))
        }, LinearLayout.LayoutParams(dp(1), dp(14)).apply { rightMargin = dp(10) })
        folderBackBar.addView(tvFolderBackTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        rootView.addView(folderBackBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            topMargin = dp(8)
        })

        // Main RecyclerView (Adaptive 1-column on phones, 2-column grid on tablets >= 600dp)
        val bodyFrame = FrameLayout(context)
        val initialSpans = computeSpanCount()
        gridManager = GridLayoutManager(context, initialSpans)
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

        // Auto-adapt spanCount when tablet rotates or split-screen resizes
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
            text = "当前分类暂无视频文件"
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
        if (currentScope == LibraryScope.FOLDERS && openedFolderCanonical != null) {
            openedFolderCanonical = null
            applyFilterAndSort()
            return true
        }
        return false
    }

    private fun computeSpanCount(): Int {
        val cfg = context.resources.configuration
        return if (cfg.screenWidthDp >= 600) 2 else 1
    }

    private fun syncScopeCapsuleStyles() {
        scopePills.forEachIndexed { idx, tv ->
            val active = (idx == currentScope.ordinal)
            tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#475569"))
            tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.background = GradientDrawable().apply {
                setColor(if (active) Color.parseColor("#18B368") else Color.TRANSPARENT)
                cornerRadius = dp(9).toFloat()
            }
        }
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

    fun reloadVideos() {
        reloadJob?.cancel()
        val scanAllNeeded = currentScope != LibraryScope.DOWNLOADED
        reloadJob = scope.launch {
            if (downloadedVideos.isEmpty() && allDeviceVideos.isEmpty()) {
                tvSummary.text = "正在扫描视频..."
            }
            val (dlList, roots, fullList) = withContext(Dispatchers.IO) {
                val dl = LocalVideoScanner.scanDownloadedVideos(durationCache)
                val rts = LocalVideoScanner.discoverStorageRoots(context)
                val full = if (scanAllNeeded) {
                    LocalVideoScanner.scanAllDeviceVideos(
                        context = context,
                        includeHiddenAndNomedia = DownloadRepository.isScanHiddenDirsEnabled(),
                        durationFallback = durationCache
                    )
                } else {
                    allDeviceVideos
                }
                Triple(dl, rts, full)
            }
            downloadedVideos = dlList
            storageRoots = roots
            if (scanAllNeeded) {
                allDeviceVideos = fullList
                folderBuckets = LocalVideoScanner.groupVideosByFolder(fullList, roots)
            }
            applyFilterAndSort()
        }
    }

    private fun applyFilterAndSort() {
        val hasFullPerm = LocalVideoScanner.hasAllFilesAccess(context)
        permBanner.visibility = if (currentScope != LibraryScope.DOWNLOADED && !hasFullPerm) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val freeBytes = try {
            StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        } catch (_: Exception) {
            0L
        }
        val q = filterQuery.lowercase()

        when (currentScope) {
            LibraryScope.DOWNLOADED -> {
                folderBackBar.visibility = View.GONE
                val list = sortVideos(
                    if (q.isEmpty()) downloadedVideos
                    else downloadedVideos.filter { it.name.lowercase().contains(q) }
                )
                adapter.submit(list.map { GridEntry.VideoEntry(it, showFolderTag = false) })
                emptyView.text = if (q.isNotEmpty()) {
                    "未找到匹配「$filterQuery」的视频"
                } else {
                    "FastVideo 下载目录暂无视频\n切换到上方「按文件夹」或「全部视频」可浏览全机与外接 U 盘片源"
                }
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                val totalBytes = downloadedVideos.sumOf { it.sizeBytes }
                tvSummary.text = "已下载 ${downloadedVideos.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}"
            }

            LibraryScope.FOLDERS -> {
                val activeFolder = openedFolderCanonical?.let { targetCanon ->
                    folderBuckets.firstOrNull { it.canonicalPath == targetCanon }
                }
                if (activeFolder == null) {
                    openedFolderCanonical = null
                    folderBackBar.visibility = View.GONE
                    var buckets = if (q.isEmpty()) {
                        folderBuckets
                    } else {
                        folderBuckets.filter { b ->
                            b.folderName.lowercase().contains(q) ||
                                b.displayPath.lowercase().contains(q) ||
                                b.videos.any { it.name.lowercase().contains(q) }
                        }
                    }
                    buckets = when (sortMode) {
                        SortMode.NEWEST -> buckets.sortedByDescending { it.latestModified }
                        SortMode.LARGEST -> buckets.sortedByDescending { it.totalBytes }
                        SortMode.NAME -> buckets.sortedBy { it.folderName.lowercase() }
                    }
                    adapter.submit(buckets.map { GridEntry.FolderEntry(it) })
                    emptyView.text = if (q.isNotEmpty()) "未找到匹配的文件夹或视频" else "未扫描到本地视频文件夹"
                    emptyView.visibility = if (buckets.isEmpty()) View.VISIBLE else View.GONE
                    val totalVids = allDeviceVideos.size
                    val totalBytes = allDeviceVideos.sumOf { it.sizeBytes }
                    tvSummary.text = "${folderBuckets.size} 个目录 · 共 $totalVids 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}"
                } else {
                    folderBackBar.visibility = View.VISIBLE
                    tvFolderBackTitle.text = "${activeFolder.displayPath} (${activeFolder.videos.size} 部)"
                    val list = sortVideos(
                        if (q.isEmpty()) activeFolder.videos
                        else activeFolder.videos.filter { it.name.lowercase().contains(q) }
                    )
                    adapter.submit(list.map { GridEntry.VideoEntry(it, showFolderTag = false) })
                    emptyView.text = "该文件夹下未找到匹配视频"
                    emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    tvSummary.text = "${activeFolder.folderName} · ${activeFolder.videos.size} 部 (${StoragePaths.formatBytes(activeFolder.totalBytes)})"
                }
            }

            LibraryScope.ALL_VIDEOS -> {
                folderBackBar.visibility = View.GONE
                val list = sortVideos(
                    if (q.isEmpty()) allDeviceVideos
                    else allDeviceVideos.filter {
                        it.name.lowercase().contains(q) || it.folderLabel.lowercase().contains(q)
                    }
                )
                adapter.submit(list.map { GridEntry.VideoEntry(it, showFolderTag = true) })
                emptyView.text = if (q.isNotEmpty()) "未找到匹配「$filterQuery」的视频" else "设备中暂无可播放的视频文件"
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                val totalBytes = allDeviceVideos.sumOf { it.sizeBytes }
                tvSummary.text = "全机共 ${allDeviceVideos.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}"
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
        when (currentScope) {
            LibraryScope.DOWNLOADED -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_DOWNLOADED
                )
            }
            LibraryScope.FOLDERS -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_FOLDER,
                    playlistFolder = item.file.parentFile?.absolutePath
                )
            }
            LibraryScope.ALL_VIDEOS -> {
                PlayerActivity.launchLocal(
                    context = context,
                    file = item.file,
                    playlistMode = PlayerActivity.PLAYLIST_MODE_ALL
                )
            }
        }
    }

    private inner class LibraryAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var entries: List<GridEntry> = emptyList()

        fun submit(newEntries: List<GridEntry>) {
            entries = newEntries
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int {
            return when (entries[position]) {
                is GridEntry.VideoEntry -> 0
                is GridEntry.FolderEntry -> 1
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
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
            return if (viewType == 1) FolderVH(row) else VideoVH(row)
        }

        override fun getItemCount(): Int = entries.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val entry = entries[position]) {
                is GridEntry.VideoEntry -> (holder as VideoVH).bind(entry.item, entry.showFolderTag)
                is GridEntry.FolderEntry -> (holder as FolderVH).bind(entry.bucket)
            }
        }
    }

    private inner class FolderVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val ivThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#1E2228"))
        }
        private val tvCountBadge = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(0xC80F172A.toInt())
                cornerRadius = dp(5).toFloat()
            }
        }
        private val tvRemovableBadge = TextView(context).apply {
            text = "外接"
            setTextColor(Color.parseColor("#38F29B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                setColor(0xCC0B1411.toInt())
                cornerRadius = dp(4).toFloat()
                setStroke(dp(1), Color.parseColor("#5022E58A"))
            }
            visibility = View.GONE
        }
        private val tvFolderTitle = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val tvFolderPath = TextView(context).apply {
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.3f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        }
        private val tvFolderStats = TextView(context).apply {
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
        }
        private var boundCoverPath: String = ""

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
                tvRemovableBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(5)
                    topMargin = dp(5)
                }
            )
            thumbWrap.addView(
                tvCountBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(5)
                    bottomMargin = dp(5)
                }
            )

            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(6), 0)
            }
            infoCol.addView(tvFolderTitle)
            infoCol.addView(tvFolderPath)
            infoCol.addView(tvFolderStats)

            val chevron = TextView(context).apply {
                text = "›"
                setTextColor(Color.parseColor("#9AA2AC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(dp(4), 0, dp(4), 0)
            }

            row.addView(thumbWrap, LinearLayout.LayoutParams(dp(132), dp(76)))
            row.addView(infoCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(chevron)
        }

        fun bind(bucket: VideoFolderBucket) {
            val cover = bucket.coverVideo
            boundCoverPath = cover.file.absolutePath
            tvFolderTitle.text = bucket.folderName
            tvFolderPath.text = bucket.displayPath
            tvFolderStats.text = "${bucket.videos.size} 部视频 · ${StoragePaths.formatBytes(bucket.totalBytes)}"
            tvCountBadge.text = "${bucket.videos.size} 部"
            tvRemovableBadge.visibility = if (bucket.isRemovable) View.VISIBLE else View.GONE

            val cachedBmp = memCache.get(boundCoverPath)
            if (cachedBmp != null) {
                ivThumb.setImageBitmap(cachedBmp)
            } else {
                ivThumb.setImageDrawable(null)
                decodeThumbnailForView(cover, boundCoverPath) { bmp, _, _ ->
                    if (boundCoverPath == cover.file.absolutePath && bmp != null) {
                        ivThumb.setImageBitmap(bmp)
                    }
                }
            }

            row.setOnClickListener {
                openedFolderCanonical = bucket.canonicalPath
                applyFilterAndSort()
            }
        }
    }

    private inner class VideoVH(val row: LinearLayout) : RecyclerView.ViewHolder(row) {
        private val ivThumb = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(Color.parseColor("#1E2228"))
        }
        private val tvResBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.6f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(5), dp(2), dp(5), dp(2))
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
                " · 上次看到 ${StoragePaths.formatDurationSec(resumeMs / 1000L)}"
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
            if (cachedBmp != null && (cachedDur > 0L || cachedMeta != null)) {
                ivThumb.setImageBitmap(cachedBmp)
            } else {
                if (cachedBmp != null) ivThumb.setImageBitmap(cachedBmp) else ivThumb.setImageDrawable(null)
                decodeThumbnailForView(item, boundPath) { bmp, durMs, decodedRes ->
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
            val radiusPx = dp(4).toFloat()
            val (textHex, fillHex, strokeHex) = when (res) {
                "4K", "2K" -> Triple("#FFD166", "#CC0D1117", "#55FFD166")
                "1080P" -> Triple("#38F29B", "#CC0B1411", "#5022E58A")
                else -> Triple("#E6ECF2", "#C80E1318", "#36FFFFFF")
            }
            tvResBadge.setTextColor(Color.parseColor(textHex))
            tvResBadge.background = GradientDrawable().apply {
                setColor(Color.parseColor(fillHex))
                cornerRadius = radiusPx
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
            tvResBadge.visibility = View.VISIBLE
        }
    }

    private fun decodeThumbnailForView(
        item: LocalVideoItem,
        path: String,
        onReady: (Bitmap?, Long, String) -> Unit
    ) {
        scope.launch {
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
                                val raw = mmr.getFrameAtTime(frameAt, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                if (raw != null) {
                                    if (vw <= 0 || vh <= 0) {
                                        vw = raw.width
                                        vh = raw.height
                                    }
                                    if (bitmap == null) {
                                        val targetW = 320
                                        val targetH = ((raw.height.toFloat() / raw.width.coerceAtLeast(1)) * targetW)
                                            .toInt()
                                            .coerceAtLeast(180)
                                        bitmap = Bitmap.createScaledBitmap(raw, targetW, targetH, true)
                                        FileOutputStream(cacheFile).use { fos ->
                                            bitmap!!.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                                        }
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
                    Toast.makeText(context, "重命名失败", Toast.LENGTH_SHORT).show()
                }
            },
            onDelete = {
                val srt = File(item.file.parentFile, "${item.file.nameWithoutExtension}.srt")
                if (srt.exists()) srt.delete()
                if (item.file.delete()) {
                    Toast.makeText(context, "已删除并释放空间", Toast.LENGTH_SHORT).show()
                    reloadVideos()
                } else {
                    Toast.makeText(context, "删除失败，请检查所有文件管理权限", Toast.LENGTH_SHORT).show()
                }
            }
        )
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
