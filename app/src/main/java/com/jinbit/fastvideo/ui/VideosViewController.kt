package com.jinbit.fastvideo.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.os.StatFs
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
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.LocalVideoItem
import com.jinbit.fastvideo.model.StoragePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    private enum class SortMode { NEWEST, LARGEST, NAME }

    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvSummary: TextView
    private val searchInput: EditText
    private val btnSort: TextView
    private val emptyView: TextView
    private val adapter = VideoAdapter()

    private var allVideos: List<LocalVideoItem> = emptyList()
    private var sortMode: SortMode = SortMode.NEWEST
    private var filterQuery: String = ""

    private val memCache = object : LruCache<String, Bitmap>(24 * 1024) {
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
            val labels = arrayOf("按最新时间排序", "按文件大小排序", "按名称排序")
            AlertDialog.Builder(context)
                .setTitle("排序方式")
                .setItems(labels) { _, which ->
                    sortMode = SortMode.entries[which]
                    btnSort.text = when (sortMode) {
                        SortMode.NEWEST -> "最新 ▾"
                        SortMode.LARGEST -> "大小 ▾"
                        SortMode.NAME -> "名称 ▾"
                    }
                    applyFilterAndSort()
                }
                .show()
        }
        val btnRefresh = chipBtn("↻ 刷新") { reloadVideos() }

        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        titleRow.addView(btnSort)
        titleRow.addView(btnRefresh, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        header.addView(titleRow)

        searchInput = EditText(context).apply {
            hint = "🔍 搜索视频名称..."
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
            topMargin = dp(10)
        })

        rootView.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val bodyFrame = FrameLayout(context)
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@VideosViewController.adapter
            setPadding(dp(12), dp(10), dp(12), dp(16))
            clipToPadding = false
        }
        emptyView = TextView(context).apply {
            text = "目录中暂无视频文件\n(/sdcard/Download/FastVideo)"
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        bodyFrame.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(emptyView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootView.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    fun reloadVideos() {
        scope.launch {
            val scanned = withContext(Dispatchers.IO) {
                val exts = setOf("mp4", "mkv", "ts", "webm", "mov", "avi", "m4v")
                val seenPaths = HashSet<String>()
                val out = ArrayList<LocalVideoItem>()
                for (dir in StoragePaths.allScanDirs()) {
                    if (!dir.exists() || !dir.isDirectory) continue
                    val files = dir.listFiles() ?: continue
                    for (f in files) {
                        if (!f.isFile || f.length() <= 0L) continue
                        val ext = f.extension.lowercase()
                        if (ext !in exts) continue
                        if (f.name.endsWith(".part", true) || f.name.endsWith(".temp", true)) continue
                        if (seenPaths.add(f.canonicalPath)) {
                            val cachedMeta = DownloadRepository.getCachedVideoMeta(f.absolutePath, f.length())
                            val initRes = cachedMeta?.resolution?.ifBlank { null }
                                ?: StoragePaths.guessResolutionFromName(f.nameWithoutExtension)
                            out.add(
                                LocalVideoItem(
                                    file = f,
                                    name = f.nameWithoutExtension,
                                    sizeBytes = f.length(),
                                    lastModified = f.lastModified(),
                                    durationMs = cachedMeta?.durationMs ?: durationCache[f.absolutePath] ?: -1L,
                                    resolution = initRes
                                )
                            )
                        }
                    }
                }
                out
            }
            allVideos = scanned
            applyFilterAndSort()
        }
    }

    private fun applyFilterAndSort() {
        val q = filterQuery.lowercase()
        var filtered = if (q.isEmpty()) {
            allVideos
        } else {
            allVideos.filter { it.name.lowercase().contains(q) }
        }
        filtered = when (sortMode) {
            SortMode.NEWEST -> filtered.sortedByDescending { it.lastModified }
            SortMode.LARGEST -> filtered.sortedByDescending { it.sizeBytes }
            SortMode.NAME -> filtered.sortedBy { it.name.lowercase() }
        }
        adapter.submit(filtered)
        emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        val totalBytes = allVideos.sumOf { it.sizeBytes }
        val freeBytes = try {
            StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        } catch (_: Exception) {
            0L
        }
        tvSummary.text = "共 ${allVideos.size} 部 (${StoragePaths.formatBytes(totalBytes)}) · 剩余 ${StoragePaths.formatBytes(freeBytes)}"
    }

    private inner class VideoAdapter : RecyclerView.Adapter<VideoVH>() {
        private var items: List<LocalVideoItem> = emptyList()

        fun submit(newItems: List<LocalVideoItem>) {
            items = newItems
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
                }
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            return VideoVH(row)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VideoVH, position: Int) {
            holder.bind(items[position])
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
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
                clipToOutline = true
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E2228"))
                    cornerRadius = dp(8).toFloat()
                }
            }
            thumbWrap.addView(ivThumb, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            thumbWrap.addView(
                tvResBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(4)
                    topMargin = dp(4)
                }
            )
            thumbWrap.addView(
                tvDurBadge,
                FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(4)
                    bottomMargin = dp(4)
                }
            )
            row.addView(thumbWrap, LinearLayout.LayoutParams(dp(116), dp(70)))

            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(4), 0)
            }
            infoCol.addView(tvName)
            infoCol.addView(tvMeta)
            row.addView(infoCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(btnMore)
        }

        fun bind(item: LocalVideoItem) {
            boundPath = item.file.absolutePath
            tvName.text = item.name

            val resumeMs = DownloadRepository.getResumePosition(item.file.absolutePath)
            val resumeText = if (resumeMs > 5_000L) {
                " · 上次看到 ${StoragePaths.formatDurationSec(resumeMs / 1000L)}"
            } else ""
            tvMeta.text = "${StoragePaths.formatBytes(item.sizeBytes)} · ${item.file.extension.uppercase()}$resumeText"

            val cachedMeta = DownloadRepository.getCachedVideoMeta(boundPath, item.sizeBytes)
            val cachedBmp = memCache.get(boundPath)
            val cachedDur = cachedMeta?.durationMs ?: durationCache[boundPath] ?: item.durationMs
            val resLabel = cachedMeta?.resolution?.ifBlank { null } ?: item.resolution
            if (cachedBmp != null && cachedMeta != null) {
                ivThumb.setImageBitmap(cachedBmp)
            } else {
                if (cachedBmp != null) ivThumb.setImageBitmap(cachedBmp) else ivThumb.setImageDrawable(null)
                loadThumbAsync(item)
            }

            bindResolutionBadge(resLabel)
            if (cachedDur > 0L) {
                tvDurBadge.text = StoragePaths.formatDurationSec(cachedDur / 1000L)
                tvDurBadge.visibility = View.VISIBLE
            } else {
                tvDurBadge.visibility = View.GONE
            }

            row.setOnClickListener {
                PlayerActivity.launchLocal(context, item.file)
            }
            btnMore.setOnClickListener {
                showVideoMenu(item)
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

        private fun loadThumbAsync(item: LocalVideoItem) {
            val path = item.file.absolutePath
            scope.launch {
                val (bmp, durMs, resLabel) = withContext(Dispatchers.IO) {
                    val thumbDir = File(context.cacheDir, "video_thumbs").apply { mkdirs() }
                    val cacheFile = File(thumbDir, "th_${path.hashCode()}_${item.sizeBytes}.jpg")
                    val cachedMeta = DownloadRepository.getCachedVideoMeta(path, item.sizeBytes)
                    var dur = cachedMeta?.durationMs ?: durationCache[path] ?: -1L
                    var res = cachedMeta?.resolution.orEmpty()
                    var bitmap: Bitmap? = memCache.get(path) ?: if (cacheFile.exists()) {
                        BitmapFactory.decodeFile(cacheFile.absolutePath)
                    } else null

                    if (bitmap == null || cachedMeta == null) {
                        metaDecodeSemaphore.withPermit {
                            val mmr = MediaMetadataRetriever()
                            try {
                                mmr.setDataSource(path)
                                dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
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
                                            val targetH = ((raw.height.toFloat() / raw.width.coerceAtLeast(1)) * targetW).toInt().coerceAtLeast(180)
                                            bitmap = Bitmap.createScaledBitmap(raw, targetW, targetH, true)
                                            if (bitmap != raw) raw.recycle()
                                            FileOutputStream(cacheFile).use { fos ->
                                                bitmap?.compress(Bitmap.CompressFormat.JPEG, 78, fos)
                                            }
                                        } else {
                                            raw.recycle()
                                        }
                                    }
                                }
                                res = StoragePaths.resolutionLabelOf(vw, vh)
                                    .ifBlank { StoragePaths.guessResolutionFromName(item.name) }
                                DownloadRepository.putCachedVideoMeta(path, item.sizeBytes, dur.coerceAtLeast(0L), res)
                            } catch (_: Exception) {
                                if (res.isBlank()) {
                                    res = StoragePaths.guessResolutionFromName(item.name)
                                }
                            } finally {
                                try { mmr.release() } catch (_: Exception) {}
                            }
                        }
                    }
                    Triple(bitmap, dur, res)
                }

                if (bmp != null) memCache.put(path, bmp)
                if (durMs > 0L) {
                    durationCache[path] = durMs
                    item.durationMs = durMs
                }
                if (resLabel.isNotBlank()) {
                    item.resolution = resLabel
                }
                if (boundPath == path) {
                    if (bmp != null) ivThumb.setImageBitmap(bmp)
                    bindResolutionBadge(item.resolution)
                    if (durMs > 0L) {
                        tvDurBadge.text = StoragePaths.formatDurationSec(durMs / 1000L)
                        tvDurBadge.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun showVideoMenu(item: LocalVideoItem) {
        val options = arrayOf("▶ 立即播放", "✎ 重命名文件", "🗑 删除本地文件")
        AlertDialog.Builder(context)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> PlayerActivity.launchLocal(context, item.file)
                    1 -> {
                        val et = EditText(context).apply {
                            setText(item.name)
                            setSelection(text.length)
                            setPadding(dp(18), dp(14), dp(18), dp(14))
                        }
                        AlertDialog.Builder(context)
                            .setTitle("重命名视频")
                            .setView(et)
                            .setPositiveButton("保存") { _, _ ->
                                val newBase = StoragePaths.sanitizeFileName(et.text?.toString().orEmpty())
                                val dest = File(item.file.parentFile, "$newBase.${item.file.extension}")
                                if (item.file.renameTo(dest)) {
                                    reloadVideos()
                                } else {
                                    Toast.makeText(context, "重命名失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                    2 -> {
                        AlertDialog.Builder(context)
                            .setTitle("确认删除视频")
                            .setMessage("确定从手机彻底删除该文件（释放 ${StoragePaths.formatBytes(item.sizeBytes)}）吗？\n\n${item.file.name}")
                            .setPositiveButton("彻底删除") { _, _ ->
                                // Also delete matching .srt if present
                                val srt = File(item.file.parentFile, "${item.file.nameWithoutExtension}.srt")
                                if (srt.exists()) srt.delete()
                                if (item.file.delete()) {
                                    Toast.makeText(context, "已删除并释放空间", Toast.LENGTH_SHORT).show()
                                    reloadVideos()
                                } else {
                                    Toast.makeText(context, "删除失败，请检查所有文件管理权限", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun chipBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8F8F0"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
