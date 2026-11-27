package com.jinbit.fastvideo.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.jinbit.fastvideo.R
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.sniffer.AdBlocker

object BrowserSheets {

    private enum class SheetIconKind {
        STAR, BOOKMARKS, SHIELD, BROOM, SETTINGS,
        THREADS, STREAM_MUX, SELF_HEAL, CHIP_DECODER, LOOP, SPEED_BOLT, FILTER
    }

    fun showBrowserMenuSheet(
        context: Context,
        bookmarkCount: Int,
        onAddBookmark: () -> Unit,
        onManageBookmarks: () -> Unit,
        onAdBlockToggled: (Boolean) -> Unit,
        onClearWebCache: () -> Unit,
        onOpenSettings: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context, R.style.SniffBottomSheetDialog)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sniff_sheet)
            setPadding(dp(16, context), dp(10, context), dp(16, context), dp(18, context))
        }
        applyBottomNavInsets(root, context)

        root.addView(buildDragHandle(context))

        val title = TextView(context).apply {
            text = "快捷菜单"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6, context), dp(6, context), dp(6, context), dp(10, context))
        }
        root.addView(title)

        val cardGroup = buildCardContainer(context)

        cardGroup.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.STAR,
                iconTint = "#F59E0B",
                iconBg = "#FEF3C7",
                title = "收藏当前网页到书签",
                subtitle = "保存当前页面到浏览器起始页",
                trailingValue = null
            ) {
                dialog.dismiss()
                onAddBookmark()
            }
        )
        cardGroup.addView(buildDivider(context))

        cardGroup.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.BOOKMARKS,
                iconTint = "#3B82F6",
                iconBg = "#DBEAFE",
                title = "管理书签",
                subtitle = "查看或快速跳转已收藏网站",
                trailingValue = "${bookmarkCount} 个"
            ) {
                dialog.dismiss()
                onManageBookmarks()
            }
        )
        cardGroup.addView(buildDivider(context))

        cardGroup.addView(
            buildSwitchRow(
                context = context,
                iconKind = SheetIconKind.SHIELD,
                iconTint = "#18B368",
                iconBg = "#E6F8EE",
                title = "广告与弹窗拦截",
                subtitle = "自动屏蔽悬浮直播框、恶意跳转与贴片广告",
                checked = AdBlocker.enabled
            ) { enabled ->
                DownloadRepository.setAdBlockEnabled(enabled)
                onAdBlockToggled(enabled)
            }
        )
        cardGroup.addView(buildDivider(context))

        cardGroup.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.BROOM,
                iconTint = "#0EA5E9",
                iconBg = "#E0F2FE",
                title = "清除网页缓存",
                subtitle = "释放浏览器图片与脚本缓存（不删已下载视频）",
                trailingValue = null
            ) {
                dialog.dismiss()
                onClearWebCache()
            }
        )

        root.addView(cardGroup, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val settingsCard = buildCardContainer(context).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12, context)
            }
        }
        val decLabel = if (DownloadRepository.isDefaultSoftwareDecoder()) "软解" else "硬解"
        val muxLabel = if (DownloadRepository.isStreamDirectMuxEnabled()) "流式直写" else "分片保断点"
        settingsCard.addView(
            buildActionRow(
                context = context,
                iconKind = SheetIconKind.SETTINGS,
                iconTint = "#475569",
                iconBg = "#F1F5F9",
                title = "设置中心",
                subtitle = "下载封装模式、并发线程、默认解码与存储清理",
                trailingValue = "${DownloadRepository.threadCount.value}线程 · $muxLabel · $decLabel"
            ) {
                dialog.dismiss()
                onOpenSettings()
            }
        )
        root.addView(settingsCard)

        dialog.setContentView(root)
        expandSheetCleanly(dialog)
        dialog.show()
    }

    fun showSettingsSheet(
        context: Context,
        onAdBlockChanged: (Boolean) -> Unit,
        onClearWebCacheQuietly: () -> Unit
    ) {
        val dialog = BottomSheetDialog(context, R.style.SniffBottomSheetDialog)
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sniff_sheet)
            setPadding(0, dp(10, context), 0, 0)
        }
        outer.addView(buildDragHandle(context))

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20, context), dp(6, context), dp(16, context), dp(10, context))
        }
        val tvTitle = TextView(context).apply {
            text = "设置中心"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val btnDone = TextView(context).apply {
            text = "完成"
            setTextColor(Color.parseColor("#18B368"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12, context), dp(6, context), dp(8, context), dp(6, context))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(tvTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        headerRow.addView(btnDone)
        outer.addView(headerRow)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }
        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16, context), dp(2, context), dp(16, context), dp(24, context))
        }
        applyBottomNavInsets(contentCol, context)

        fun rebuildSettingsContent() {
            contentCol.removeAllViews()

            // Section 1: Download Engine
            contentCol.addView(sectionHeader(context, "下载引擎"))
            val dlCard = buildCardContainer(context)

            val curThreads = DownloadRepository.threadCount.value
            val threadSummary = if (curThreads <= 1) "1 线程（防风控）" else "$curThreads 线程"
            dlCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.THREADS,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = "并发下载线程数",
                    subtitle = "多线程极速拉取，若遇站点风控可调至 1 线程",
                    trailingValue = threadSummary
                ) {
                    val opts = intArrayOf(1, 4, 8, 16, 24, 32)
                    val labels = opts.map {
                        when (it) {
                            1 -> "1 线程顺序下载（防风控）"
                            24 -> "24 线程并发（推荐）"
                            else -> "$it 线程并发"
                        }
                    }.toTypedArray()
                    val checked = opts.indexOf(curThreads).let { if (it >= 0) it else -1 }
                    AlertDialog.Builder(context)
                        .setTitle("并发下载线程数")
                        .setSingleChoiceItems(labels, checked) { dlg, which ->
                            DownloadRepository.setThreadCount(opts[which])
                            rebuildSettingsContent()
                            dlg.dismiss()
                        }
                        .show()
                }
            )
            dlCard.addView(buildDivider(context))

            dlCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.STREAM_MUX,
                    iconTint = "#2563EB",
                    iconBg = "#DBEAFE",
                    title = "流式直写封装",
                    subtitle = "开启后实时写入 MP4，下完即成片且最省存储；关闭则全量暂存分片，强退或断网 100% 保留断点",
                    checked = DownloadRepository.isStreamDirectMuxEnabled()
                ) { enabled ->
                    DownloadRepository.setStreamDirectMuxEnabled(enabled)
                }
            )
            dlCard.addView(buildDivider(context))

            dlCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SELF_HEAL,
                    iconTint = "#D97706",
                    iconBg = "#FEF3C7",
                    title = "风控自动降速自愈",
                    subtitle = "下载中途遇 HTTP 403/429 自动冷却并降为 1~2 线程探路续传",
                    checked = DownloadRepository.isAutoRateLimitHealEnabled()
                ) { enabled ->
                    DownloadRepository.setAutoRateLimitHealEnabled(enabled)
                }
            )
            contentCol.addView(dlCard)

            // Section 2: Player Settings
            contentCol.addView(sectionHeader(context, "播放器"))
            val playerCard = buildCardContainer(context)

            val isSw = DownloadRepository.isDefaultSoftwareDecoder()
            playerCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.CHIP_DECODER,
                    iconTint = "#7C3AED",
                    iconBg = "#EDE9FE",
                    title = "默认解码方式",
                    subtitle = "推荐默认硬件解码（高通/联发科芯片省电高帧率）",
                    trailingValue = if (isSw) "CPU 软解" else "硬件解码"
                ) {
                    val items = arrayOf("硬件解码（推荐 · 省电高倍速流畅）", "CPU 软解（兼容特殊异常编码片源）")
                    AlertDialog.Builder(context)
                        .setTitle("默认解码方式")
                        .setSingleChoiceItems(items, if (isSw) 1 else 0) { dlg, which ->
                            DownloadRepository.setDefaultSoftwareDecoder(which == 1)
                            rebuildSettingsContent()
                            dlg.dismiss()
                        }
                        .show()
                }
            )
            playerCard.addView(buildDivider(context))

            val loopModes = arrayOf("单循环（单集重复）", "列表循环（默认）", "随机循环（全列表不重复）")
            val shortLoops = arrayOf("单循环", "列表循环", "随机循环")
            val curLoop = DownloadRepository.getPlayerLoopMode()
            playerCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.LOOP,
                    iconTint = "#0891B2",
                    iconBg = "#CFFAFE",
                    title = "默认连播模式",
                    subtitle = "本地视频播放结束后的自动衔接方式",
                    trailingValue = shortLoops[curLoop]
                ) {
                    AlertDialog.Builder(context)
                        .setTitle("默认连播模式")
                        .setSingleChoiceItems(loopModes, curLoop) { dlg, which ->
                            DownloadRepository.setPlayerLoopMode(which)
                            rebuildSettingsContent()
                            dlg.dismiss()
                        }
                        .show()
                }
            )
            playerCard.addView(buildDivider(context))

            val lpSpeeds = intArrayOf(2, 3, 4, 6)
            val curLp = DownloadRepository.getLongPressSpeed()
            playerCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.SPEED_BOLT,
                    iconTint = "#EA580C",
                    iconBg = "#FFEDD5",
                    title = "长按屏幕快进倍速",
                    subtitle = "播放时按住画面触发的临时倍速档位（松手恢复）",
                    trailingValue = "${curLp}x 倍速"
                ) {
                    val labels = lpSpeeds.map { "${it}x 倍速" + if (it == 3) "（默认）" else "" }.toTypedArray()
                    val checked = lpSpeeds.indexOf(curLp).coerceAtLeast(1)
                    AlertDialog.Builder(context)
                        .setTitle("长按屏幕快进倍速")
                        .setSingleChoiceItems(labels, checked) { dlg, which ->
                            DownloadRepository.setLongPressSpeed(lpSpeeds[which])
                            rebuildSettingsContent()
                            dlg.dismiss()
                        }
                        .show()
                }
            )
            contentCol.addView(playerCard)

            // Section 3: Browsing & Storage
            contentCol.addView(sectionHeader(context, "浏览嗅探与存储"))
            val webCard = buildCardContainer(context)

            webCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SHIELD,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = "强力广告与直播框拦截",
                    subtitle = "屏蔽网页底部双格直播弹窗、透明劫持层与广告域名",
                    checked = AdBlocker.enabled
                ) { enabled ->
                    DownloadRepository.setAdBlockEnabled(enabled)
                    onAdBlockChanged(enabled)
                }
            )
            webCard.addView(buildDivider(context))

            webCard.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.FILTER,
                    iconTint = "#0D9488",
                    iconBg = "#CCFBF1",
                    title = "自动过滤超短贴片预览",
                    subtitle = "同页面嗅探到正片后，自动剔除 ≤15 秒预览流与直播广告流",
                    checked = DownloadRepository.isShortClipFilterEnabled()
                ) { enabled ->
                    DownloadRepository.setShortClipFilterEnabled(enabled)
                }
            )
            webCard.addView(buildDivider(context))

            val cacheBytes = DownloadRepository.calculateReclaimableCacheBytes()
            val cacheStr = if (cacheBytes > 1024L) StoragePaths.formatBytes(cacheBytes) else "0 KB"
            webCard.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.BROOM,
                    iconTint = "#E11D48",
                    iconBg = "#FFE4E6",
                    title = "一键清理临时缓存",
                    subtitle = "清理废弃分片与网页缓存（保留未完成下载断点与视频库）",
                    trailingValue = cacheStr
                ) {
                    val freed = DownloadRepository.clearReclaimableCache()
                    onClearWebCacheQuietly()
                    rebuildSettingsContent()
                    val msg = if (freed > 1024L) {
                        "已清理缓存，释放 ${StoragePaths.formatBytes(freed)}"
                    } else {
                        "已清理网页与临时缓存"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            )
            contentCol.addView(webCard)
        }

        rebuildSettingsContent()
        scroll.addView(contentCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        dialog.setContentView(outer)
        expandSheetCleanly(dialog)
        dialog.show()
    }

    private fun buildDragHandle(context: Context): FrameLayout {
        return FrameLayout(context).apply {
            setPadding(0, dp(2, context), 0, dp(6, context))
            val bar = View(context).apply {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#D8DEE6"))
                    cornerRadius = dp(3, context).toFloat()
                }
            }
            addView(bar, FrameLayout.LayoutParams(dp(38, context), dp(4, context), Gravity.CENTER))
        }
    }

    private fun sectionHeader(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6, context), dp(14, context), dp(6, context), dp(6, context))
        }
    }

    private fun buildCardContainer(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
            }
            clipToOutline = true
        }
    }

    private fun buildDivider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F3F6"))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                leftMargin = dp(58, context)
                rightMargin = dp(14, context)
            }
        }
    }

    private fun buildActionRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        trailingValue: String?,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(13, context), dp(14, context), dp(13, context))
            isClickable = true
            isFocusable = true
            val outVal = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                setBackgroundResource(outVal.resourceId)
            }
            setOnClickListener { onClick() }
        }

        row.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), 0, dp(8, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2, context), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (!trailingValue.isNullOrBlank()) {
            row.addView(TextView(context).apply {
                text = trailingValue
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, dp(4, context), 0)
            })
        }
        row.addView(TextView(context).apply {
            text = "›"
            setTextColor(Color.parseColor("#9AA2AC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        })
        return row
    }

    private fun buildSwitchRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(12, context), dp(12, context), dp(12, context))
        }
        row.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), 0, dp(10, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2, context), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val sw = SwitchCompat(context).apply {
            isChecked = checked
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            )
            thumbTintList = ColorStateList(
                states,
                intArrayOf(Color.parseColor("#18B368"), Color.WHITE)
            )
            trackTintList = ColorStateList(
                states,
                intArrayOf(Color.parseColor("#9CE5BF"), Color.parseColor("#D5DCE4"))
            )
            setOnCheckedChangeListener { _, isNowChecked ->
                onToggle(isNowChecked)
            }
        }
        row.setOnClickListener { sw.toggle() }
        row.addView(sw)
        return row
    }

    private fun buildIconBadge(context: Context, kind: SheetIconKind, tintHex: String, bgHex: String): FrameLayout {
        val tint = Color.parseColor(tintHex)
        return FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10, context).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(36, context), dp(36, context))
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, kind, tint))
            }
            addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun createSheetVectorDrawable(context: Context, kind: SheetIconKind, color: Int): Drawable {
        val density = context.resources.displayMetrics.density
        fun dpF(v: Float) = v * density

        return object : Drawable() {
            private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dpF(1.85f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                this.color = color
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                this.color = color
            }
            private val path = Path()
            private val rect = RectF()

            override fun getIntrinsicWidth(): Int = (20 * density).toInt()
            override fun getIntrinsicHeight(): Int = (20 * density).toInt()

            override fun draw(canvas: Canvas) {
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                when (kind) {
                    SheetIconKind.STAR -> {
                        path.reset()
                        val outerR = dpF(7.6f)
                        val innerR = dpF(3.5f)
                        for (i in 0 until 10) {
                            val r = if (i % 2 == 0) outerR else innerR
                            val rad = Math.toRadians((-90.0 + i * 36.0))
                            val x = cx + (r * Math.cos(rad)).toFloat()
                            val y = cy + (r * Math.sin(rad)).toFloat()
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BOOKMARKS -> {
                        path.reset()
                        val w = dpF(5.6f)
                        val top = cy - dpF(7.0f)
                        val bot = cy + dpF(7.0f)
                        path.moveTo(cx - w, top)
                        path.lineTo(cx + w, top)
                        path.lineTo(cx + w, bot)
                        path.lineTo(cx, bot - dpF(3.6f))
                        path.lineTo(cx - w, bot)
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.SHIELD -> {
                        path.reset()
                        path.moveTo(cx, cy - dpF(7.5f))
                        path.lineTo(cx + dpF(6.4f), cy - dpF(4.8f))
                        path.lineTo(cx + dpF(6.4f), cy + dpF(0.6f))
                        path.quadTo(cx + dpF(6.0f), cy + dpF(5.5f), cx, cy + dpF(7.8f))
                        path.quadTo(cx - dpF(6.0f), cy + dpF(5.5f), cx - dpF(6.4f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(6.4f), cy - dpF(4.8f))
                        path.close()
                        canvas.drawPath(path, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(2.6f), cy + dpF(0.2f))
                        path.lineTo(cx - dpF(0.6f), cy + dpF(2.3f))
                        path.lineTo(cx + dpF(3.0f), cy - dpF(1.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BROOM -> {
                        rect.set(cx - dpF(5.6f), cy - dpF(4.4f), cx + dpF(5.6f), cy + dpF(7.2f))
                        canvas.drawRoundRect(rect, dpF(1.6f), dpF(1.6f), stroke)
                        canvas.drawLine(cx - dpF(7.0f), cy - dpF(4.4f), cx + dpF(7.0f), cy - dpF(4.4f), stroke)
                        canvas.drawLine(cx - dpF(2.4f), cy - dpF(6.8f), cx + dpF(2.4f), cy - dpF(6.8f), stroke)
                        canvas.drawLine(cx - dpF(1.8f), cy - dpF(1.2f), cx - dpF(1.8f), cy + dpF(4.2f), stroke)
                        canvas.drawLine(cx + dpF(1.8f), cy - dpF(1.2f), cx + dpF(1.8f), cy + dpF(4.2f), stroke)
                    }
                    SheetIconKind.SETTINGS -> {
                        canvas.drawCircle(cx, cy, dpF(2.8f), stroke)
                        canvas.drawCircle(cx, cy, dpF(6.2f), stroke)
                        for (deg in 0 until 360 step 45) {
                            val rad = Math.toRadians(deg.toDouble())
                            val x1 = cx + (dpF(5.8f) * Math.cos(rad)).toFloat()
                            val y1 = cy + (dpF(5.8f) * Math.sin(rad)).toFloat()
                            val x2 = cx + (dpF(7.6f) * Math.cos(rad)).toFloat()
                            val y2 = cy + (dpF(7.6f) * Math.sin(rad)).toFloat()
                            canvas.drawLine(x1, y1, x2, y2, stroke)
                        }
                    }
                    SheetIconKind.THREADS, SheetIconKind.SPEED_BOLT -> {
                        path.reset()
                        path.moveTo(cx + dpF(1.2f), cy - dpF(7.6f))
                        path.lineTo(cx - dpF(4.8f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(0.4f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(1.2f), cy + dpF(7.6f))
                        path.lineTo(cx + dpF(4.8f), cy - dpF(0.6f))
                        path.lineTo(cx - dpF(0.4f), cy - dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.STREAM_MUX -> {
                        rect.set(cx - dpF(6.8f), cy - dpF(5.6f), cx + dpF(6.8f), cy + dpF(5.6f))
                        canvas.drawRoundRect(rect, dpF(2.0f), dpF(2.0f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(1.8f), cy - dpF(2.6f))
                        path.lineTo(cx + dpF(2.8f), cy)
                        path.lineTo(cx - dpF(1.8f), cy + dpF(2.6f))
                        path.close()
                        canvas.drawPath(path, fill)
                    }
                    SheetIconKind.SELF_HEAL -> {
                        rect.set(cx - dpF(6.4f), cy - dpF(6.4f), cx + dpF(6.4f), cy + dpF(6.4f))
                        canvas.drawArc(rect, 35f, 285f, false, stroke)
                        canvas.drawLine(cx, cy - dpF(2.6f), cx, cy + dpF(2.6f), stroke)
                        canvas.drawLine(cx - dpF(2.6f), cy, cx + dpF(2.6f), cy, stroke)
                    }
                    SheetIconKind.CHIP_DECODER -> {
                        rect.set(cx - dpF(4.8f), cy - dpF(4.8f), cx + dpF(4.8f), cy + dpF(4.8f))
                        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), stroke)
                        for (o in floatArrayOf(-2.4f, 2.4f)) {
                            val d = dpF(o)
                            canvas.drawLine(cx + d, cy - dpF(7.2f), cx + d, cy - dpF(4.8f), stroke)
                            canvas.drawLine(cx + d, cy + dpF(4.8f), cx + d, cy + dpF(7.2f), stroke)
                            canvas.drawLine(cx - dpF(7.2f), cy + d, cx - dpF(4.8f), cy + d, stroke)
                            canvas.drawLine(cx + dpF(4.8f), cy + d, cx + dpF(7.2f), cy + d, stroke)
                        }
                    }
                    SheetIconKind.LOOP -> {
                        rect.set(cx - dpF(6.8f), cy - dpF(4.2f), cx + dpF(6.8f), cy + dpF(4.2f))
                        canvas.drawRoundRect(rect, dpF(4.2f), dpF(4.2f), stroke)
                    }
                    SheetIconKind.FILTER -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.8f), cy - dpF(5.6f))
                        path.lineTo(cx + dpF(6.8f), cy - dpF(5.6f))
                        path.lineTo(cx + dpF(1.8f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(1.8f), cy + dpF(6.2f))
                        path.lineTo(cx - dpF(1.8f), cy + dpF(4.6f))
                        path.lineTo(cx - dpF(1.8f), cy + dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                }
            }

            override fun setAlpha(alpha: Int) {
                stroke.alpha = alpha
                fill.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                stroke.colorFilter = colorFilter
                fill.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun applyBottomNavInsets(view: View, context: Context) {
        val padLeft = view.paddingLeft
        val padTop = view.paddingTop
        val padRight = view.paddingRight
        val baseBottom = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(padLeft, padTop, padRight, maxOf(navBottom + dp(10, context), baseBottom))
            insets
        }
    }

    private fun expandSheetCleanly(dialog: BottomSheetDialog) {
        dialog.setOnShowListener {
            dialog.window?.navigationBarColor = Color.WHITE
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                bottomSheet.setBackgroundColor(Color.TRANSPARENT)
                BottomSheetBehavior.from(bottomSheet).state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
    }

    private fun dp(v: Int, context: Context): Int = (v * context.resources.displayMetrics.density).toInt()
}
