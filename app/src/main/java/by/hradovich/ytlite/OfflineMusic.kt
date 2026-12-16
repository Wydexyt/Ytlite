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

    private val listeners = mutableSetOf<() -> Unit>()
    val worker = Executors.newSingleThreadExecutor()
    val main = Handler(Looper.getMainLooper())
    private val jobs = linkedMapOf<String, Job>()
    val busy get() = jobs.isNotEmpty()
    var progress: String = ""
        private set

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

    fun finish(key: String, job: Job) {
        if (jobs[key] !== job) return
        jobs.remove(key)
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
            val result = runCatching { download(job) }
            OfflineMusic.main.post {
                if (stopped) return@post
                if (job.active()) {
                    val text = result.getOrElse { Lang.str(R.string.offline_failed) }
                    Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                }
                OfflineMusic.finish(key, job)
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
        for ((index, song) in unique.withIndex()) {
            if (!job.active()) break
            if (store.audio(song.id) != null) continue
            if (!Net.online()) break
            val label = Lang.str(R.string.offline_progress, index + 1, unique.size, song.title)
            OfflineMusic.main.post {
                if (stopped || !job.active()) return@post
                OfflineMusic.update(job, label)
                getSystemService(NotificationManager::class.java).notify(notificationId, notification(label, index, unique.size))
            }
            try {
                MusicDownload.save(store, song, job::active)
            } catch (e: Exception) {
                if (!job.active()) break
                // Исключения сетевой библиотеки могут содержать подписанные URL.
                ErrorLog.log("Загрузка ${song.id}", IOException(e.javaClass.simpleName))
                if (e.message == "Storage full" || !Net.online()) break
            }
        }
        val count = set.rows.count { store.audio(it.id) != null }
        return Lang.str(R.string.offline_result, set.title, count, set.total)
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
