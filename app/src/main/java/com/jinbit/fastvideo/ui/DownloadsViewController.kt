package com.jinbit.fastvideo.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.os.StatFs
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.download.DownloadService
import com.jinbit.fastvideo.model.DownloadTask
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.TaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class DownloadsViewController(
    private val context: Context,
    scope: CoroutineScope,
    private val onOpenPageUrl: (String) -> Unit
) {
    val rootView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#F5F7FA"))
    }

    private val tvFreeSpace: TextView
    private val btnThreads: TextView
    private val emptyView: TextView
    private val adapter = TaskAdapter()

    init {
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(TextView(context).apply {
            text = "高速下载管理"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        tvFreeSpace = TextView(context).apply {
            text = formatStorageLine()
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(tvFreeSpace)

        btnThreads = TextView(context).apply {
            text = "⚡ ${DownloadRepository.threadCount.value} 线程 ▾"
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8F8F0"))
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { showThreadDialog() }
        }

        topBar.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        topBar.addView(btnThreads)
        rootView.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val bodyFrame = FrameLayout(context)
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@DownloadsViewController.adapter
            setPadding(dp(12), dp(10), dp(12), dp(16))
            clipToPadding = false
        }
        emptyView = TextView(context).apply {
            text = "暂无下载任务\n在浏览器嗅探弹窗点击「下载」即可极速拉取"
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
        }
        bodyFrame.addView(rv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        bodyFrame.addView(emptyView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        rootView.addView(bodyFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        scope.launch {
            DownloadRepository.tasks.collectLatest { list ->
                adapter.submit(list)
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                tvFreeSpace.text = formatStorageLine()
            }
        }
        scope.launch {
            DownloadRepository.threadCount.collectLatest { c ->
                btnThreads.text = "⚡ $c 线程 ▾"
            }
        }
    }

    fun refreshStorageLabel() {
        tvFreeSpace.text = formatStorageLine()
    }

    private fun showThreadDialog() {
        BrowserSheets.showThreadPickerPopover(context, anchorView = btnThreads)
    }

    private fun formatStorageLine(): String {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            val free = StoragePaths.formatBytes(stat.availableBytes)
            "Download/FastVideo · 剩余 $free"
        } catch (_: Exception) {
            "Download/FastVideo"
        }
    }

    private inner class TaskAdapter : RecyclerView.Adapter<TaskViewHolder>() {
        private var items: List<DownloadTask> = emptyList()

        fun submit(newItems: List<DownloadTask>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskViewHolder {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(14).toFloat()
                }
                layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            return TaskViewHolder(card)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: TaskViewHolder, position: Int) {
            holder.bind(items[position])
        }
    }

    private inner class TaskViewHolder(val card: LinearLayout) : RecyclerView.ViewHolder(card) {
        private val tvTitle = TextView(context).apply {
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val btnOpenOrigin = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F1F5F9"))
                cornerRadius = dp(8).toFloat()
            }
            contentDescription = "打开原网页"
            isClickable = true
            isFocusable = true
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(createOpenOriginArrowDrawable(Color.parseColor("#475569")))
                },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
        }
        private val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        private val tvStatus = TextView(context).apply {
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        private val btnPrimary = smallActionBtn("#18B368", Color.WHITE)
        private val btnDelete = smallActionBtn("#F1F3F6", Color.parseColor("#D9383A")).apply {
            text = "删除"
        }

        init {
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }
            titleRow.addView(tvTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            titleRow.addView(
                btnOpenOrigin,
                LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    leftMargin = dp(8)
                }
            )
            card.addView(titleRow)
            card.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            })
            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bottomRow.addView(tvStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            bottomRow.addView(btnPrimary)
            bottomRow.addView(btnDelete, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
            card.addView(bottomRow)
        }

        fun bind(task: DownloadTask) {
            tvTitle.text = "[${task.resolutionLabel}] ${task.title}"
            progressBar.progress = task.progressPercent
            val originUrl = task.effectivePageUrl
            if (originUrl.isNotBlank()) {
                btnOpenOrigin.visibility = View.VISIBLE
                btnOpenOrigin.setOnClickListener {
                    onOpenPageUrl(originUrl)
                }
            } else {
                btnOpenOrigin.visibility = View.GONE
                btnOpenOrigin.setOnClickListener(null)
            }

            when (task.status) {
                TaskStatus.DOWNLOADING, TaskStatus.QUEUED, TaskStatus.MUXING -> {
                    val segStr = if (task.totalSegments > 0) "${task.completedSegments}/${task.totalSegments}片 · " else ""
                    val dlStr = if (task.downloadedBytes > 0L) StoragePaths.formatBytes(task.downloadedBytes) + " · " else ""
                    if (task.statusHint.isNotBlank()) {
                        tvStatus.text = "${task.progressPercent}% · $segStr${task.statusHint}"
                        tvStatus.setTextColor(
                            if (task.statusHint.startsWith("触发") || task.statusHint.startsWith("连接受限")) {
                                Color.parseColor("#E08A1E")
                            } else {
                                Color.parseColor("#18B368")
                            }
                        )
                    } else {
                        val spd = when {
                            task.status == TaskStatus.MUXING -> "混流封装 MP4 中..."
                            task.speedBytesPerSec > 0L -> StoragePaths.formatBytes(task.speedBytesPerSec) + "/s"
                            else -> "连接续传中..."
                        }
                        tvStatus.text = "${task.progressPercent}% · $segStr$dlStr$spd"
                        tvStatus.setTextColor(Color.parseColor("#18B368"))
                    }
                    btnPrimary.text = "暂停"
                    btnPrimary.setOnClickListener { DownloadService.pause(context, task.id) }
                    card.setOnClickListener(null)
                }
                TaskStatus.PAUSED -> {
                    val segStr = if (task.totalSegments > 0) "${task.completedSegments}/${task.totalSegments}片 · " else ""
                    tvStatus.text = "已暂停 (${task.progressPercent}%) · ${segStr}已存 ${StoragePaths.formatBytes(task.downloadedBytes)}"
                    tvStatus.setTextColor(Color.parseColor("#E08A1E"))
                    btnPrimary.text = "继续"
                    btnPrimary.setOnClickListener { DownloadService.enqueueAndStart(context, task) }
                    card.setOnClickListener(null)
                }
                TaskStatus.FAILED -> {
                    val hasProgress = task.completedSegments > 0 || task.downloadedBytes > 0L
                    if (hasProgress) {
                        val saved = if (task.totalSegments > 0) {
                            "已存 ${task.completedSegments}/${task.totalSegments}片"
                        } else {
                            "已存 ${StoragePaths.formatBytes(task.downloadedBytes)}"
                        }
                        tvStatus.text = "$saved · ${task.errorMessage.take(28)}"
                        btnPrimary.text = "继续"
                    } else {
                        tvStatus.text = "失败: ${task.errorMessage.take(36)}"
                        btnPrimary.text = "重试"
                    }
                    tvStatus.setTextColor(Color.parseColor("#D9383A"))
                    btnPrimary.setOnClickListener { DownloadService.enqueueAndStart(context, task) }
                    card.setOnClickListener(null)
                }
                TaskStatus.COMPLETED -> {
                    val f = File(task.targetPath)
                    val sz = StoragePaths.formatBytes(if (f.exists()) f.length() else task.downloadedBytes)
                    tvStatus.text = "✓ 已完成 · $sz"
                    tvStatus.setTextColor(Color.parseColor("#18B368"))
                    btnPrimary.text = "▶ 播放"
                    val playAction = View.OnClickListener {
                        if (f.exists()) {
                            PlayerActivity.launchLocal(context, f)
                        } else {
                            Toast.makeText(context, "本地文件已被移动或删除", Toast.LENGTH_SHORT).show()
                        }
                    }
                    btnPrimary.setOnClickListener(playAction)
                    card.setOnClickListener(playAction)
                }
            }

            btnDelete.setOnClickListener {
                BrowserSheets.showDeleteDownloadTaskPopover(
                    context = context,
                    anchorView = btnDelete,
                    taskTitle = task.title,
                    onDeleteWithFile = {
                        DownloadService.cancel(context, task.id)
                    },
                    onRemoveRecordOnly = {
                        DownloadRepository.removeTask(task.id, deleteFile = false)
                    }
                )
            }
        }
    }

    private fun smallActionBtn(bgHex: String, textColor: Int): TextView {
        return TextView(context).apply {
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(8).toFloat()
            }
        }
    }

    private fun createOpenOriginArrowDrawable(color: Int): Drawable {
        val density = context.resources.displayMetrics.density
        fun dpF(v: Float) = v * density
        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.65f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val path = Path()

            override fun getIntrinsicWidth(): Int = (16 * density).toInt()
            override fun getIntrinsicHeight(): Int = (16 * density).toInt()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                // Crisp north-east external link arrow (↗)
                val x0 = cx - dpF(3.6f)
                val y0 = cy + dpF(3.6f)
                val x1 = cx + dpF(3.6f)
                val y1 = cy - dpF(3.6f)
                canvas.drawLine(x0, y0, x1, y1, stroke)

                path.reset()
                path.moveTo(x1 - dpF(4.4f), y1)
                path.lineTo(x1, y1)
                path.lineTo(x1, y1 + dpF(4.4f))
                canvas.drawPath(path, stroke)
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

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
