package com.jinbit.fastvideo.ui

import android.content.res.Resources
import com.jinbit.fastvideo.download.DownloadRepository

object I18n {
    const val LANG_SYSTEM = "system"
    const val LANG_ZH = "zh"
    const val LANG_EN = "en"

    fun isEnglish(): Boolean {
        return when (DownloadRepository.getAppLanguage()) {
            LANG_EN -> true
            LANG_ZH -> false
            else -> {
                val locale = try {
                    Resources.getSystem().configuration.locales[0]
                } catch (_: Exception) {
                    java.util.Locale.getDefault()
                }
                !locale.language.lowercase().startsWith("zh")
            }
        }
    }
}

@Suppress("NOTHING_TO_INLINE")
inline fun tr(zh: String, en: String): String = if (I18n.isEnglish()) en else zh
