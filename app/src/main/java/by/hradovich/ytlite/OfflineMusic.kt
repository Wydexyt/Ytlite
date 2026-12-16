package by.hradovich.ytlite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

internal object OfflineMusic {
    val owner get() = Auth.active?.id.orEmpty()
    fun store(account: String = owner) = OfflineStore(File(App.instance.filesDir,
        "offline/" + UUID.nameUUIDFromBytes(account.toByteArray())))

    private val caches = java.util.concurrent.ConcurrentHashMap<String, MusicAudioCache>()
    private val settings get() = App.instance.getSharedPreferences("music_cache", Context.MODE_PRIVATE)
    fun cache(account: String = owner) = caches.getOrPut(account) {
        MusicAudioCache(File(App.instance.cacheDir, "music_audio/" + UUID.nameUUIDFromBytes(account.toByteArray())),
            settings.getLong(account, 1024L * 1024 * 1024))
    }

    fun local(id: String, account: String = owner, touch: Boolean = false) =
        store(account).audio(id) ?: cache(account).audio(id, touch)

    fun configureCache(account: String, bytes: Long, clear: Boolean = false) {
        if (owner != account) return
        val cache = cache(account)
        Net.io.execute {
            cache.configure(bytes, clear)
            settings.edit().putLong(account, bytes).apply()
            main.post { changed() }
        }
    }

    private val listeners = mutableSetOf<() -> Unit>()
    val worker = Executors.newSingleThreadExecutor()
    val main = Handler(Looper.getMainLooper())
    private val jobs = linkedMapOf<String, Job>()
    val busy get() = jobs.isNotEmpty()
    var progress: String = ""
        private set
    private var lastResult: Pair<String, String>? = null
    val summary get() = lastResult?.takeIf { it.first == owner }?.second

    class Job(val owner: String, val title: String, val load: (() -> Boolean) -> OfflineSet) {
        @Volatile var cancelled = false
        val route = MusicProxy.route
        val fallback = MusicFallback.current
        fun active() = !cancelled && owner == OfflineMusic.owner && route === MusicProxy.route &&
            fallback === MusicFallback.current
    }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    fun changed() = listeners.toList().forEach { it() }

    fun enqueue(act: MainActivity, set: OfflineSet) = enqueue(act, set.key, set.title) { set }

    fun enqueue(act: MainActivity, key: String, title: String, load: (() -> Boolean) -> OfflineSet) {
        if (key in jobs) {
            Toast.makeText(act, R.string.offline_pending, Toast.LENGTH_SHORT).show()
            return
        }
        jobs[key] = Job(owner, title, load)
        lastResult = null
        try {
            act.startForegroundService(Intent(act, MusicDownloadService::class.java).putExtra("key", key))
            if (progress.isBlank()) progress = act.getString(R.string.offline_preparing, title)
            changed()
            Toast.makeText(act, R.string.offline_pending, Toast.LENGTH_SHORT).show()
        } catch (_: RuntimeException) {
            jobs.remove(key)
            Toast.makeText(act, R.string.offline_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun job(key: String) = jobs[key]
    fun update(job: Job, text: String) {
        if (!job.active()) return
        progress = text
        changed()
    }

    fun finish(key: String, job: Job, result: String) {
        if (jobs[key] !== job) return
        jobs.remove(key)
        if (job.active()) lastResult = job.owner to result
        if (!busy) progress = ""
        changed()
    }

    fun cancel() {
        jobs.values.forEach { it.cancelled = true }
        jobs.clear()
        progress = ""
        changed()
    }

    fun remove(act: MainActivity, key: String) {
        if (busy) {
            Toast.makeText(act, R.string.offline_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val store = store()
        lastResult = null
        worker.execute {
            val result = runCatching { store.remove(key) }
            main.post {
                if (result.isFailure) Toast.makeText(act, R.string.try_again, Toast.LENGTH_SHORT).show()
                changed()
            }
        }
    }
}

/** Загрузки запускаются пользователем. После остановки видны готовые треки и недостающие позиции. */
@androidx.annotation.OptIn(UnstableApi::class)
class MusicDownloadService : Service() {
    override fun onBind(intent: Intent?) = null
    private val channel = "offline_music"
    private val notificationId = 83
    private var stopped = false

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, Lang.str(R.string.offline_title), NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(text: String, done: Int = 0, total: Int = 0): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val cancel = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction("cancel"), flags)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java)
            .putExtra("offline_downloads", true), flags)
        return Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_download)
            .setContentTitle(Lang.str(R.string.offline_title)).setContentText(text)
            .setOnlyAlertOnce(true).setOngoing(true).setProgress(total, done, total == 0)
            .setContentIntent(open).addAction(Notification.Action.Builder(null, Lang.str(R.string.offline_stop), cancel).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            stopDownloads()
            return START_NOT_STICKY
        }
        val key = intent?.getStringExtra("key").orEmpty()
        val job = OfflineMusic.job(key)
        if (job == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(notificationId, notification(OfflineMusic.progress))
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.offline_failed, Toast.LENGTH_LONG).show()
            stopDownloads()
            return START_NOT_STICKY
        }
        OfflineMusic.worker.execute {
            val result = runCatching { download(job) }.getOrElse {
                if (job.active()) ErrorLog.log("Подготовка загрузки", IOException(MusicDownload.describe(it)))
                Lang.str(R.string.offline_failed)
            }
            OfflineMusic.main.post {
                if (stopped) return@post
                if (job.active()) {
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show()
                }
                OfflineMusic.finish(key, job, result)
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun download(job: OfflineMusic.Job): String {
        if (!job.active()) throw IOException()
        val store = OfflineMusic.store(job.owner)
        val set = job.load(job::active)
        if (!job.active() || set.rows.isEmpty()) throw IOException()
        store.save(set)
        store.clean()
        val unique = set.rows.distinctBy { it.id }
        val cache = OfflineMusic.cache(job.owner)
        // Сначала закрепляем все готовые записи. Доступность сети и порядок плейлиста не влияют на них.
        for (song in unique) {
            if (!job.active()) break
            cache.pin(song.id, store)
        }
        fun progress(label: String, index: Int) {
            OfflineMusic.main.post {
                if (stopped || !job.active()) return@post
                OfflineMusic.update(job, label)
                getSystemService(NotificationManager::class.java).notify(notificationId, notification(label, index, unique.size))
            }
        }
        var reason = ""
        var waits = 0
        songs@ for ((index, song) in unique.withIndex()) {
            if (!job.active()) break
            if (store.audio(song.id) != null) continue
            val label = Lang.str(R.string.offline_progress, index + 1, unique.size, song.title)
            while (job.active()) {
                if (cache.pin(song.id, store)) continue@songs
                if (!Net.online()) {
                    reason = Lang.str(R.string.no_connection)
                    break@songs
                }
                progress(label, index)
                try {
                    MusicDownload.save(store, song, job::active)
                    continue@songs
                } catch (e: Exception) {
                    if (!job.active()) break@songs
                    val delay = job.fallback.retryIn()
                    val unavailable = MusicFallback.eligible(e) || e is MusicVerificationRequired
                    if (unavailable && delay > 0) {
                        if (delay <= 31_000 && waits < 2) {
                            waits++
                            progress(Lang.str(R.string.offline_wait, (delay + 999) / 1000), index)
                            val until = android.os.SystemClock.elapsedRealtime() + delay + 100
                            while (job.active() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(250)
                            continue
                        }
                        reason = Lang.str(R.string.offline_pause, (delay + 999) / 1000)
                    } else reason = Lang.str(when {
                        e.message == "Storage full" -> R.string.offline_space
                        !Net.online() -> R.string.no_connection
                        e is MusicVerificationRequired -> R.string.open_youtube_login_required
                        e is MusicDownload.DownloadIssue && e.message?.startsWith("check") == true -> R.string.offline_check
                        else -> R.string.offline_source
                    })
                    ErrorLog.log("Загрузка ${song.id}", IOException("${MusicDownload.describe(e)} retryMs=$delay"))
                    if ((unavailable && delay > 0) || e.message == "Storage full" || !Net.online()) break@songs
                    continue@songs
                }
            }
        }
        val count = set.rows.count { store.audio(it.id) != null }
        val summary = Lang.str(R.string.offline_result, set.title, count, set.total)
        return if (reason.isBlank() || count == set.total) summary else "$summary\n$reason"
    }

    private fun stopDownloads() {
        stopped = true
        OfflineMusic.cancel()
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) = stopDownloads()
    override fun onDestroy() {
        stopped = true
        super.onDestroy()
    }
}
