package com.jinbit.fastvideo.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jinbit.fastvideo.R
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.model.BookmarkItem
import com.jinbit.fastvideo.model.StoragePaths
import com.jinbit.fastvideo.model.VideoFolderBucket
import com.jinbit.fastvideo.sniffer.AdBlocker
import java.util.Collections

object BrowserSheets {

    private enum class SheetIconKind {
        STAR, BOOKMARKS, SHIELD, BROOM, SETTINGS,
        THREADS, STREAM_MUX, SELF_HEAL, CHIP_DECODER, LOOP, SPEED_BOLT, FILTER, FOLDER,
        PIN_TOP, EDIT_PEN, DELETE_TRASH, DRAG_HANDLE, PLAY_TRIANGLE,
        HOME_TAB, PLUS, CLOSE_X, BACK_CHEVRON, FORWARD_CHEVRON, BACK_ARROW, CHECK_MARK
    }

    data class TabUiEntry(
        val id: Int,
        val title: String,
        val url: String,
        val isHome: Boolean,
        val isActive: Boolean,
        val sniffCount: Int
    )

    private class PopoverPage(
        val widthDp: Int,
        val hasTextInput: Boolean,
        val builder: (PopoverSession) -> View
    )

    private class PopoverSession(
        val context: Context,
        val dialog: Dialog,
        private val cardOuter: LinearLayout,
        private val baseYTop: Int,
        private val availHeight: Int
    ) {
        private val stack = ArrayList<PopoverPage>()

        val canPop: Boolean
            get() = stack.size > 1

        fun push(widthDp: Int, hasTextInput: Boolean = false, builder: (PopoverSession) -> View) {
            hideKeyboard()
            stack.add(PopoverPage(widthDp, hasTextInput, builder))
            renderCurrent()
        }

        fun pop() {
            hideKeyboard()
            if (stack.size > 1) {
                stack.removeAt(stack.lastIndex)
                renderCurrent()
            } else {
                dialog.dismiss()
            }
        }

        fun refreshCurrent() {
            if (stack.isNotEmpty()) {
                renderCurrent()
            }
        }

        fun dismiss() {
            hideKeyboard()
            dialog.dismiss()
        }

        private fun hideKeyboard() {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(cardOuter.windowToken, 0)
        }

        private fun renderCurrent() {
            val top = stack.lastOrNull() ?: return
            val dm = context.resources.displayMetrics
            val targetWidth = minOf(dp(top.widthDp, context), dm.widthPixels - dp(20, context))

            val contentView = top.builder(this)
            cardOuter.removeAllViews()
            cardOuter.addView(contentView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            cardOuter.measure(
                View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((availHeight * 0.88f).toInt(), View.MeasureSpec.AT_MOST)
            )
            val measuredH = cardOuter.measuredHeight
            val safeMaxTop = (availHeight - measuredH - dp(24, context)).coerceAtLeast(dp(48, context))

            val desiredTop = if (top.hasTextInput) {
                minOf(baseYTop, (dm.heightPixels * 0.16f).toInt().coerceAtLeast(dp(52, context)))
            } else {
                baseYTop
            }
            val targetTop = minOf(desiredTop, safeMaxTop)
            val lp = cardOuter.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && (lp.width != targetWidth || lp.topMargin != targetTop)) {
                lp.width = targetWidth
                lp.topMargin = targetTop
                cardOuter.layoutParams = lp
            }
        }
    }

    private fun openPopoverSession(
        context: Context,
        anchorView: View?,
        initialWidthDp: Int,
        initialHasTextInput: Boolean = false,
        initialBuilder: (PopoverSession) -> View
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val dm = context.resources.displayMetrics
        val initWidth = minOf(dp(initialWidthDp, context), dm.widthPixels - dp(20, context))

        val visibleFrame = Rect()
        anchorView?.rootView?.getWindowVisibleDisplayFrame(visibleFrame)
        val availH = visibleFrame.height().takeIf { it > dp(240, context) } ?: dm.heightPixels

        val maxTop = (availH * 0.52f).toInt().coerceAtLeast(dp(56, context))
        val yTop = if (anchorView != null) {
            val anchorLoc = IntArray(2)
            anchorView.getLocationOnScreen(anchorLoc)
            val frameTop = if (visibleFrame.height() > 0) visibleFrame.top else 0
            val rawBelow = anchorLoc[1] + anchorView.height - frameTop + dp(6, context)
            rawBelow.coerceIn(dp(48, context), maxTop)
        } else {
            (availH * 0.22f).toInt().coerceAtLeast(dp(56, context))
        }

        val scrim = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#1E000000"))
            clipChildren = false
            clipToPadding = false
        }

        val cardOuter = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            clipToOutline = true
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#E6ECF2"))
            }
            elevation = dp(12, context).toFloat()
        }

        scrim.addView(
            cardOuter,
            FrameLayout.LayoutParams(initWidth, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = yTop
                rightMargin = dp(10, context)
            }
        )

        val session = PopoverSession(context, dialog, cardOuter, yTop, availH)
        scrim.setOnClickListener { session.dismiss() }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && session.canPop) {
                session.pop()
                true
            } else {
                false
            }
        }

        dialog.setContentView(scrim, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        dialog.window?.let { win ->
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            win.setLayout(MATCH_PARENT, MATCH_PARENT)
        }

        session.push(initialWidthDp, hasTextInput = initialHasTextInput, builder = initialBuilder)
        dialog.show()
    }

    private fun buildPopoverHeader(
        context: Context,
        session: PopoverSession,
        title: String,
        badgeText: String? = null,
        trailingExtraView: View? = null,
        showCloseIcon: Boolean = true
    ): LinearLayout {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                dp(if (session.canPop) 6 else 14, context),
                dp(10, context),
                dp(10, context),
                dp(8, context)
            )
        }

        if (session.canPop) {
            val backBtn = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.BACK_CHEVRON, Color.parseColor("#1A1D1F")))
                contentDescription = "返回上一级"
                applyBorderlessRipple(context)
                setOnClickListener { session.pop() }
            }
            header.addView(backBtn, LinearLayout.LayoutParams(dp(32, context), dp(32, context)))
        }

        val tvTitle = TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            if (session.canPop) {
                setPadding(dp(2, context), 0, 0, 0)
                setOnClickListener { session.pop() }
            }
        }
        header.addView(tvTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        if (!badgeText.isNullOrBlank()) {
            val tvBadge = TextView(context).apply {
                text = badgeText
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7, context), dp(1, context), dp(7, context), dp(1, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E6F8EE"))
                    cornerRadius = dp(9, context).toFloat()
                }
            }
            header.addView(tvBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(6, context)
            })
        }

        header.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))

        if (trailingExtraView != null) {
            header.addView(trailingExtraView)
        }

        if (showCloseIcon) {
            val btnClose = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#8A939E")))
                contentDescription = "关闭"
                applyBorderlessRipple(context)
                setOnClickListener { session.dismiss() }
            }
            header.addView(btnClose, LinearLayout.LayoutParams(dp(32, context), dp(32, context)).apply {
                if (trailingExtraView != null) leftMargin = dp(4, context)
            })
        }
        return header
    }

    // =========================================================================
    // 1. Tabs Top-Right Popover
    // =========================================================================

    fun showTabsSheet(
        context: Context,
        anchorView: View,
        entriesProvider: () -> List<TabUiEntry>,
        onSelectTab: (Int) -> Unit,
        onCloseTab: (Int) -> Boolean,
        onCloseOtherTabs: () -> Unit,
        onNewTab: () -> Unit
    ) {
        val dm = context.resources.displayMetrics
        openPopoverSession(context, anchorView, initialWidthDp = 312) { session ->
            val wrap = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12, context), dp(12, context), dp(12, context), dp(10, context))
            }

            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4, context), 0, dp(2, context), dp(10, context))
            }
            val tvTitle = TextView(context).apply {
                text = "标签页"
                setTextColor(Color.parseColor("#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val tvCountBadge = TextView(context).apply {
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(7, context), dp(1, context), dp(7, context), dp(1, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E6F8EE"))
                    cornerRadius = dp(9, context).toFloat()
                }
            }
            val btnCloseOthers = TextView(context).apply {
                text = "关闭其它"
                setTextColor(Color.parseColor("#6F767E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8, context), dp(5, context), dp(8, context), dp(5, context))
                applyBorderlessRipple(context)
            }
            val btnNewTop = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(11, context), dp(6, context), dp(12, context), dp(6, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18B368"))
                    cornerRadius = dp(16, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    session.dismiss()
                    onNewTab()
                }
                addView(
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.PLUS, Color.WHITE))
                    },
                    LinearLayout.LayoutParams(dp(15, context), dp(15, context))
                )
                addView(
                    TextView(context).apply {
                        text = "新建"
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(4, context), 0, 0, 0)
                    }
                )
            }

            headerRow.addView(tvTitle)
            headerRow.addView(tvCountBadge, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                leftMargin = dp(6, context)
            })
            headerRow.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))
            headerRow.addView(btnCloseOthers, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                rightMargin = dp(6, context)
            })
            headerRow.addView(btnNewTop)
            wrap.addView(headerRow)

            wrap.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(6, context)
            })

            val maxScrollH = (dm.heightPixels * 0.50f).toInt()
            val listScroll = CappedScrollView(context, maxScrollH)
            val listCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            listScroll.addView(listCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            wrap.addView(listScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            fun rebuildTabs() {
                listCol.removeAllViews()
                val items = entriesProvider()
                tvCountBadge.text = "${items.size}"
                btnCloseOthers.visibility = if (items.size > 1) View.VISIBLE else View.GONE

                items.forEachIndexed { idx, entry ->
                    val rowCard = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10, context), dp(9, context), dp(6, context), dp(9, context))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (entry.isActive) "#F2FBF6" else "#F8FAFC"))
                            cornerRadius = dp(13, context).toFloat()
                            setStroke(
                                dp(if (entry.isActive) 2 else 1, context),
                                Color.parseColor(if (entry.isActive) "#18B368" else "#EEF2F6")
                            )
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            session.dismiss()
                            onSelectTab(idx)
                        }
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(3, context)
                            bottomMargin = dp(3, context)
                        }
                    }

                    val avatar = FrameLayout(context).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(36, context), dp(36, context))
                        if (entry.isHome) {
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#E6F8EE"))
                                cornerRadius = dp(10, context).toFloat()
                            }
                            addView(
                                ImageView(context).apply {
                                    scaleType = ImageView.ScaleType.CENTER
                                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.HOME_TAB, Color.parseColor("#18B368")))
                                },
                                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                            )
                        } else {
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor(bookmarkBadgeHex(entry.url)))
                                cornerRadius = dp(10, context).toFloat()
                            }
                            val initial = entry.title.trim().firstOrNull { !it.isWhitespace() }?.uppercaseChar()?.toString() ?: "W"
                            addView(
                                TextView(context).apply {
                                    text = initial
                                    setTextColor(Color.WHITE)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                    typeface = Typeface.DEFAULT_BOLD
                                    includeFontPadding = false
                                    gravity = Gravity.CENTER
                                },
                                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                            )
                        }
                    }
                    rowCard.addView(avatar)

                    val textCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10, context), 0, dp(6, context), 0)
                    }
                    val titleLine = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val tvTabTitle = TextView(context).apply {
                        text = if (entry.isHome) "起始页" else entry.title.ifBlank { entry.url }
                        setTextColor(Color.parseColor("#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    titleLine.addView(tvTabTitle, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    if (entry.isActive) {
                        val activeTag = TextView(context).apply {
                            text = "当前"
                            setTextColor(Color.parseColor("#18B368"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                            typeface = Typeface.DEFAULT_BOLD
                            setPadding(dp(5, context), dp(1, context), dp(5, context), dp(1, context))
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor("#DCF5E7"))
                                cornerRadius = dp(5, context).toFloat()
                            }
                        }
                        titleLine.addView(activeTag, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            leftMargin = dp(6, context)
                        })
                    }

                    val subText = when {
                        entry.isHome -> "常用书签与网址导航"
                        entry.sniffCount > 0 -> {
                            val host = runCatching { android.net.Uri.parse(entry.url).host.orEmpty() }.getOrDefault("").ifBlank { entry.url }
                            "已嗅探 ${entry.sniffCount} 个视频 · $host"
                        }
                        else -> entry.url
                    }
                    val tvSub = TextView(context).apply {
                        text = subText
                        setTextColor(Color.parseColor(if (!entry.isHome && entry.sniffCount > 0) "#18B368" else "#7A828C"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(1, context), 0, 0)
                    }

                    textCol.addView(titleLine)
                    textCol.addView(tvSub)
                    rowCard.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                    val canClose = items.size > 1 || !entry.isHome
                    if (canClose) {
                        val btnClose = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER
                            setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#8A939E")))
                            contentDescription = "关闭标签页"
                            applyBorderlessRipple(context)
                            layoutParams = LinearLayout.LayoutParams(dp(34, context), dp(34, context))
                            setOnClickListener {
                                val keepOpen = onCloseTab(idx)
                                if (keepOpen) rebuildTabs() else session.dismiss()
                            }
                        }
                        rowCard.addView(btnClose)
                    }

                    listCol.addView(rowCard)
                }
            }

            btnCloseOthers.setOnClickListener {
                onCloseOtherTabs()
                rebuildTabs()
            }
            rebuildTabs()
            wrap
        }
    }

    // =========================================================================
    // 2. Three-Dots Menu + Unified Multi-Level Drill-Down Stack
    // =========================================================================

    fun showBrowserMenuSheet(
        context: Context,
        anchorView: View,
        canBookmarkCurrentPage: Boolean,
        currentTitle: String,
        currentUrl: String,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit,
        onAdBlockToggled: (Boolean) -> Unit,
        onClearWebCache: () -> Unit,
        onClearWebCacheQuietly: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 316) { session ->
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6, context), 0, dp(6, context))
            }

            val bookmarkCount = DownloadRepository.getBookmarks().size

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.STAR,
                    iconTint = "#F59E0B",
                    iconBg = "#FEF3C7",
                    title = "收藏当前网页",
                    subtitle = "保存到起始页常用书签",
                    trailingValue = null
                ) {
                    if (!canBookmarkCurrentPage) {
                        Toast.makeText(context, "请先打开一个网页再收藏", Toast.LENGTH_SHORT).show()
                    } else {
                        session.push(344, hasTextInput = true) { sub ->
                            buildEditBookmarkView(
                                session = sub,
                                initial = null,
                                dialogTitle = "添加书签",
                                defaultTitle = currentTitle,
                                defaultUrl = currentUrl
                            ) { created ->
                                val list = DownloadRepository.getBookmarks().toMutableList()
                                list.add(created)
                                DownloadRepository.saveBookmarks(list)
                                onBookmarksChanged()
                                Toast.makeText(context, "书签已保存", Toast.LENGTH_SHORT).show()
                                sub.dismiss()
                            }
                        }
                    }
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.BOOKMARKS,
                    iconTint = "#3B82F6",
                    iconBg = "#DBEAFE",
                    title = "管理书签与排序",
                    subtitle = "拖拽排序、置顶、编辑或删除",
                    trailingValue = "$bookmarkCount 个"
                ) {
                    session.push(366) { sub ->
                        buildBookmarkManagerView(
                            session = sub,
                            onOpenUrl = onOpenUrl,
                            onBookmarksChanged = onBookmarksChanged
                        )
                    }
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildSwitchRow(
                    context = context,
                    iconKind = SheetIconKind.SHIELD,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = "广告与弹窗拦截",
                    subtitle = "屏蔽悬浮直播框与恶意跳转",
                    checked = AdBlocker.enabled
                ) { enabled ->
                    DownloadRepository.setAdBlockEnabled(enabled)
                    onAdBlockToggled(enabled)
                }
            )
            col.addView(buildDivider(context))

            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.BROOM,
                    iconTint = "#0EA5E9",
                    iconBg = "#E0F2FE",
                    title = "清除网页缓存",
                    subtitle = "释放图片与脚本缓存（保留视频）",
                    trailingValue = null
                ) {
                    session.dismiss()
                    onClearWebCache()
                }
            )

            col.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#EEF2F6"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(5, context)))

            val decLabel = if (DownloadRepository.isDefaultSoftwareDecoder()) "软解" else "硬解"
            val muxLabel = if (DownloadRepository.isStreamDirectMuxEnabled()) "流式直写" else "合卷保断点"
            col.addView(
                buildActionRow(
                    context = context,
                    iconKind = SheetIconKind.SETTINGS,
                    iconTint = "#475569",
                    iconBg = "#F1F5F9",
                    title = "设置中心",
                    subtitle = "${DownloadRepository.threadCount.value}线程 · $muxLabel · $decLabel",
                    trailingValue = null
                ) {
                    session.dismiss()
                    showSettingsPage(
                        context = context,
                        onAdBlockChanged = onAdBlockToggled,
                        onClearWebCacheQuietly = onClearWebCacheQuietly
                    )
                }
            )
            col
        }
    }

    // =========================================================================
    // 3. Full-Screen Settings Page + Inline Segmented Capsule Selectors
    // =========================================================================

    fun showSettingsPage(
        context: Context,
        onAdBlockChanged: (Boolean) -> Unit,
        onClearWebCacheQuietly: () -> Unit
    ) {
        val pageDialog = Dialog(context, R.style.Theme_FastVideo)
        pageDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16, context), dp(10, context), dp(12, context), dp(10, context))
        }

        val tvPageTitle = TextView(context).apply {
            text = "设置中心"
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        topBar.addView(tvPageTitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        topBar.addView(View(context), LinearLayout.LayoutParams(0, dp(1, context), 1f))

        val btnClose = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F6"))
                cornerRadius = dp(18, context).toFloat()
            }
            contentDescription = "关闭"
            isClickable = true
            isFocusable = true
            setOnClickListener { pageDialog.dismiss() }
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CLOSE_X, Color.parseColor("#475569")))
                },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
            )
        }
        topBar.addView(btnClose, LinearLayout.LayoutParams(dp(36, context), dp(36, context)))

        root.addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#EAECEF"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(Color.parseColor("#F5F7FA"))
        }

        val contentCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), dp(6, context), dp(14, context), dp(28, context))
        }

        // Section 1: Download Engine
        contentCol.addView(sectionHeader(context, "下载引擎"))
        val dlCard = buildCardContainer(context)

        val threadOpts = intArrayOf(1, 4, 8, 16, 24, 32)
        val threadLabels = threadOpts.map { "$it" }
        val curThreadIdx = threadOpts.indexOf(DownloadRepository.threadCount.value).let { if (it >= 0) it else 4 }
        dlCard.addView(
            buildSegmentedCapsuleRow(
                context = context,
                iconKind = SheetIconKind.THREADS,
                iconTint = "#18B368",
                iconBg = "#E6F8EE",
                title = "并发下载线程数",
                subtitle = "多线程极速拉取 · 遇风控调至 1 线程，日常推荐 24 线程",
                options = threadLabels,
                initialIndex = curThreadIdx
            ) { which ->
                DownloadRepository.setThreadCount(threadOpts[which])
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
                subtitle = "开启：M3U8 边下边写 MP4，下完即成片（不保断点）；关闭：每 64 片合卷暂存，暂停或强退可断点续传",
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

        val isSwInit = DownloadRepository.isDefaultSoftwareDecoder()
        playerCard.addView(
            buildSegmentedCapsuleRow(
                context = context,
                iconKind = SheetIconKind.CHIP_DECODER,
                iconTint = "#7C3AED",
                iconBg = "#EDE9FE",
                title = "默认解码方式",
                subtitle = "默认硬解省电且高倍速流畅，遇特殊异常编码片源可切软解",
                options = listOf("硬件解码", "CPU 软解"),
                initialIndex = if (isSwInit) 1 else 0
            ) { which ->
                DownloadRepository.setDefaultSoftwareDecoder(which == 1)
            }
        )
        playerCard.addView(buildDivider(context))

        val curLoopInit = DownloadRepository.getPlayerLoopMode().coerceIn(0, 2)
        playerCard.addView(
            buildSegmentedCapsuleRow(
                context = context,
                iconKind = SheetIconKind.LOOP,
                iconTint = "#0891B2",
                iconBg = "#CFFAFE",
                title = "默认连播模式",
                subtitle = "本地视频播放结束后的自动衔接方式",
                options = listOf("单循环", "列表循环", "随机循环"),
                initialIndex = curLoopInit
            ) { which ->
                DownloadRepository.setPlayerLoopMode(which)
            }
        )
        playerCard.addView(buildDivider(context))

        val lpSpeeds = intArrayOf(2, 3, 4, 6)
        val curLpIdx = lpSpeeds.indexOf(DownloadRepository.getLongPressSpeed()).let { if (it >= 0) it else 1 }
        playerCard.addView(
            buildSegmentedCapsuleRow(
                context = context,
                iconKind = SheetIconKind.SPEED_BOLT,
                iconTint = "#EA580C",
                iconBg = "#FFEDD5",
                title = "长按屏幕快进倍速",
                subtitle = "播放时按住画面触发的临时倍速档位（默认 3x）",
                options = lpSpeeds.map { "${it}x" },
                initialIndex = curLpIdx
            ) { which ->
                DownloadRepository.setLongPressSpeed(lpSpeeds[which])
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
                subtitle = "嗅探到正片后自动剔除 ≤15 秒预览流",
                checked = DownloadRepository.isShortClipFilterEnabled()
            ) { enabled ->
                DownloadRepository.setShortClipFilterEnabled(enabled)
            }
        )
        webCard.addView(buildDivider(context))

        webCard.addView(
            buildSwitchRow(
                context = context,
                iconKind = SheetIconKind.FOLDER,
                iconTint = "#3B82F6",
                iconBg = "#DBEAFE",
                title = "扫描隐藏与 .nomedia 目录",
                subtitle = "在本地视频库「按文件夹 / 全部视频」中收录带 .nomedia 的私人目录",
                checked = DownloadRepository.isScanHiddenDirsEnabled()
            ) { enabled ->
                DownloadRepository.setScanHiddenDirsEnabled(enabled)
            }
        )
        webCard.addView(buildDivider(context))

        val cacheBytes = DownloadRepository.calculateReclaimableCacheBytes()
        val cacheStrInit = if (cacheBytes > 1024L) StoragePaths.formatBytes(cacheBytes) else "0 KB"
        var tvCacheTrailing: TextView? = null
        val clearCacheRow = buildActionRow(
            context = context,
            iconKind = SheetIconKind.BROOM,
            iconTint = "#E11D48",
            iconBg = "#FFE4E6",
            title = "一键清理临时缓存",
            subtitle = "清理废弃分片与网页缓存（保留断点与视频库）",
            trailingValue = cacheStrInit,
            onTrailingViewCreated = { tvCacheTrailing = it }
        ) {
            val freed = DownloadRepository.clearReclaimableCache()
            onClearWebCacheQuietly()
            tvCacheTrailing?.text = "0 KB"
            val msg = if (freed > 1024L) {
                "已清理缓存，释放 ${StoragePaths.formatBytes(freed)}"
            } else {
                "已清理网页与临时缓存"
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
        webCard.addView(clearCacheRow)
        contentCol.addView(webCard)

        scroll.addView(contentCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val topSys = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            val topPad = if (Build.VERSION.SDK_INT >= 35 || loc[1] == 0) topSys.top else 0
            topBar.setPadding(dp(16, context), topPad + dp(10, context), dp(12, context), dp(10, context))
            v.setPadding(navBars.left, 0, navBars.right, 0)
            contentCol.setPadding(
                dp(14, context),
                dp(6, context),
                dp(14, context),
                maxOf(navBars.bottom + dp(20, context), dp(28, context))
            )
            insets
        }

        pageDialog.setContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        pageDialog.window?.let { win ->
            win.setLayout(MATCH_PARENT, MATCH_PARENT)
            win.statusBarColor = Color.WHITE
            win.navigationBarColor = Color.parseColor("#F5F7FA")
            WindowCompat.getInsetsController(win, root).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
        pageDialog.show()
    }

    private fun buildSegmentedCapsuleRow(
        context: Context,
        iconKind: SheetIconKind,
        iconTint: String,
        iconBg: String,
        title: String,
        subtitle: String,
        options: List<String>,
        initialIndex: Int,
        onSelected: (Int) -> Unit
    ): LinearLayout {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), dp(12, context), dp(12, context), dp(12, context))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10, context), 0, dp(4, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.3f)
            setPadding(0, dp(2, context), 0, 0)
        })
        headerRow.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        outer.addView(headerRow)

        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3, context), dp(3, context), dp(3, context), dp(3, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EEF2F6"))
                cornerRadius = dp(11, context).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(10, context)
            }
        }

        val pillViews = ArrayList<TextView>(options.size)
        var currentSelected = initialIndex.coerceIn(0, (options.size - 1).coerceAtLeast(0))

        fun applyCapsuleStyles() {
            pillViews.forEachIndexed { idx, tv ->
                val active = (idx == currentSelected)
                tv.setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#475569"))
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.background = GradientDrawable().apply {
                    setColor(if (active) Color.parseColor("#18B368") else Color.TRANSPARENT)
                    cornerRadius = dp(9, context).toFloat()
                }
            }
        }

        options.forEachIndexed { idx, label ->
            val pill = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(4, context), 0, dp(4, context), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (currentSelected != idx) {
                        currentSelected = idx
                        applyCapsuleStyles()
                        onSelected(idx)
                    }
                }
            }
            pillViews.add(pill)
            track.addView(
                pill,
                LinearLayout.LayoutParams(0, dp(34, context), 1f).apply {
                    if (idx > 0) leftMargin = dp(2, context)
                }
            )
        }
        applyCapsuleStyles()
        outer.addView(track)
        return outer
    }

    private fun buildSingleChoiceView(
        session: PopoverSession,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(10, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(8, context)
        })

        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), 0, dp(12, context), 0)
        }

        options.forEachIndexed { idx, label ->
            val sel = (idx == selectedIndex)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14, context), dp(11, context), dp(12, context), dp(11, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (sel) "#F2FBF6" else "#F8FAFC"))
                    cornerRadius = dp(12, context).toFloat()
                    setStroke(
                        dp(if (sel) 2 else 1, context),
                        Color.parseColor(if (sel) "#18B368" else "#EEF2F6")
                    )
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onSelected(idx)
                    session.pop()
                }
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(3, context)
                    bottomMargin = dp(3, context)
                }
            }

            val tv = TextView(context).apply {
                text = label
                setTextColor(Color.parseColor(if (sel) "#138A4E" else "#1A1D1F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            row.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            if (sel) {
                row.addView(
                    ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                    },
                    LinearLayout.LayoutParams(dp(20, context), dp(20, context))
                )
            }
            listCol.addView(row)
        }

        outer.addView(listCol)
        return outer
    }

    fun showThreadPickerPopover(context: Context, anchorView: View) {
        val opts = intArrayOf(1, 4, 8, 16, 24, 32)
        val labels = opts.map { n ->
            when (n) {
                1 -> "1 线程顺序下载（防风控）"
                24 -> "24 线程并发（推荐）"
                else -> "$n 线程并发"
            }
        }
        val checked = opts.indexOf(DownloadRepository.threadCount.value).let { if (it >= 0) it else -1 }
        openPopoverSession(context, anchorView, initialWidthDp = 308) { session ->
            buildSingleChoiceView(session, "M3U8 并发下载线程", labels, checked) { which ->
                DownloadRepository.setThreadCount(opts[which])
            }
        }
    }

    fun showSingleChoicePopover(
        context: Context,
        anchorView: View?,
        title: String,
        options: List<String>,
        selectedIndex: Int,
        widthDp: Int = 296,
        onSelected: (Int) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = widthDp) { session ->
            buildSingleChoiceView(session, title, options, selectedIndex, onSelected)
        }
    }

    // =========================================================================
    // 4. Bookmark Manager + Edit/Add + Delete + Quick Actions (All Unified)
    // =========================================================================

    fun showBookmarkManagerSheet(
        context: Context,
        anchorView: View,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 366) { session ->
            buildBookmarkManagerView(session, onOpenUrl, onBookmarksChanged)
        }
    }

    fun showEditBookmarkDialog(
        context: Context,
        anchorView: View,
        initial: BookmarkItem?,
        dialogTitle: String = if (initial == null) "添加书签" else "编辑书签",
        defaultTitle: String = initial?.title.orEmpty(),
        defaultUrl: String = initial?.url.orEmpty(),
        onSaved: (BookmarkItem) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 344, initialHasTextInput = true) { session ->
            buildEditBookmarkView(
                session = session,
                initial = initial,
                dialogTitle = dialogTitle,
                defaultTitle = defaultTitle,
                defaultUrl = defaultUrl
            ) { saved ->
                onSaved(saved)
                session.dismiss()
            }
        }
    }

    fun showBookmarkQuickActionsPopover(
        context: Context,
        anchorView: View,
        items: List<BookmarkItem>,
        idx: Int,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ) {
        if (idx !in items.indices) return
        val item = items[idx]
        openPopoverSession(context, anchorView, initialWidthDp = 300) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = item.title))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            fun quickItem(
                icon: SheetIconKind,
                tint: String,
                bg: String,
                label: String,
                danger: Boolean = false,
                onClick: () -> Unit
            ): View {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
                    isClickable = true
                    isFocusable = true
                    val outVal = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                        setBackgroundResource(outVal.resourceId)
                    }
                    setOnClickListener { onClick() }
                    addView(buildIconBadge(context, icon, tint, bg, sizeDp = 32))
                    addView(TextView(context).apply {
                        text = label
                        setTextColor(Color.parseColor(if (danger) "#E11D48" else "#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(11, context), 0, 0, 0)
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            }

            if (idx > 0) {
                outer.addView(quickItem(SheetIconKind.PIN_TOP, "#18B368", "#E6F8EE", "置顶到第一位") {
                    val next = items.toMutableList()
                    val moved = next.removeAt(idx)
                    next.add(0, moved)
                    DownloadRepository.saveBookmarks(next)
                    onBookmarksChanged()
                    Toast.makeText(context, "已置顶：${item.title}", Toast.LENGTH_SHORT).show()
                    session.dismiss()
                })
                outer.addView(quickItem(SheetIconKind.BACK_CHEVRON, "#3B82F6", "#DBEAFE", "前移一位") {
                    val next = items.toMutableList()
                    Collections.swap(next, idx, idx - 1)
                    DownloadRepository.saveBookmarks(next)
                    onBookmarksChanged()
                    session.dismiss()
                })
            }
            if (idx < items.lastIndex) {
                outer.addView(quickItem(SheetIconKind.FORWARD_CHEVRON, "#3B82F6", "#DBEAFE", "后移一位") {
                    val next = items.toMutableList()
                    Collections.swap(next, idx, idx + 1)
                    DownloadRepository.saveBookmarks(next)
                    onBookmarksChanged()
                    session.dismiss()
                })
            }

            outer.addView(quickItem(SheetIconKind.EDIT_PEN, "#475569", "#F1F5F9", "编辑名称或网址") {
                session.push(344, hasTextInput = true) { sub ->
                    buildEditBookmarkView(sub, item) { updated ->
                        val cur = DownloadRepository.getBookmarks().toMutableList()
                        if (idx in cur.indices) {
                            cur[idx] = updated
                            DownloadRepository.saveBookmarks(cur)
                            onBookmarksChanged()
                        }
                        sub.dismiss()
                    }
                }
            })

            outer.addView(quickItem(SheetIconKind.BOOKMARKS, "#0EA5E9", "#E0F2FE", "打开拖拽自由排序") {
                session.push(366) { sub ->
                    buildBookmarkManagerView(sub, onOpenUrl = onOpenUrl, onBookmarksChanged = onBookmarksChanged)
                }
            })

            outer.addView(quickItem(SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", "删除该书签", danger = true) {
                session.push(316) { sub ->
                    buildConfirmView(
                        session = sub,
                        title = "删除书签",
                        message = "确定要删除书签「${item.title}」吗？",
                        confirmLabel = "删除"
                    ) {
                        val cur = DownloadRepository.getBookmarks().toMutableList()
                        if (idx in cur.indices) {
                            cur.removeAt(idx)
                            DownloadRepository.saveBookmarks(cur)
                            onBookmarksChanged()
                            Toast.makeText(context, "已删除：${item.title}", Toast.LENGTH_SHORT).show()
                        }
                        sub.dismiss()
                    }
                }
            })
            outer
        }
    }

    private fun buildBookmarkManagerView(
        session: PopoverSession,
        onOpenUrl: (String) -> Unit,
        onBookmarksChanged: () -> Unit
    ): View {
        val context = session.context
        val dm = context.resources.displayMetrics
        val data = DownloadRepository.getBookmarks().toMutableList()

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val btnAddPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10, context), dp(5, context), dp(11, context), dp(5, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18B368"))
                cornerRadius = dp(15, context).toFloat()
            }
            isClickable = true
            isFocusable = true
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.PLUS, Color.WHITE))
                },
                LinearLayout.LayoutParams(dp(14, context), dp(14, context))
            )
            addView(
                TextView(context).apply {
                    text = "新增"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(3, context), 0, 0, 0)
                }
            )
        }

        outer.addView(
            buildPopoverHeader(
                context = context,
                session = session,
                title = "管理书签",
                badgeText = "${data.size}",
                trailingExtraView = btnAddPill
            )
        )

        outer.addView(TextView(context).apply {
            text = "按住右侧 ≡ 上下拖动排序 · 点击书签直接访问"
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(14, context), 0, dp(14, context), dp(8, context))
        })

        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val emptyView = TextView(context).apply {
            text = "暂无书签，点击右上角「+ 新增」添加"
            setTextColor(Color.parseColor("#8A9099"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(20, context), dp(32, context), dp(20, context), dp(32, context))
        }

        val maxRvHeight = (dm.heightPixels * 0.56f).toInt()
        val rv = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxRvHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            layoutManager = LinearLayoutManager(context)
            setBackgroundColor(Color.parseColor("#F7F9FC"))
            setPadding(dp(10, context), dp(6, context), dp(10, context), dp(10, context))
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        fun syncEmptyState() {
            emptyView.visibility = if (data.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (data.isEmpty()) View.GONE else View.VISIBLE
        }

        fun persistNow() {
            DownloadRepository.saveBookmarks(data)
            onBookmarksChanged()
            syncEmptyState()
        }

        var touchHelperRef: ItemTouchHelper? = null

        class BookmarkVH(
            val card: LinearLayout,
            val badge: TextView,
            val tvTitle: TextView,
            val tvUrl: TextView,
            val textZone: LinearLayout,
            val btnPinTop: ImageView,
            val btnEdit: ImageView,
            val btnDelete: ImageView,
            val dragGrip: ImageView
        ) : RecyclerView.ViewHolder(card)

        val adapter = object : RecyclerView.Adapter<BookmarkVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookmarkVH {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10, context), dp(8, context), dp(4, context), dp(8, context))
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
                    }
                    layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(3, context)
                        bottomMargin = dp(3, context)
                    }
                }

                val badge = TextView(context).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                }
                card.addView(badge, LinearLayout.LayoutParams(dp(34, context), dp(34, context)))

                val textZone = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(9, context), 0, dp(4, context), 0)
                    isClickable = true
                    isFocusable = true
                    val outVal = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                        setBackgroundResource(outVal.resourceId)
                    }
                }
                val tvTitle = TextView(context).apply {
                    setTextColor(Color.parseColor("#1A1D1F"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.6f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvUrl = TextView(context).apply {
                    setTextColor(Color.parseColor("#7A828C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(1, context), 0, 0)
                }
                textZone.addView(tvTitle)
                textZone.addView(tvUrl)
                card.addView(textZone, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                fun iconBtn(kind: SheetIconKind, colorHex: String, wDp: Int = 30): ImageView {
                    return ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER
                        setImageDrawable(createSheetVectorDrawable(context, kind, Color.parseColor(colorHex)))
                        applyBorderlessRipple(context)
                        layoutParams = LinearLayout.LayoutParams(dp(wDp, context), dp(34, context))
                    }
                }

                val btnPinTop = iconBtn(SheetIconKind.PIN_TOP, "#18B368", 30)
                val btnEdit = iconBtn(SheetIconKind.EDIT_PEN, "#475569", 30)
                val btnDelete = iconBtn(SheetIconKind.DELETE_TRASH, "#EF4444", 30)
                val dragGrip = iconBtn(SheetIconKind.DRAG_HANDLE, "#94A3B8", 32)

                card.addView(btnPinTop)
                card.addView(btnEdit)
                card.addView(btnDelete)
                card.addView(dragGrip)

                return BookmarkVH(card, badge, tvTitle, tvUrl, textZone, btnPinTop, btnEdit, btnDelete, dragGrip)
            }

            @SuppressLint("ClickableViewAccessibility")
            override fun onBindViewHolder(holder: BookmarkVH, position: Int) {
                val item = data[position]
                holder.badge.text = item.title.trim().take(1).uppercase().ifBlank { "★" }
                holder.badge.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10, context).toFloat()
                    setColor(Color.parseColor(bookmarkBadgeHex(item.url)))
                }
                holder.tvTitle.text = item.title
                holder.tvUrl.text = item.url

                holder.btnPinTop.visibility = if (position == 0) View.INVISIBLE else View.VISIBLE
                holder.btnPinTop.isEnabled = position > 0

                holder.textZone.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val targetUrl = data[pos].url
                        session.dismiss()
                        onOpenUrl(targetUrl)
                    }
                }

                holder.btnPinTop.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos > 0 && pos < data.size) {
                        val moved = data.removeAt(pos)
                        data.add(0, moved)
                        notifyItemMoved(pos, 0)
                        notifyItemRangeChanged(0, pos + 1)
                        rv.scrollToPosition(0)
                        persistNow()
                        Toast.makeText(context, "已置顶：${moved.title}", Toast.LENGTH_SHORT).show()
                    }
                }

                holder.btnEdit.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val editing = data[pos]
                        session.push(344, hasTextInput = true) { sub ->
                            buildEditBookmarkView(sub, editing) { updated ->
                                val list = DownloadRepository.getBookmarks().toMutableList()
                                if (pos in list.indices) {
                                    list[pos] = updated
                                    DownloadRepository.saveBookmarks(list)
                                    onBookmarksChanged()
                                }
                                sub.pop()
                            }
                        }
                    }
                }

                holder.btnDelete.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos in data.indices) {
                        val target = data[pos]
                        session.push(316) { sub ->
                            buildConfirmView(
                                session = sub,
                                title = "删除书签",
                                message = "确定删除「${target.title}」吗？",
                                confirmLabel = "删除"
                            ) {
                                val list = DownloadRepository.getBookmarks().toMutableList()
                                if (pos in list.indices) {
                                    list.removeAt(pos)
                                    DownloadRepository.saveBookmarks(list)
                                    onBookmarksChanged()
                                }
                                sub.pop()
                            }
                        }
                    }
                }

                holder.dragGrip.setOnTouchListener { v, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        touchHelperRef?.startDrag(holder)
                    }
                    false
                }
            }

            override fun getItemCount(): Int = data.size
        }

        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val fromPos = viewHolder.bindingAdapterPosition
                val toPos = target.bindingAdapterPosition
                if (fromPos !in data.indices || toPos !in data.indices || fromPos == toPos) return false
                if (fromPos < toPos) {
                    for (i in fromPos until toPos) Collections.swap(data, i, i + 1)
                } else {
                    for (i in fromPos downTo toPos + 1) Collections.swap(data, i, i - 1)
                }
                adapter.notifyItemMoved(fromPos, toPos)
                DownloadRepository.saveBookmarks(data)
                onBookmarksChanged()
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder is BookmarkVH) {
                    viewHolder.card.elevation = dp(8, context).toFloat()
                    viewHolder.card.scaleX = 1.02f
                    viewHolder.card.scaleY = 1.02f
                    viewHolder.card.background = GradientDrawable().apply {
                        setColor(Color.parseColor("#F4FBF7"))
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#18B368"))
                    }
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (viewHolder is BookmarkVH) {
                    viewHolder.card.elevation = 0f
                    viewHolder.card.scaleX = 1f
                    viewHolder.card.scaleY = 1f
                    viewHolder.card.background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
                    }
                }
                adapter.notifyItemRangeChanged(0, data.size)
            }
        }

        val itemTouchHelper = ItemTouchHelper(callback)
        touchHelperRef = itemTouchHelper
        rv.adapter = adapter
        itemTouchHelper.attachToRecyclerView(rv)

        btnAddPill.setOnClickListener {
            session.push(344, hasTextInput = true) { sub ->
                buildEditBookmarkView(sub, null) { created ->
                    val list = DownloadRepository.getBookmarks().toMutableList()
                    list.add(created)
                    DownloadRepository.saveBookmarks(list)
                    onBookmarksChanged()
                    sub.pop()
                }
            }
        }

        syncEmptyState()
        outer.addView(emptyView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(rv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return outer
    }

    private fun buildEditBookmarkView(
        session: PopoverSession,
        initial: BookmarkItem?,
        dialogTitle: String = if (initial == null) "添加书签" else "编辑书签",
        defaultTitle: String = initial?.title.orEmpty(),
        defaultUrl: String = initial?.url.orEmpty(),
        onSaved: (BookmarkItem) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = dialogTitle))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(12, context)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), 0, dp(14, context), 0)
        }

        fun styledField(hintText: String, valueText: String): EditText {
            return EditText(context).apply {
                hint = hintText
                setText(valueText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(Color.parseColor("#1A1D1F"))
                setHintTextColor(Color.parseColor("#8A9099"))
                isSingleLine = true
                setPadding(dp(13, context), dp(10, context), dp(13, context), dp(10, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F4F6F9"))
                    cornerRadius = dp(12, context).toFloat()
                    setStroke(dp(1, context), Color.parseColor("#E3E8EF"))
                }
            }
        }

        val etTitle = styledField("书签名称（例如：Bilibili）", defaultTitle)
        val etUrl = styledField("网址 (https://...)", defaultUrl)
        body.addView(etTitle, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        body.addView(etUrl, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(10, context)
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14, context), 0, 0)
        }
        val btnCancel = buildPillButton(context, "取消", bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnSave = buildPillButton(context, "保存", bgHex = "#18B368", textHex = "#FFFFFF") {
            val t = etTitle.text?.toString()?.trim().orEmpty()
            val u = etUrl.text?.toString()?.trim().orEmpty()
            if (u.isBlank()) {
                Toast.makeText(context, "请输入网址", Toast.LENGTH_SHORT).show()
                return@buildPillButton
            }
            val normalizedUrl = if (u.startsWith("http://") || u.startsWith("https://")) u else "https://$u"
            onSaved(BookmarkItem(t.ifBlank { normalizedUrl }, normalizedUrl))
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(body)
        return outer
    }

    private fun buildSingleInputView(
        session: PopoverSession,
        title: String,
        initialValue: String,
        hintText: String,
        confirmLabel: String = "保存",
        onSave: (String) -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
            bottomMargin = dp(12, context)
        })

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14, context), 0, dp(14, context), 0)
        }
        val et = EditText(context).apply {
            hint = hintText
            setText(initialValue)
            setSelection(text?.length ?: 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1A1D1F"))
            setHintTextColor(Color.parseColor("#8A9099"))
            isSingleLine = true
            setPadding(dp(13, context), dp(10, context), dp(13, context), dp(10, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F4F6F9"))
                cornerRadius = dp(12, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#E3E8EF"))
            }
        }
        body.addView(et, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14, context), 0, 0)
        }
        val btnCancel = buildPillButton(context, "取消", bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnSave = buildPillButton(context, confirmLabel, bgHex = "#18B368", textHex = "#FFFFFF") {
            val v = et.text?.toString()?.trim().orEmpty()
            if (v.isBlank()) {
                Toast.makeText(context, "名称不能为空", Toast.LENGTH_SHORT).show()
                return@buildPillButton
            }
            onSave(v)
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(body)
        return outer
    }

    // =========================================================================
    // 5. Video Library / Download Queue / Sniff Sheet Unified Popovers
    // =========================================================================

    fun showVideoItemActionsPopover(
        context: Context,
        anchorView: View,
        videoName: String,
        fileDisplayName: String,
        fileSizeLabel: String,
        onPlay: () -> Unit,
        onRename: (String) -> Unit,
        onDelete: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 296) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = videoName))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            fun itemRow(
                icon: SheetIconKind,
                tint: String,
                bg: String,
                label: String,
                danger: Boolean = false,
                onClick: () -> Unit
            ): View {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
                    isClickable = true
                    isFocusable = true
                    val outVal = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                        setBackgroundResource(outVal.resourceId)
                    }
                    setOnClickListener { onClick() }
                    addView(buildIconBadge(context, icon, tint, bg, sizeDp = 32))
                    addView(TextView(context).apply {
                        text = label
                        setTextColor(Color.parseColor(if (danger) "#E11D48" else "#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(11, context), 0, 0, 0)
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            }

            outer.addView(itemRow(SheetIconKind.PLAY_TRIANGLE, "#18B368", "#E6F8EE", "立即播放") {
                session.dismiss()
                onPlay()
            })
            outer.addView(itemRow(SheetIconKind.EDIT_PEN, "#475569", "#F1F5F9", "重命名文件") {
                session.push(332, hasTextInput = true) { sub ->
                    buildSingleInputView(
                        session = sub,
                        title = "重命名视频",
                        initialValue = videoName,
                        hintText = "输入新视频名称"
                    ) { newName ->
                        onRename(newName)
                        sub.dismiss()
                    }
                }
            })
            outer.addView(itemRow(SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", "删除本地文件", danger = true) {
                session.push(324) { sub ->
                    buildConfirmView(
                        session = sub,
                        title = "确认删除视频",
                        message = "确定从手机彻底删除该文件（释放 $fileSizeLabel）吗？\n\n$fileDisplayName",
                        confirmLabel = "彻底删除"
                    ) {
                        onDelete()
                        sub.dismiss()
                    }
                }
            })
            outer
        }
    }

    fun showDownloadTaskActionsPopover(
        context: Context,
        anchorView: View,
        taskTitle: String,
        originUrl: String,
        onOpenOrigin: () -> Unit,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 296) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = taskTitle))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(4, context)
            })

            fun itemRow(
                icon: SheetIconKind,
                tint: String,
                bg: String,
                label: String,
                danger: Boolean = false,
                onClick: () -> Unit
            ): View {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
                    isClickable = true
                    isFocusable = true
                    val outVal = TypedValue()
                    if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                        setBackgroundResource(outVal.resourceId)
                    }
                    setOnClickListener { onClick() }
                    addView(buildIconBadge(context, icon, tint, bg, sizeDp = 32))
                    addView(TextView(context).apply {
                        text = label
                        setTextColor(Color.parseColor(if (danger) "#E11D48" else "#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(11, context), 0, 0, 0)
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
            }

            if (originUrl.isNotBlank()) {
                outer.addView(itemRow(SheetIconKind.HOME_TAB, "#18B368", "#E6F8EE", "打开来源网页") {
                    session.dismiss()
                    onOpenOrigin()
                })
                outer.addView(itemRow(SheetIconKind.BOOKMARKS, "#2563EB", "#DBEAFE", "复制来源链接") {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("FastVideo Source URL", originUrl))
                    Toast.makeText(context, "已复制来源链接", Toast.LENGTH_SHORT).show()
                    session.dismiss()
                })
            }

            outer.addView(itemRow(SheetIconKind.DELETE_TRASH, "#E11D48", "#FFE4E6", "删除下载项", danger = true) {
                session.push(324) { sub ->
                    val subOuter = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, 0, 0, dp(12, context))
                    }
                    subOuter.addView(buildPopoverHeader(context, sub, title = "删除下载项"))
                    subOuter.addView(View(context).apply {
                        setBackgroundColor(Color.parseColor("#F1F4F8"))
                    }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))
                    val body = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
                    }
                    body.addView(TextView(context).apply {
                        text = "要同时删除手机存储中的视频文件吗？\n$taskTitle"
                        setTextColor(Color.parseColor("#334155"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.4f)
                    })
                    body.addView(
                        buildPillButton(context, "连文件一起删", bgHex = "#EF4444", textHex = "#FFFFFF") {
                            onDeleteWithFile()
                            sub.dismiss()
                        },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14, context) }
                    )
                    val secondRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(8, context), 0, 0)
                    }
                    secondRow.addView(
                        buildPillButton(context, "仅移除记录", bgHex = "#EEF2F6", textHex = "#334155") {
                            onRemoveRecordOnly()
                            sub.dismiss()
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8, context) }
                    )
                    secondRow.addView(
                        buildPillButton(context, "取消", bgHex = "#F8FAFC", textHex = "#64748B") {
                            sub.pop()
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                    )
                    body.addView(secondRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    subOuter.addView(body)
                    subOuter
                }
            })
            outer
        }
    }

    fun showDeleteDownloadTaskPopover(
        context: Context,
        anchorView: View,
        taskTitle: String,
        onDeleteWithFile: () -> Unit,
        onRemoveRecordOnly: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 324) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = "删除下载项"))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
            }
            body.addView(TextView(context).apply {
                text = "要同时删除手机存储中的视频文件吗？\n$taskTitle"
                setTextColor(Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.4f)
            })

            body.addView(
                buildPillButton(context, "连文件一起删", bgHex = "#EF4444", textHex = "#FFFFFF") {
                    onDeleteWithFile()
                    session.dismiss()
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14, context) }
            )
            val secondRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8, context), 0, 0)
            }
            secondRow.addView(
                buildPillButton(context, "仅移除记录", bgHex = "#EEF2F6", textHex = "#334155") {
                    onRemoveRecordOnly()
                    session.dismiss()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8, context) }
            )
            secondRow.addView(
                buildPillButton(context, "取消", bgHex = "#F8FAFC", textHex = "#64748B") {
                    session.dismiss()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
            body.addView(secondRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            outer.addView(body)
            outer
        }
    }

    fun showExistingDownloadPopover(
        context: Context,
        anchorView: View?,
        fileName: String,
        onPlayExisting: () -> Unit,
        onRedownload: () -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 332) { session ->
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = "该清晰度已下载"))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14, context), dp(12, context), dp(14, context), 0)
            }
            body.addView(TextView(context).apply {
                text = "本地已存在：\n$fileName\n\n是否直接打开播放，还是重新下载覆盖？"
                setTextColor(Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.4f)
            })

            body.addView(
                buildPillButton(context, "直接播放", bgHex = "#18B368", textHex = "#FFFFFF") {
                    session.dismiss()
                    onPlayExisting()
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14, context) }
            )
            val secondRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8, context), 0, 0)
            }
            secondRow.addView(
                buildPillButton(context, "重新下载", bgHex = "#EEF2F6", textHex = "#334155") {
                    session.dismiss()
                    onRedownload()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8, context) }
            )
            secondRow.addView(
                buildPillButton(context, "取消", bgHex = "#F8FAFC", textHex = "#64748B") {
                    session.dismiss()
                },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            )
            body.addView(secondRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            outer.addView(body)
            outer
        }
    }

    fun showRenamePopover(
        context: Context,
        anchorView: View?,
        title: String,
        initialValue: String,
        onSaved: (String) -> Unit
    ) {
        openPopoverSession(context, anchorView, initialWidthDp = 336, initialHasTextInput = true) { session ->
            buildSingleInputView(
                session = session,
                title = title,
                initialValue = initialValue,
                hintText = "输入新名称",
                confirmLabel = "确定"
            ) { newVal ->
                onSaved(newVal)
                session.dismiss()
            }
        }
    }

    fun showVideoLibraryScopePopover(
        context: Context,
        anchorView: View,
        currentModeProvider: () -> String,
        selectedFolderProvider: () -> String,
        allBucketsProvider: () -> List<VideoFolderBucket>,
        hiddenFoldersProvider: () -> Set<String>,
        onSelectDownloaded: () -> Unit,
        onSelectAllEnabled: () -> Unit,
        onSelectSingleFolder: (VideoFolderBucket) -> Unit,
        onSaveHiddenFolders: (Set<String>) -> Unit
    ) {
        val dm = context.resources.displayMetrics
        openPopoverSession(context, anchorView, initialWidthDp = 344) { session ->
            val mode = currentModeProvider()
            val selectedCanon = selectedFolderProvider()
            val allBuckets = allBucketsProvider()
            val hiddenSet = hiddenFoldersProvider()
            val enabledBuckets = allBuckets.filter { it.canonicalPath !in hiddenSet }

            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(10, context))
            }
            outer.addView(buildPopoverHeader(context, session, title = "视频显示范围"))
            outer.addView(View(context).apply {
                setBackgroundColor(Color.parseColor("#F1F4F8"))
            }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                bottomMargin = dp(8, context)
            })

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12, context), 0, dp(12, context), 0)
            }

            fun scopeMainOption(
                icon: SheetIconKind,
                iconTint: String,
                iconBg: String,
                title: String,
                subtitle: String,
                selected: Boolean,
                onClick: () -> Unit
            ): LinearLayout {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(11, context), dp(10, context), dp(11, context), dp(10, context))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (selected) "#F2FBF6" else "#F8FAFC"))
                        cornerRadius = dp(13, context).toFloat()
                        setStroke(
                            dp(if (selected) 2 else 1, context),
                            Color.parseColor(if (selected) "#18B368" else "#EEF2F6")
                        )
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onClick() }
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = dp(3, context)
                        bottomMargin = dp(3, context)
                    }
                }
                card.addView(buildIconBadge(context, icon, iconTint, iconBg, sizeDp = 34))
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10, context), 0, dp(6, context), 0)
                }
                textCol.addView(TextView(context).apply {
                    text = title
                    setTextColor(Color.parseColor(if (selected) "#138A4E" else "#1A1D1F"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                })
                textCol.addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#7A828C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                    setPadding(0, dp(1, context), 0, 0)
                })
                card.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (selected) {
                    card.addView(
                        ImageView(context).apply {
                            scaleType = ImageView.ScaleType.CENTER
                            setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                        },
                        LinearLayout.LayoutParams(dp(20, context), dp(20, context))
                    )
                }
                return card
            }

            body.addView(
                scopeMainOption(
                    icon = SheetIconKind.STREAM_MUX,
                    iconTint = "#18B368",
                    iconBg = "#E6F8EE",
                    title = "FastVideo 下载",
                    subtitle = "仅显示本应用默认下载目录中的视频",
                    selected = (mode == "downloaded")
                ) {
                    onSelectDownloaded()
                    session.dismiss()
                }
            )

            val allSubText = if (allBuckets.isEmpty()) {
                "扫描并汇总设备与外接存储中的视频"
            } else {
                "汇总已启用目录（已启用 ${enabledBuckets.size}/${allBuckets.size} 个目录）"
            }
            body.addView(
                scopeMainOption(
                    icon = SheetIconKind.FOLDER,
                    iconTint = "#2563EB",
                    iconBg = "#DBEAFE",
                    title = "所有视频",
                    subtitle = allSubText,
                    selected = (mode == "all_enabled")
                ) {
                    onSelectAllEnabled()
                    session.dismiss()
                }
            )

            // Folder quick-jump & multi-select hide section
            val folderHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2, context), dp(10, context), dp(2, context), dp(6, context))
            }
            folderHeaderRow.addView(TextView(context).apply {
                text = "按文件夹查看 (${enabledBuckets.size})"
                setTextColor(Color.parseColor("#6F767E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            val btnManageFolders = TextView(context).apply {
                text = "管理/隐藏目录 (${allBuckets.size}) ›"
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9, context), dp(4, context), dp(9, context), dp(4, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E8F8F0"))
                    cornerRadius = dp(11, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (allBuckets.isEmpty()) {
                        Toast.makeText(context, "暂未扫描到本地视频文件夹", Toast.LENGTH_SHORT).show()
                    } else {
                        session.push(356) { sub ->
                            buildManageVideoFoldersView(
                                session = sub,
                                allBuckets = allBuckets,
                                initialHidden = hiddenFoldersProvider(),
                                onApply = { updatedHidden ->
                                    onSaveHiddenFolders(updatedHidden)
                                    sub.dismiss()
                                }
                            )
                        }
                    }
                }
            }
            folderHeaderRow.addView(btnManageFolders)
            body.addView(folderHeaderRow)

            val maxListH = (dm.heightPixels * 0.34f).toInt().coerceAtLeast(dp(140, context))
            val folderScroll = CappedScrollView(context, maxListH)
            val folderCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            if (enabledBuckets.isEmpty()) {
                folderCol.addView(TextView(context).apply {
                    text = if (allBuckets.isEmpty()) {
                        "设备中暂无视频文件夹"
                    } else {
                        "全部目录均已隐藏，点击右上角「管理/隐藏目录」勾选恢复"
                    }
                    setTextColor(Color.parseColor("#8A9099"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12, context), dp(16, context), dp(12, context), dp(14, context))
                })
            } else {
                enabledBuckets.forEach { bucket ->
                    val isSelFolder = (mode == "single_folder" && selectedCanon == bucket.canonicalPath)
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(11, context), dp(8, context), dp(10, context), dp(8, context))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor(if (isSelFolder) "#F2FBF6" else "#F8FAFC"))
                            cornerRadius = dp(11, context).toFloat()
                            setStroke(
                                dp(if (isSelFolder) 2 else 1, context),
                                Color.parseColor(if (isSelFolder) "#18B368" else "#EEF2F6")
                            )
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            onSelectSingleFolder(bucket)
                            session.dismiss()
                        }
                        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = dp(2, context)
                            bottomMargin = dp(2, context)
                        }
                    }

                    val textCol = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, 0, dp(8, context), 0)
                    }
                    textCol.addView(TextView(context).apply {
                        text = bucket.folderName
                        setTextColor(Color.parseColor(if (isSelFolder) "#138A4E" else "#1A1D1F"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    textCol.addView(TextView(context).apply {
                        text = bucket.displayPath
                        setTextColor(Color.parseColor("#7A828C"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.6f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    })
                    row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                    row.addView(TextView(context).apply {
                        text = "${bucket.videos.size} 部"
                        setTextColor(Color.parseColor("#18B368"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        setPadding(0, 0, if (isSelFolder) dp(6, context) else 0, 0)
                    })

                    if (isSelFolder) {
                        row.addView(
                            ImageView(context).apply {
                                scaleType = ImageView.ScaleType.CENTER
                                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.parseColor("#18B368")))
                            },
                            LinearLayout.LayoutParams(dp(18, context), dp(18, context))
                        )
                    }
                    folderCol.addView(row)
                }
            }

            folderScroll.addView(folderCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            body.addView(folderScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            outer.addView(body)
            outer
        }
    }

    private fun buildManageVideoFoldersView(
        session: PopoverSession,
        allBuckets: List<VideoFolderBucket>,
        initialHidden: Set<String>,
        onApply: (Set<String>) -> Unit
    ): View {
        val context = session.context
        val dm = context.resources.displayMetrics
        val workingHidden = LinkedHashSet<String>(initialHidden)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }

        val headerView = buildPopoverHeader(
            context = context,
            session = session,
            title = "显示/隐藏文件夹",
            badgeText = "${allBuckets.size - workingHidden.size}/${allBuckets.size}"
        )
        outer.addView(headerView)
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        // Batch action bar: hint + 全选 / 全不选
        val batchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14, context), dp(8, context), dp(12, context), dp(6, context))
        }
        val tvBatchSummary = TextView(context).apply {
            text = "已勾选 ${allBuckets.size - workingHidden.size} 个，隐藏 ${workingHidden.size} 个"
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        batchRow.addView(tvBatchSummary, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val rowUpdaters = ArrayList<() -> Unit>(allBuckets.size)
        fun refreshAllStates() {
            val enabledCnt = allBuckets.count { it.canonicalPath !in workingHidden }
            val hiddenCnt = allBuckets.size - enabledCnt
            (headerView.getChildAt(2) as? TextView)?.text = "$enabledCnt/${allBuckets.size}"
            tvBatchSummary.text = "已勾选 $enabledCnt 个，隐藏 $hiddenCnt 个"
            rowUpdaters.forEach { it.invoke() }
        }

        fun miniBatchBtn(label: String, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#475569"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9, context), dp(4, context), dp(9, context), dp(4, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EEF2F6"))
                    cornerRadius = dp(9, context).toFloat()
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }

        batchRow.addView(miniBatchBtn("全选") {
            workingHidden.clear()
            refreshAllStates()
        })
        batchRow.addView(miniBatchBtn("全隐藏") {
            allBuckets.forEach { workingHidden.add(it.canonicalPath) }
            refreshAllStates()
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(6, context)
        })
        outer.addView(batchRow)

        val maxScrollH = (dm.heightPixels * 0.46f).toInt().coerceAtLeast(dp(180, context))
        val listScroll = CappedScrollView(context, maxScrollH)
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12, context), dp(2, context), dp(12, context), dp(4, context))
        }

        allBuckets.forEach { bucket ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11, context), dp(9, context), dp(11, context), dp(9, context))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = dp(3, context)
                    bottomMargin = dp(3, context)
                }
            }

            val checkBox = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22, context), dp(22, context))
            }
            val checkMarkIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, SheetIconKind.CHECK_MARK, Color.WHITE))
            }
            checkBox.addView(checkMarkIv, FrameLayout.LayoutParams(dp(16, context), dp(16, context), Gravity.CENTER))

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10, context), 0, dp(6, context), 0)
            }
            val tvFolder = TextView(context).apply {
                text = bucket.folderName
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSub = TextView(context).apply {
                text = "${bucket.displayPath} · ${bucket.videos.size} 部 (${StoragePaths.formatBytes(bucket.totalBytes)})"
                setTextColor(Color.parseColor("#7A828C"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, dp(1, context), 0, 0)
            }
            textCol.addView(tvFolder)
            textCol.addView(tvSub)

            val tvHiddenBadge = TextView(context).apply {
                text = "已隐藏"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6, context), dp(2, context), dp(6, context), dp(2, context))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F1F5F9"))
                    cornerRadius = dp(6, context).toFloat()
                }
            }

            row.addView(checkBox)
            row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(tvHiddenBadge)

            val syncRow: () -> Unit = {
                val enabled = bucket.canonicalPath !in workingHidden
                checkBox.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (enabled) "#18B368" else "#FFFFFF"))
                    cornerRadius = dp(6, context).toFloat()
                    if (!enabled) {
                        setStroke(dp(2, context), Color.parseColor("#CBD5E1"))
                    }
                }
                checkMarkIv.visibility = if (enabled) View.VISIBLE else View.GONE
                tvFolder.setTextColor(Color.parseColor(if (enabled) "#1A1D1F" else "#94A3B8"))
                tvHiddenBadge.visibility = if (enabled) View.GONE else View.VISIBLE
                row.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (enabled) "#F8FAFC" else "#F4F6F8"))
                    cornerRadius = dp(11, context).toFloat()
                    setStroke(dp(1, context), Color.parseColor(if (enabled) "#E6ECF2" else "#EEF2F6"))
                }
            }
            rowUpdaters.add(syncRow)
            syncRow()

            row.setOnClickListener {
                if (!workingHidden.add(bucket.canonicalPath)) {
                    workingHidden.remove(bucket.canonicalPath)
                }
                refreshAllStates()
            }
            listCol.addView(row)
        }

        listScroll.addView(listCol, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        outer.addView(listScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12, context), dp(10, context), dp(12, context), 0)
        }
        val btnCancel = buildPillButton(context, "取消", bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnSave = buildPillButton(context, "保存并查看", bgHex = "#18B368", textHex = "#FFFFFF") {
            onApply(workingHidden.toSet())
        }
        footerRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        footerRow.addView(btnSave, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        outer.addView(footerRow)
        return outer
    }

    private fun buildConfirmView(
        session: PopoverSession,
        title: String,
        message: String,
        confirmLabel: String,
        onConfirm: () -> Unit
    ): View {
        val context = session.context
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12, context))
        }
        outer.addView(buildPopoverHeader(context, session, title = title))
        outer.addView(View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F4F8"))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)))

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16, context), dp(14, context), dp(16, context), 0)
        }
        body.addView(TextView(context).apply {
            text = message
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
        })

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16, context), 0, 0)
        }
        val btnCancel = buildPillButton(context, "取消", bgHex = "#F1F3F6", textHex = "#475569") {
            session.pop()
        }
        val btnDanger = buildPillButton(context, confirmLabel, bgHex = "#EF4444", textHex = "#FFFFFF") {
            onConfirm()
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            rightMargin = dp(8, context)
        })
        btnRow.addView(btnDanger, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(body)
        return outer
    }

    private fun buildPillButton(
        context: Context,
        label: String,
        bgHex: String,
        textHex: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14, context), dp(10, context), dp(14, context), dp(10, context))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(12, context).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    // =========================================================================
    // Shared Building Blocks & Vector Icons
    // =========================================================================

    private class CappedScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        init {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
        }
    }

    fun bookmarkBadgeHex(url: String): String {
        val brandPalette = arrayOf(
            "#18B368", "#3B82F6", "#F97316", "#EC4899",
            "#8B5CF6", "#0EA5E9", "#E11D48", "#14B8A6"
        )
        val lowerUrl = url.lowercase()
        return when {
            lowerUrl.contains("bing") -> "#0284C7"
            lowerUrl.contains("duckduckgo") -> "#EA580C"
            lowerUrl.contains("google") -> "#2563EB"
            lowerUrl.contains("bilibili") -> "#FB7185"
            lowerUrl.contains("youtube") -> "#DC2626"
            lowerUrl.contains("cctv") -> "#E11D48"
            else -> brandPalette[kotlin.math.abs(url.hashCode()) % brandPalette.size]
        }
    }

    private fun sectionHeader(context: Context, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(Color.parseColor("#6F767E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4, context), dp(10, context), dp(4, context), dp(5, context))
        }
    }

    private fun buildCardContainer(context: Context): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14, context).toFloat()
                setStroke(dp(1, context), Color.parseColor("#ECEFF3"))
            }
            clipToOutline = true
        }
    }

    private fun buildDivider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(Color.parseColor("#F1F3F6"))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1, context)).apply {
                leftMargin = dp(54, context)
                rightMargin = dp(12, context)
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
        onTrailingViewCreated: ((TextView) -> Unit)? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12, context), dp(11, context), dp(12, context), dp(11, context))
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
            setPadding(dp(10, context), 0, dp(6, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(2, context), 0, 0)
        })
        row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        if (!trailingValue.isNullOrBlank()) {
            val tvTrailing = TextView(context).apply {
                text = trailingValue
                setTextColor(Color.parseColor("#18B368"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 0, dp(4, context), 0)
            }
            onTrailingViewCreated?.invoke(tvTrailing)
            row.addView(tvTrailing)
        }
        row.addView(TextView(context).apply {
            text = "›"
            setTextColor(Color.parseColor("#9AA2AC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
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
            setPadding(dp(12, context), dp(10, context), dp(10, context), dp(10, context))
        }
        row.addView(buildIconBadge(context, iconKind, iconTint, iconBg))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10, context), 0, dp(8, context), 0)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.parseColor("#1A1D1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#7A828C"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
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

    private fun buildIconBadge(
        context: Context,
        kind: SheetIconKind,
        tintHex: String,
        bgHex: String,
        sizeDp: Int = 34
    ): FrameLayout {
        val tint = Color.parseColor(tintHex)
        return FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10, context).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp, context), dp(sizeDp, context))
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER
                setImageDrawable(createSheetVectorDrawable(context, kind, tint))
            }
            addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun View.applyBorderlessRipple(context: Context) {
        isClickable = true
        isFocusable = true
        val outVal = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outVal, true)) {
            setBackgroundResource(outVal.resourceId)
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
                        val outerR = dpF(7.4f)
                        val innerR = dpF(3.4f)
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
                        val w = dpF(5.4f)
                        val top = cy - dpF(6.8f)
                        val bot = cy + dpF(6.8f)
                        path.moveTo(cx - w, top)
                        path.lineTo(cx + w, top)
                        path.lineTo(cx + w, bot)
                        path.lineTo(cx, bot - dpF(3.5f))
                        path.lineTo(cx - w, bot)
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.SHIELD -> {
                        path.reset()
                        path.moveTo(cx, cy - dpF(7.3f))
                        path.lineTo(cx + dpF(6.2f), cy - dpF(4.6f))
                        path.lineTo(cx + dpF(6.2f), cy + dpF(0.6f))
                        path.quadTo(cx + dpF(5.8f), cy + dpF(5.3f), cx, cy + dpF(7.6f))
                        path.quadTo(cx - dpF(5.8f), cy + dpF(5.3f), cx - dpF(6.2f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(6.2f), cy - dpF(4.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(2.5f), cy + dpF(0.2f))
                        path.lineTo(cx - dpF(0.6f), cy + dpF(2.2f))
                        path.lineTo(cx + dpF(2.9f), cy - dpF(1.7f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BROOM -> {
                        rect.set(cx - dpF(5.4f), cy - dpF(4.2f), cx + dpF(5.4f), cy + dpF(7.0f))
                        canvas.drawRoundRect(rect, dpF(1.6f), dpF(1.6f), stroke)
                        canvas.drawLine(cx - dpF(6.8f), cy - dpF(4.2f), cx + dpF(6.8f), cy - dpF(4.2f), stroke)
                        canvas.drawLine(cx - dpF(2.3f), cy - dpF(6.6f), cx + dpF(2.3f), cy - dpF(6.6f), stroke)
                        canvas.drawLine(cx - dpF(1.7f), cy - dpF(1.1f), cx - dpF(1.7f), cy + dpF(4.0f), stroke)
                        canvas.drawLine(cx + dpF(1.7f), cy - dpF(1.1f), cx + dpF(1.7f), cy + dpF(4.0f), stroke)
                    }
                    SheetIconKind.SETTINGS -> {
                        canvas.drawCircle(cx, cy, dpF(2.7f), stroke)
                        canvas.drawCircle(cx, cy, dpF(6.0f), stroke)
                        for (deg in 0 until 360 step 45) {
                            val rad = Math.toRadians(deg.toDouble())
                            val x1 = cx + (dpF(5.6f) * Math.cos(rad)).toFloat()
                            val y1 = cy + (dpF(5.6f) * Math.sin(rad)).toFloat()
                            val x2 = cx + (dpF(7.4f) * Math.cos(rad)).toFloat()
                            val y2 = cy + (dpF(7.4f) * Math.sin(rad)).toFloat()
                            canvas.drawLine(x1, y1, x2, y2, stroke)
                        }
                    }
                    SheetIconKind.THREADS, SheetIconKind.SPEED_BOLT -> {
                        path.reset()
                        path.moveTo(cx + dpF(1.2f), cy - dpF(7.4f))
                        path.lineTo(cx - dpF(4.6f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(0.4f), cy + dpF(0.6f))
                        path.lineTo(cx - dpF(1.2f), cy + dpF(7.4f))
                        path.lineTo(cx + dpF(4.6f), cy - dpF(0.6f))
                        path.lineTo(cx - dpF(0.4f), cy - dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.STREAM_MUX -> {
                        rect.set(cx - dpF(6.6f), cy - dpF(5.4f), cx + dpF(6.6f), cy + dpF(5.4f))
                        canvas.drawRoundRect(rect, dpF(2.0f), dpF(2.0f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(1.8f), cy - dpF(2.5f))
                        path.lineTo(cx + dpF(2.7f), cy)
                        path.lineTo(cx - dpF(1.8f), cy + dpF(2.5f))
                        path.close()
                        canvas.drawPath(path, fill)
                    }
                    SheetIconKind.SELF_HEAL -> {
                        rect.set(cx - dpF(6.2f), cy - dpF(6.2f), cx + dpF(6.2f), cy + dpF(6.2f))
                        canvas.drawArc(rect, 35f, 285f, false, stroke)
                        canvas.drawLine(cx, cy - dpF(2.5f), cx, cy + dpF(2.5f), stroke)
                        canvas.drawLine(cx - dpF(2.5f), cy, cx + dpF(2.5f), cy, stroke)
                    }
                    SheetIconKind.CHIP_DECODER -> {
                        rect.set(cx - dpF(4.6f), cy - dpF(4.6f), cx + dpF(4.6f), cy + dpF(4.6f))
                        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), stroke)
                        for (o in floatArrayOf(-2.3f, 2.3f)) {
                            val d = dpF(o)
                            canvas.drawLine(cx + d, cy - dpF(7.0f), cx + d, cy - dpF(4.6f), stroke)
                            canvas.drawLine(cx + d, cy + dpF(4.6f), cx + d, cy + dpF(7.0f), stroke)
                            canvas.drawLine(cx - dpF(7.0f), cy + d, cx - dpF(4.6f), cy + d, stroke)
                            canvas.drawLine(cx + dpF(4.6f), cy + d, cx + dpF(7.0f), cy + d, stroke)
                        }
                    }
                    SheetIconKind.LOOP -> {
                        rect.set(cx - dpF(6.6f), cy - dpF(4.0f), cx + dpF(6.6f), cy + dpF(4.0f))
                        canvas.drawRoundRect(rect, dpF(4.0f), dpF(4.0f), stroke)
                    }
                    SheetIconKind.FILTER -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(1.7f), cy + dpF(0.6f))
                        path.lineTo(cx + dpF(1.7f), cy + dpF(6.0f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(4.5f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(0.6f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.FOLDER -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(5.0f))
                        path.lineTo(cx - dpF(1.6f), cy - dpF(5.0f))
                        path.lineTo(cx + dpF(0.2f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(3.0f))
                        path.lineTo(cx + dpF(6.6f), cy + dpF(5.4f))
                        path.lineTo(cx - dpF(6.6f), cy + dpF(5.4f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.PIN_TOP -> {
                        canvas.drawLine(cx - dpF(5.0f), cy - dpF(6.0f), cx + dpF(5.0f), cy - dpF(6.0f), stroke)
                        canvas.drawLine(cx, cy + dpF(6.2f), cx, cy - dpF(3.0f), stroke)
                        path.reset()
                        path.moveTo(cx - dpF(3.8f), cy + dpF(0.8f))
                        path.lineTo(cx, cy - dpF(3.2f))
                        path.lineTo(cx + dpF(3.8f), cy + dpF(0.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.EDIT_PEN -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy + dpF(5.4f))
                        path.lineTo(cx - dpF(4.4f), cy + dpF(1.7f))
                        path.lineTo(cx + dpF(2.7f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(5.4f), cy - dpF(2.7f))
                        path.lineTo(cx - dpF(1.7f), cy + dpF(4.4f))
                        path.close()
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.DELETE_TRASH -> {
                        canvas.drawLine(cx - dpF(5.8f), cy - dpF(4.2f), cx + dpF(5.8f), cy - dpF(4.2f), stroke)
                        canvas.drawLine(cx - dpF(2.1f), cy - dpF(6.2f), cx + dpF(2.1f), cy - dpF(6.2f), stroke)
                        rect.set(cx - dpF(4.4f), cy - dpF(4.2f), cx + dpF(4.4f), cy + dpF(6.0f))
                        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), stroke)
                        canvas.drawLine(cx - dpF(1.5f), cy - dpF(1.5f), cx - dpF(1.5f), cy + dpF(3.5f), stroke)
                        canvas.drawLine(cx + dpF(1.5f), cy - dpF(1.5f), cx + dpF(1.5f), cy + dpF(3.5f), stroke)
                    }
                    SheetIconKind.DRAG_HANDLE -> {
                        for (dy in floatArrayOf(-4.0f, 0f, 4.0f)) {
                            canvas.drawLine(cx - dpF(5.5f), cy + dpF(dy), cx + dpF(5.5f), cy + dpF(dy), stroke)
                        }
                    }
                    SheetIconKind.PLAY_TRIANGLE -> {
                        path.reset()
                        path.moveTo(cx - dpF(3.8f), cy - dpF(5.4f))
                        path.lineTo(cx + dpF(5.2f), cy)
                        path.lineTo(cx - dpF(3.8f), cy + dpF(5.4f))
                        path.close()
                        canvas.drawPath(path, fill)
                    }
                    SheetIconKind.HOME_TAB -> {
                        path.reset()
                        path.moveTo(cx - dpF(6.6f), cy - dpF(0.6f))
                        path.lineTo(cx, cy - dpF(6.4f))
                        path.lineTo(cx + dpF(6.6f), cy - dpF(0.6f))
                        canvas.drawPath(path, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(4.6f), cy - dpF(1.1f))
                        path.lineTo(cx - dpF(4.6f), cy + dpF(6.0f))
                        path.lineTo(cx + dpF(4.6f), cy + dpF(6.0f))
                        path.lineTo(cx + dpF(4.6f), cy - dpF(1.1f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.PLUS -> {
                        val r = dpF(5.6f)
                        canvas.drawLine(cx - r, cy, cx + r, cy, stroke)
                        canvas.drawLine(cx, cy - r, cx, cy + r, stroke)
                    }
                    SheetIconKind.CLOSE_X -> {
                        val r = dpF(4.4f)
                        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, stroke)
                        canvas.drawLine(cx + r, cy - r, cx - r, cy + r, stroke)
                    }
                    SheetIconKind.BACK_CHEVRON -> {
                        path.reset()
                        path.moveTo(cx + dpF(2.6f), cy - dpF(5.8f))
                        path.lineTo(cx - dpF(3.2f), cy)
                        path.lineTo(cx + dpF(2.6f), cy + dpF(5.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.FORWARD_CHEVRON -> {
                        path.reset()
                        path.moveTo(cx - dpF(2.6f), cy - dpF(5.8f))
                        path.lineTo(cx + dpF(3.2f), cy)
                        path.lineTo(cx - dpF(2.6f), cy + dpF(5.8f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.BACK_ARROW -> {
                        canvas.drawLine(cx - dpF(6.2f), cy, cx + dpF(6.6f), cy, stroke)
                        path.reset()
                        path.moveTo(cx - dpF(1.0f), cy - dpF(5.4f))
                        path.lineTo(cx - dpF(6.4f), cy)
                        path.lineTo(cx - dpF(1.0f), cy + dpF(5.4f))
                        canvas.drawPath(path, stroke)
                    }
                    SheetIconKind.CHECK_MARK -> {
                        path.reset()
                        path.moveTo(cx - dpF(5.4f), cy + dpF(0.4f))
                        path.lineTo(cx - dpF(1.4f), cy + dpF(4.4f))
                        path.lineTo(cx + dpF(5.8f), cy - dpF(3.8f))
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

    private fun dp(v: Int, context: Context): Int = (v * context.resources.displayMetrics.density).toInt()
}
