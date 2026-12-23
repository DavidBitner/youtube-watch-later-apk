package com.davidbitner.watchlater

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import com.davidbitner.watchlater.data.Repo
import com.davidbitner.watchlater.sync.SyncScheduler
import com.davidbitner.watchlater.ytdlp.YtDlp
import kotlin.concurrent.thread

object Notifications {
    const val CHANNEL_ID = "sync"

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val channel = NotificationChannel(CHANNEL_ID, "Sync", NotificationManager.IMPORTANCE_LOW)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}

class WatchLaterApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        Repo.init(this)
        Notifications.createChannel(this)
        SyncScheduler.cancelPeriodic(this)
        thread(name = "ytdlp-init") {
            try {
                YtDlp.ensureInit(this)
            } catch (_: Exception) {
            }
        }
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
}
