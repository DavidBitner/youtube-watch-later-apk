package com.davidbitner.watchlater.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.davidbitner.watchlater.Notifications
import com.davidbitner.watchlater.data.Repo
import com.davidbitner.watchlater.data.Video
import com.davidbitner.watchlater.youtube.YouTubeApi
import com.davidbitner.watchlater.ytdlp.YtDlp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    @Volatile
    private var currentId: String? = null

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val cancelHook = this.coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) currentId?.let { YtDlp.cancel(it) }
        }
        try {
            runSync()
        } catch (e: CancellationException) {
            Repo.setSync(false, "Stopped")
            throw e
        } catch (e: Exception) {
            val full = e.message?.trim().orEmpty().ifBlank { e.toString() }
            val last = full.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: "unknown error"
            Repo.setSync(false, "Sync failed: ${last.take(140)}", full)
            Result.success()
        } finally {
            cancelHook?.dispose()
            Repo.setDownloading(null, 0f)
            Repo.refreshFiles()
        }
    }

    private suspend fun runSync(): Result {
        val ctx = applicationContext
        if (Repo.settings.value.playlistUrl.isBlank()) return Result.success()
        Repo.recheckStorage()
        if (Repo.isMoving()) return Result.success()
        if (Repo.storageMissing()) {
            Repo.setSync(false, "SD card not found")
            return Result.success()
        }
        Repo.setSync(true, "Checking playlist…")
        showForeground("Checking playlist…", -1)

        YtDlp.ensureInit(ctx)
        YtDlp.updateIfStale(ctx)

        val settings = Repo.settings.value
        val (title, list) = fetchList(ctx, settings.playlistUrl)
        Repo.applyPlaylist(title, list)
        cacheThumbnails(list)

        val queue = Repo.downloadQueue()
        val capBytes = settings.capGb * 1_073_741_824L
        var done = 0
        var failed = 0
        var stoppedReason: String? = null
        var streak = 0
        var retriedUpdate = false
        var lastError = ""

        for ((index, video) in queue.withIndex()) {
            if (isStopped) break
            if (capBytes > 0 && Repo.usedBytes() >= capBytes) {
                stoppedReason = "Storage limit reached"
                break
            }
            if (Repo.videosDir.usableSpace < 1_500_000_000L) {
                stoppedReason = "Device storage almost full"
                break
            }

            val label = "Downloading ${index + 1} of ${queue.size}"
            Repo.setSync(true, label)
            Repo.setDownloading(video.id, 0f)
            currentId = video.id
            var lastPercent = -1
            try {
                YtDlp.download(video, Repo.videosDir, settings.maxHeight) { p ->
                    val percent = (p * 100).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        Repo.setDownloading(video.id, p)
                        updateNotification("$label · ${video.title}", percent)
                    }
                }
                done++
                streak = 0
            } catch (e: Exception) {
                if (isStopped) break
                failed++
                streak++
                lastError = "${video.title}\n${e.message?.trim().orEmpty().ifBlank { e.toString() }}".takeLast(2000)
                if (streak == 2 && !retriedUpdate) {
                    retriedUpdate = true
                    try {
                        YtDlp.update(ctx)
                    } catch (_: Exception) {
                    }
                }
                if (streak >= 4) {
                    stoppedReason = "Several downloads failed in a row. YouTube may be limiting this device, try again later"
                    break
                }
            } finally {
                currentId = null
                Repo.setDownloading(null, 0f)
                Repo.refreshFiles()
            }
        }

        val message = when {
            isStopped -> "Stopped"
            stoppedReason != null -> "$stoppedReason · $done downloaded"
            failed > 0 -> "Done · $done downloaded, $failed failed"
            done > 0 -> "Up to date · $done new"
            else -> "Up to date"
        }
        Repo.setSync(false, message, if (failed > 0) lastError else "")
        return Result.success()
    }

    private fun cacheThumbnails(list: List<Video>) {
        val missing = list.filter { !Repo.hasThumbnail(it.id) }
        if (missing.isEmpty()) return
        var saved = false
        for (video in missing) {
            if (isStopped) break
            if (downloadThumbnail(video.id)) saved = true
        }
        if (saved) Repo.refreshFiles()
    }

    private fun downloadThumbnail(videoId: String): Boolean {
        val target = Repo.thumbnailFile(videoId)
        val tmp = File(target.parentFile, "$videoId.jpg.tmp")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://i.ytimg.com/vi/$videoId/mqdefault.jpg").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            if (conn.responseCode !in 200..299) return false
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (tmp.length() > 0L && (target.delete() || !target.exists()) && tmp.renameTo(target)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun fetchList(ctx: Context, url: String): Pair<String, List<Video>> {
        val playlistId = YouTubeApi.playlistId(url)
        if (playlistId != null && !inputData.getBoolean(KEY_FALLBACK, false)) {
            var token = YouTubeApi.silentToken(ctx)
            if (token != null) {
                try {
                    return YouTubeApi.fetchPlaylist(token, playlistId)
                } catch (e: YouTubeApi.ApiException) {
                    if (e.code != 401) throw e
                }
                token = YouTubeApi.silentToken(ctx)
                if (token != null) return YouTubeApi.fetchPlaylist(token, playlistId)
            }
        }
        Repo.setSync(true, "Reading the playlist with yt-dlp…")
        return YtDlp.fetchPlaylist(url)
    }

    private suspend fun showForeground(text: String, percent: Int) {
        val notification = buildNotification(text, percent)
        try {
            setForeground(foregroundInfo(notification))
        } catch (_: Exception) {
            updateNotification(text, percent)
        }
    }

    private fun updateNotification(text: String, percent: Int) {
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(NOTIFICATION_ID, buildNotification(text, percent))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(text: String, percent: Int) =
        NotificationCompat.Builder(applicationContext, Notifications.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Syncing Watch Later")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .build()

    private fun foregroundInfo(notification: android.app.Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }

    companion object {
        const val KEY_FALLBACK = "fallback"
        private const val NOTIFICATION_ID = 4101
    }
}
