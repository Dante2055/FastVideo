package com.jinbit.fastvideo

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.jinbit.fastvideo.download.DownloadRepository
import com.jinbit.fastvideo.ui.tr

class FastVideoApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        DownloadRepository.init(this)
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_DOWNLOAD,
                tr("高速视频下载", "Video Downloads"),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = tr("显示视频多线程下载进度与网速", "Shows multi-thread video download progress and speed")
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_DOWNLOAD = "fastvideo_download"
        lateinit var instance: FastVideoApp
            private set
    }
}
