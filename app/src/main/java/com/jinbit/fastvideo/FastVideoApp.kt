package com.jinbit.fastvideo

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.jinbit.fastvideo.download.DownloadRepository

class FastVideoApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        DownloadRepository.init(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_DOWNLOAD,
                "高速视频下载",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "显示视频多线程下载进度与网速"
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
