package by.hradovich.ytlite

import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.DynamicsProcessing
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.LibraryResult
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import by.hradovich.ytlite.MusicTransport.musicFactory
import by.hradovich.ytlite.MusicTransport.audioSize
import by.hradovich.ytlite.MusicTransport.streamFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.random.Random

/** Выбор пользователя имеет приоритет над ответами старых запросов и концом предыдущего трека. Главный поток. */
internal class PlaybackRequests {
    @Volatile var token = 0L
        private set
    var pending = false
        private set

    fun begin(): Long {
        pending = true
        return ++token
    }

    fun isPending(request: Long) = pending && request == token

    fun finish(request: Long): Boolean {
        if (!isPending(request)) return false
        pending = false
        return true
    }

    fun cancel() {
        token++
        pending = false
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(Lang.wrap(base))

    private lateinit var player: ExoPlayer
    private lateinit var session: MediaLibrarySession
    @Volatile private lateinit var car: CarLibrary
    private val resolved = ConcurrentHashMap<Pair<String, Boolean>, Resolved>()
    private fun source(item: MediaItem?): Resolved? = item?.let {
        it.localConfiguration?.tag as? Resolved ?: resolved[it.mediaId to isMusic(it)]
    }
    private val main = Handler(Looper.getMainLooper())
    private val liveDataSource = DefaultHttpDataSource.Factory().setUserAgent(Net.UA)
    private val liveDashParser = object : DashManifestParser() {
        override fun parse(uri: Uri, inputStream: InputStream): DashManifest {
            val mpd = super.parse(uri, inputStream)
            if (!mpd.dynamic || mpd.availabilityStartTimeMs == 0L) return mpd
            // У прямых эфиров YouTube периоды DASH отсчитываются от Unix epoch.
            return DashManifest(
                0L, mpd.durationMs, mpd.minBufferTimeMs, mpd.dynamic, mpd.minUpdatePeriodMs,
                mpd.timeShiftBufferDepthMs, mpd.suggestedPresentationDelayMs, mpd.publishTimeMs,
                mpd.programInformation, mpd.utcTiming, mpd.serviceDescription, mpd.location,
                List(mpd.periodCount) { mpd.getPeriod(it) },
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Буфер до 10 минут: модем скачивает большой кусок и надолго засыпает,
        // вместо того чтобы постоянно понемногу докачивать. Лимит 40 МБ — чтобы
        // с видео не съесть память.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(60_000, 600_000, 1_000, 2_500)
            .setTargetBufferBytes(40 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(YtSourceFactory())
            .setLoadControl(load)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        // Аппаратное декодирование звука DSP, когда видео выключено (фон).
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                    .build()
            )
            .build()
        setVideo(false) // видео включается, только когда открыт экран плеера
        player.addListener(watchTracker)
        applySound()
        Queue.listen(queueListener)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        Prefs.listen(prefsListener)

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_EXPAND, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Кнопки «следующее/предыдущее» (в уведомлении, на экране блокировки и в плеере) — наша очередь
        car = CarLibrary()
        session = MediaLibrarySession.Builder(this, QueuePlayer(player), callback)
            .setLibraryErrorReplicationMode(MediaLibrarySession.LIBRARY_ERROR_REPLICATION_MODE_NONE)
            .setSessionActivity(open)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = session

    fun refreshCarLibrary() {
        val previous = car
        car = CarLibrary()
        session.notifyChildrenChanged(CarLibrary.ROOT, car.tabs.size, null)
        previous.tabs.forEach { session.notifyChildrenChanged(it.mediaId, Int.MAX_VALUE, null) }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        instance = null
        requests.cancel()
        Queue.unlisten(queueListener)
        nextAudio.clear()
        preloadWorker.shutdownNow()
        Queue.endSession()
        main.removeCallbacksAndMessages(null)
        releaseEffects()
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        Prefs.unlisten(prefsListener)
        closeSeg()
        saveResume()
        reportWatchTime()
        session.release()
        player.release()
        super.onDestroy()
    }

    private fun setVideo(enabled: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    // ---------- получение потоков ----------

    private var videoClients = 0

    private fun isVideoClient(c: MediaSession.ControllerInfo) = c.connectionHints.getBoolean(HINT_VIDEO, false)

    private fun openFailure(error: Throwable, fallback: String): String = when (error) {
        is MusicUnavailable -> getString(R.string.open_youtube_unavailable)
        is org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException ->
            getString(R.string.open_youtube_login_required)
        is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException ->
            getString(R.string.open_youtube_unavailable)
        else -> error.message ?: fallback
    }

    private val callback = object : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val result = MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            if (controller.uid != applicationInfo.uid && !session.isAutoCompanionController(controller)) {
                result.setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS)
            }
            return result.build()
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                      params: LibraryParams?) =
            Futures.immediateFuture(LibraryResult.ofItem(car.root, params))

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                               mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
            val item = car.item(mediaId)
            return Futures.immediateFuture(if (item != null && car.current()) LibraryResult.ofItem(item, null)
                else LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
        }

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo,
                                   parentId: String, page: Int, pageSize: Int, params: LibraryParams?):
                ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val library = car
            val result = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            fun load() {
                try {
                    val items = library.children(parentId)
                    if (library !== car || !library.current() || items == null) {
                        result.set(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                    } else result.set(LibraryResult.ofItemList(items.carPage(page, pageSize), params))
                } catch (e: Exception) {
                    ErrorLog.log("Android Auto: библиотека", e)
                    result.set(LibraryResult.ofError(SessionError.ERROR_IO))
                }
            }
            if (parentId == CarLibrary.ROOT) load() else Net.io.execute { load() }
            return result
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val f = SettableFuture.create<MutableList<MediaItem>>()
            val library = car
            val selection = if (mediaItems.any { it.mediaId.startsWith(CarLibrary.PREFIX) }) {
                val chosen = mediaItems.singleOrNull()?.let { library.select(it.mediaId) }
                if (chosen == null || !library.current()) {
                    f.setException(IllegalArgumentException("Invalid music selection"))
                    return f
                }
                chosen
            } else null
            val input = if (selection == null) mediaItems else listOf(queueItem(selection.song))
            // MediaSession может доставить команду после закрытия плеера или нового выбора.
            val token = input.firstOrNull()?.mediaMetadata?.extras
                ?.takeIf { it.containsKey(EXTRA_REQUEST) }?.getLong(EXTRA_REQUEST) ?: requests.begin()
            if (!requests.isPending(token)) {
                f.cancel(false)
                return f
            }
            Net.io.execute {
                try {
                    val items = input.map { prepare(it, token) }.toMutableList()
                    main.post {
                        if (!requests.finish(token) || f.isCancelled || items.any { source(it)?.currentAccount() != true } ||
                            (selection != null && (library !== car || !library.current()))) {
                            f.cancel(false)
                            return@post
                        }
                        if (selection != null) {
                            saveResume()
                            selection.start()
                            extendCarQueue(library, selection, Queue.musicSession)
                        }
                        items.firstOrNull()?.let { applyQuality(source(it)) }
                        f.set(items)
                    }
                } catch (e: Exception) {
                    ErrorLog.log("Открытие ${input.firstOrNull()?.mediaId}", e)
                    main.post {
                        if (!requests.finish(token) || f.isCancelled || (selection != null && library !== car)) {
                            f.cancel(false)
                            return@post
                        }
                        // При ошибке выбора в Android Auto не сбрасываем текущий трек и очередь.
                        if (selection == null) {
                            player.stop()
                            player.clearMediaItems()
                        }
                        // 18+ со входом откроется в веб-плеере — сообщение не нужно
                        if (!(e is AgeGateException && Auth.loggedIn)) {
                            val reason = openFailure(e, getString(R.string.err_unavailable))
                            Toast.makeText(this@PlaybackService, getString(R.string.open_failed, reason), Toast.LENGTH_LONG).show()
                        }
                        f.setException(e)
                    }
                }
            }
            return f
        }

        /** Открыт экран плеера — включаем видео. */
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (isVideoClient(controller)) {
                videoClients++
                setVideo(!audioOnly && !isMusic(player.currentMediaItem))
            }
        }

        /** Экран плеера закрыт — видео не нужно, остаётся только звук. */
        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (isVideoClient(controller)) {
                videoClients = maxOf(0, videoClients - 1)
                if (videoClients == 0) setVideo(false)
            }
        }
    }

    /** Ограничение качества по умолчанию (по меньшей стороне кадра) и сброс ручного выбора. */
    private fun applyQuality(r: Resolved?) {
        val q = (if (onWifi()) Prefs.qualityWifi else Prefs.qualityMobile).takeIf { it > 0 } ?: Int.MAX_VALUE
        val b = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (r?.portrait == true) b.setMaxVideoSize(q, Int.MAX_VALUE) else b.setMaxVideoSize(Int.MAX_VALUE, q)
        player.trackSelectionParameters = b.build()
    }

    // ---------- повтор при сетевой ошибке ----------

    private var retriedToken: Long? = null
    private var refreshingToken: Long? = null
    private var reconnectToken: Long? = null
    private val interruption = MusicInterruption()

    private fun PlaybackException.httpFailure() = generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()

    private fun PlaybackException.midSong() = currentIsMusic && !requests.pending &&
        interruption.started(requests.token, player.currentPosition, httpFailure()?.dataSpec?.position)

    private fun interrupted() {
        if (requests.pending || !currentIsMusic) return
        if (!Net.online() && player.playWhenReady) reconnectToken = requests.token
        Toast.makeText(this, R.string.offline_interrupted, Toast.LENGTH_SHORT).show()
    }

    /**
     * Сервер видео не отвечает или ссылка протухла: один раз запрашиваем ссылки заново
     * (YouTube часто даёт другой узел) и продолжаем с того же места.
     */
    /** true — повтор запущен. */
    private fun retryWithFreshLinks(id: String, error: androidx.media3.common.PlaybackException): Boolean {
        val code = error.errorCode
        val network = code == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            code == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            code == androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        if (!network || id in Streams.viaAccount || retriedToken == requests.token || requests.pending) return false
        val midSong = error.midSong()
        if (source(player.currentMediaItem)?.remote != null) {
            val status = error.httpFailure()?.responseCode
            if (status == 401 || (status == 403 && !midSong) || status == 429) return false
        }
        retriedToken = requests.token
        refreshLinks(id, skipOnFailure = error.trackUnavailable() && !midSong)
        return true
    }

    private fun PlaybackException.trackUnavailable() = when (httpFailure()?.responseCode) {
        403, 404, 410 -> true
        else -> false
    }

    private fun continueMusic(item: MediaItem?, sessionId: Long) {
        if (!isMusic(item) || !player.playWhenReady || requests.pending ||
            player.currentMediaItem?.mediaId != item?.mediaId || source(item)?.currentAccount() != true ||
            sessionId != Queue.musicSession) return
        if (sleepAtEnd) {
            sleepAtEnd = false
            listeners()
            return
        }
        Queue.pollMusic(sessionId)?.let { play(it, automatic = true) }
    }

    /** Получить свежие ссылки и продолжить с той же позиции. */
    private fun refreshLinks(id: String, resume: Boolean = false, skipOnFailure: Boolean = false) {
        val item = player.currentMediaItem ?: return
        val previous = source(item)
        val token = requests.token
        refreshingToken = token
        reconnectToken = null
        val sessionId = Queue.musicSession
        val music = isMusic(item)
        Net.io.execute {
            val active = { token == requests.token && previous?.currentAccount() != false }
            val result = runCatching {
                if (!active()) return@runCatching null
                if (music) localAudio(id)?.let { return@runCatching it }
                val backup = if (!resume && music && previous != null)
                    Streams.afterCdnFailure(id, previous, active) else null
                backup ?: run {
                    if (!active()) return@runCatching null
                    Streams.invalidate(id, music)
                    val skip = previous?.remote?.takeIf {
                        !resume && it.validUntil > System.currentTimeMillis() &&
                            MusicFallback.current.servers.size > 1
                    }?.server
                    Streams.get(id, music, skip, active)
                }
            }.onFailure { ErrorLog.log("Повтор $id", it) }
            main.post {
                if (refreshingToken == token) refreshingToken = null
                if (!active() || player.currentMediaItem?.mediaId != id) return@post
                val r = result.getOrNull()
                if (r == null) {
                    if (skipOnFailure && Net.online()) continueMusic(item, sessionId)
                    else if (music) interrupted()
                    return@post
                }
                if (!r.currentAccount()) return@post
                resolved[id to music] = r
                r.resolvedAt = android.os.SystemClock.elapsedRealtime()
                applyQuality(r)
                qualityFor = null
                val oldMime = item.localConfiguration?.mimeType
                val manifest = r.live.firstOrNull { it.mimeType == oldMime } ?: r.live.firstOrNull()
                val newItem = withSource(item, manifest, r)
                player.setMediaItem(newItem, r.positionAfterRefresh(previous, player.currentPosition))
                player.prepare()
                // После ошибки ExoPlayer сохраняет playWhenReady. При долгой паузе команду play перехватил staleLinks.
                if (resume) player.play()
            }
        }
    }

    // ---------- качество: сразу при смене сети или настройки ----------

    private var lastWifi: Boolean? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: android.net.Network, caps: NetworkCapabilities) {
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) main.post {
                if (reconnectToken != requests.token || requests.pending || instance !== this@PlaybackService) return@post
                reconnectToken = null
                if (currentIsMusic && player.playWhenReady && player.playerError != null)
                    player.currentMediaItem?.mediaId?.let { refreshLinks(it) }
            }
            val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (wifi != lastWifi) {
                val changed = lastWifi != null
                lastWifi = wifi
                if (changed) main.post { reapplyQuality() }
            }
        }
    }

    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "quality" || key == "qualityMobile") main.post { reapplyQuality() }
        if (key == "boostDb" || key == "nightMode") main.post { applySound() }
        if (key == "normalize") main.post { applyVolume() }
        if (key == "musicRepeat") main.post { applyRepeat(); prefetchNext() }
        if (key == "musicRegion" || key == "language") refreshCarLibrary()
    }

    private fun reapplyQuality() {
        val id = player.currentMediaItem?.mediaId ?: return
        applyQuality(source(player.currentMediaItem))
        qualityFor = null
        if (selectQuality()) qualityFor = id
    }

    /** Видео, для которого качество уже выбрано автоматически (дальше — только ручной выбор). */
    private var qualityFor: String? = null

    /**
     * Явно выбрать поток нужного качества: самый высокий не выше настройки (по меньшей стороне кадра),
     * а если такого нет — самый низкий. Надёжнее мягкого ограничения размера.
     */
    private fun selectQuality(): Boolean {
        val q = (if (onWifi()) Prefs.qualityWifi else Prefs.qualityMobile).takeIf { it > 0 } ?: Int.MAX_VALUE
        class Quality(val group: androidx.media3.common.TrackGroup, val index: Int, val height: Int)
        val qualities = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group ->
            (0 until group.length).mapNotNull { index ->
                val format = group.getTrackFormat(index)
                val height = minOf(format.width, format.height)
                if (height > 0 && group.isTrackSupported(index)) Quality(group.mediaTrackGroup, index, height) else null
            }
        }
        val best = qualities.filter { it.height <= q }.maxByOrNull { it.height }
            ?: qualities.minByOrNull { it.height } ?: return false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(best.group, best.index))
            .build()
        return true
    }

    private fun onWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun localAudio(id: String): Resolved? {
        val owner = OfflineMusic.owner
        val store = OfflineMusic.store(owner)
        val file = OfflineMusic.local(id, owner, touch = true) ?: return null
        return Resolved(emptyList(), Src(Uri.fromFile(file).toString(), null), "", "", store.art(id))
            .apply { localOwner = owner }
    }

    private fun prepare(item: MediaItem, token: Long): MediaItem {
        val id = item.mediaId
        val music = isMusic(item)
        val local = if (music) localAudio(id) else null
        if (local == null && music && (offlineOnly(item) || !Net.online())) throw java.io.IOException("No offline copy")
        val r = local ?: Streams.get(id, music) { requests.token == token }
        if (!r.currentAccount() || requests.token != token) throw java.io.IOException("Playback changed")
        if (local == null && r.live.isEmpty() && Prefs.sponsorBlock && !segments.containsKey(id)) {
            Net.io.execute { segments[id] = SponsorBlock.segments(id) }
        }
        resolved[id to music] = r
        r.resolvedAt = android.os.SystemClock.elapsedRealtime()
        return withSource(item, r.live.firstOrNull(), r).buildUpon()
            .setMediaMetadata(
                item.mediaMetadata.buildUpon()
                    .setTitle(if (music || r.remote != null) item.mediaMetadata.title ?: r.title else r.title)
                    .setArtist(item.mediaMetadata.artist ?: r.uploader)
                    .setArtworkUri(local?.thumb?.let { Uri.parse(it) } ?: item.mediaMetadata.artworkUri
                        ?: r.thumb?.let { Uri.parse(it) })
                    .build()
            )
            .build()
    }

    private fun withSource(item: MediaItem, manifest: LiveManifest?, source: Resolved): MediaItem = item.buildUpon()
        .setTag(source)
        .setUri(manifest?.url ?: "https://www.youtube.com/watch?v=${item.mediaId}")
        .setMimeType(manifest?.mimeType)
        .build()

    private inner class YtSourceFactory : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes() = intArrayOf(C.CONTENT_TYPE_DASH, C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_OTHER)

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            // Ссылка привязана к выходному IP. Берём соединение, которым получали именно эту ссылку.
            val r = source(mediaItem) ?: throw IllegalStateException("not prepared")
            r.localOwner?.let { owner ->
                // Пока трек играет, его могли перенести из кэша в постоянные загрузки.
                val local = androidx.media3.datasource.ResolvingDataSource.Factory(FileDataSource.Factory()) { spec ->
                    val file = OfflineMusic.local(mediaItem.mediaId, owner)
                    if (owner != OfflineMusic.owner || file == null) throw java.io.IOException("No offline copy")
                    spec.withUri(Uri.fromFile(file))
                }
                return build(requireNotNull(r.audio), mediaItem, local)
            }
            if (isMusic(mediaItem) && r.audio != null && r.live.isEmpty()) {
                val upstream = musicFactory(r)
                val start = nextAudio.take(mediaItem.mediaId, Queue.musicSession, r)
                val factory = if (start == null) upstream else {
                    val uri = Uri.parse(r.audio.url)
                    val total = audioSize(r, uri)
                    DataSource.Factory { PrefixDataSource(upstream.createDataSource(), uri, start, total) }
                }
                return build(r.audio, mediaItem, MusicTransport.cachePlayback(factory, mediaItem.mediaId, r, OfflineMusic.owner))
            }
            val routed = if (isMusic(mediaItem)) r.musicRoute?.let { OkHttpDataSource.Factory(it.client) } else null
            when (mediaItem.localConfiguration?.mimeType) {
                MimeTypes.APPLICATION_M3U8 -> return HlsMediaSource.Factory(routed ?: liveDataSource).createMediaSource(mediaItem)
                MimeTypes.APPLICATION_MPD -> return DashMediaSource.Factory(routed ?: liveDataSource)
                    .setManifestParser(liveDashParser).createMediaSource(mediaItem)
            }
            val factory = streamFactory(routed)
            val parts = (r.videos + listOfNotNull(r.audio)).map { build(it, mediaItem, factory) }
            return if (parts.size == 1) parts[0] else MergingMediaSource(true, true, *parts.toTypedArray())
        }
    }

    private fun preloadMusic(id: String, active: () -> Boolean): Pair<Resolved, ByteArray>? {
        val resolved = Streams.get(id, music = true, active = active)
        fun read(r: Resolved): Pair<Resolved, ByteArray>? {
            val audio = r.audio ?: return null
            if (!active() || !r.currentAccount() || r.live.isNotEmpty()) return null
            val uri = Uri.parse(audio.url)
            // Сегменты OTF имеют собственные URL и нумерацию.
            if (r.remote == null && (audio.mpd?.contains("<SegmentTemplate") == true ||
                    uri.host?.endsWith(".googlevideo.com") != true ||
                    uri.path != "/videoplayback" || uri.getQueryParameter("range") != null ||
                    uri.getQueryParameter("sq") != null || uri.getQueryParameter("source") == "yt_live_broadcast"))
                return null
            val bytes = try {
                musicFactory(r).createDataSource().readStart(uri, audioSize(r, uri), active)
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (active() && e.responseCode in setOf(403, 404, 410)) {
                    r.remote?.let { Streams.discardRemote(id, it) }
                }
                throw e
            } ?: return null
            return if (active() && r.currentAccount()) r to bytes else null
        }
        return try {
            read(resolved)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (resolved.remote != null || !active() || e.responseCode !in setOf(403, 404, 410)) return null
            Streams.afterCdnFailure(id, resolved, active)?.let { read(it) }
        }
    }

    /** Проверяем и CDN: ответ /player с URL ещё не означает, что прокси пропускает googlevideo. */
    internal fun checkMusicStream(id: String, active: () -> Boolean): Boolean {
        val resolved = Streams.get(id, music = true, active = active)
        if (resolved.remote != null) return true // уже получен и проверен диапазон MP4
        val audio = resolved.audio ?: resolved.videos.singleOrNull() ?: return false
        val routed = resolved.musicRoute?.let { OkHttpDataSource.Factory(it.client) }
        val source = streamFactory(routed).createDataSource()
        return try {
            source.open(DataSpec.Builder().setUri(audio.url).setLength(64L).build())
            source.read(ByteArray(64), 0, 64) > 0 || Streams.afterCdnFailure(id, resolved, active) != null
        } catch (_: java.io.IOException) {
            Streams.afterCdnFailure(id, resolved, active) != null
        } finally {
            source.close()
        }
    }

    private fun build(src: Src, item: MediaItem, factory: DataSource.Factory): MediaSource {
        val mpd = src.mpd
        return if (mpd != null) {
            val manifest = DashManifestParser().parse(Uri.parse(src.url), ByteArrayInputStream(mpd.toByteArray()))
            DashMediaSource.Factory(factory).createMediaSource(manifest, item)
        } else {
            ProgressiveMediaSource.Factory(factory).createMediaSource(item.buildUpon().setUri(src.url).build())
        }
    }

    // ---------- история просмотров в аккаунте ----------

    private var trackedId: String? = null
    @Volatile private var watchUrl: String? = null
    private var cpn = ""

    // ---------- SponsorBlock ----------

    private val segments = ConcurrentHashMap<String, List<Segment>>()
    private val skipMessages = ArrayList<PlayerMessage>()

    private fun scheduleSkips() {
        skipMessages.forEach { it.cancel() }
        skipMessages.clear()
        if (!Prefs.sponsorBlock) return
        val id = player.currentMediaItem?.mediaId ?: return
        if (player.isCurrentMediaItemLive || source(player.currentMediaItem)?.live?.isNotEmpty() == true) return
        val segs = segments[id]
        if (segs == null) {
            // сегменты ещё грузятся — попробуем чуть позже
            main.postDelayed({ if (player.currentMediaItem?.mediaId == id && segments.containsKey(id)) scheduleSkips() }, 1500)
            return
        }
        for (seg in segs) {
            skipMessages += player.createMessage { _, _ ->
                if (Prefs.sponsorBlock && player.currentMediaItem?.mediaId == id && player.currentPosition < seg.end - 500) {
                    player.seekTo(seg.end)
                    val what = SponsorBlock.CATEGORIES[seg.category]?.let { getString(it) } ?: getString(R.string.sb_segment)
                    Toast.makeText(this, getString(R.string.sb_skipped, what.lowercase()), Toast.LENGTH_SHORT).show()
                    Stats.skipped(seg.end - seg.start)
                }
            }.setLooper(Looper.getMainLooper()).setPosition(seg.start).setDeleteAfterDelivery(false).send()
        }
    }

    // ---------- продолжение с места, история просмотров ----------

    private fun saveResume() {
        val id = player.currentMediaItem?.mediaId ?: return
        if (currentIsMusic || player.isCurrentMediaItemLive || source(player.currentMediaItem)?.live?.isNotEmpty() == true) return
        Prefs.saveResume(id, player.currentPosition, player.duration)
    }

    // ---------- статистика (только по событиям плеера) ----------

    private var segStart = 0L
    private var segBg = false
    private var segBitrate = 0L

    private fun videoOff() = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO)

    /** Примерный битрейт видео, которое грузилось бы сейчас (для оценки сэкономленного трафика). */
    private fun videoBitrate(): Long {
        val r = source(player.currentMediaItem)
        val q = (if (onWifi()) Prefs.qualityWifi else Prefs.qualityMobile).takeIf { it > 0 } ?: Int.MAX_VALUE
        val h = r?.videos?.map { minOf(it.width, it.height) }?.filter { it <= q }?.maxOrNull() ?: 720
        return when {
            h >= 2160 -> 16_000_000L
            h >= 1440 -> 9_000_000L
            h >= 1080 -> 4_500_000L
            h >= 720 -> 2_500_000L
            h >= 480 -> 1_200_000L
            h >= 360 -> 700_000L
            else -> 300_000L
        }
    }

    private fun startSeg() {
        segStart = android.os.SystemClock.elapsedRealtime()
        segBg = videoOff()
        segBitrate = if (segBg) videoBitrate() else 0
    }

    private fun closeSeg() {
        if (segStart == 0L) return
        val dt = android.os.SystemClock.elapsedRealtime() - segStart
        segStart = 0
        Stats.add(dt, if (segBg) dt else 0, if (segBg) dt * segBitrate / 8 / 1000 else 0, player.mediaMetadata.artist?.toString())
    }

    private val watchTracker = object : Player.Listener {
        /** Как только у видео известны доступные качества — выбрать по настройке (один раз на видео). */
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            val id = player.currentMediaItem?.mediaId ?: return
            if (qualityFor != id && selectQuality()) qualityFor = id
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            scheduleSkips()
            if (!isMusic(mediaItem)) nextAudio.clear()
            if (mediaItem == null) return
            Stats.video()
            val md = mediaItem.mediaMetadata
            val music = isMusic(mediaItem)
            Queue.played(QItem(mediaItem.mediaId, md.title?.toString().orEmpty(), md.artist?.toString().orEmpty(),
                md.artworkUri?.toString(), music, offlineOnly(mediaItem)))
            player.setPlaybackSpeed(if (music) 1f else Prefs.speed)
            if (music) setVideo(false) // у музыки видео не грузим вообще
            applyRepeat()
            applyVolume()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) onEnded()
            if (state == Player.STATE_READY) prefetchNext()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) = applySound()

        override fun onTrackSelectionParametersChanged(parameters: androidx.media3.common.TrackSelectionParameters) {
            // включили/выключили видео посреди воспроизведения — новый отрезок
            if (player.isPlaying && segBg != videoOff()) {
                closeSeg()
                startSeg()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = player.currentMediaItem
            val id = item?.mediaId
            if (player.isCurrentMediaItemLive && error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            if (item != null && error is ExoPlaybackException && error.type == ExoPlaybackException.TYPE_SOURCE) {
                val stream = source(item)
                val alternatives = stream?.live.orEmpty()
                val fallback = alternatives.getOrNull(1)
                if (stream != null && fallback != null && item.localConfiguration?.mimeType == alternatives.first().mimeType) {
                    applyQuality(stream)
                    qualityFor = null
                    player.setMediaItem(withSource(item, fallback, stream), C.TIME_UNSET)
                    player.prepare()
                    return
                }
            }
            // в журнал — только если повтор со свежими ссылками невозможен (или уже не помог)
            if (id == null || !retryWithFreshLinks(id, error)) {
                val remote = source(item)?.remote
                val safe = if (remote == null) error else {
                    if (id != null) Streams.discardRemote(id, remote)
                    // Сохраняем статус и диапазон без URL, заголовков и тела ответа.
                    val provider = if (remote.server.piped) "Piped" else "Invidious"
                    val http = error.httpFailure()
                    val detail = http?.let {
                        "HTTP ${it.responseCode} position=${it.dataSpec.position} length=${it.dataSpec.length}"
                    } ?: error.errorCodeName
                    java.io.IOException("$provider $detail size=${remote.size}")
                }
                ErrorLog.log("Воспроизведение $id (${error.errorCodeName})", safe)
                if (error.midSong() && source(item)?.localOwner == null) {
                    interrupted()
                } else if (error.trackUnavailable() && Net.online()) {
                    continueMusic(item, Queue.musicSession)
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                prefetchNext()
                startSeg()
                if (!currentIsMusic || MusicFallback.current.servers.isEmpty()) retriedToken = null
            } else closeSeg()
            if (!isPlaying && player.playbackState != Player.STATE_BUFFERING) saveResume()
            if (!Auth.loggedIn || source(player.currentMediaItem)?.localOwner != null) return
            val id = player.currentMediaItem?.mediaId ?: return
            if (isPlaying && id != trackedId) {
                trackedId = id
                watchUrl = null
                val c = newCpn().also { cpn = it }
                Net.io.execute {
                    runCatching {
                        val (playback, watchtime) = InnerTube.tracking(id)
                        watchUrl = watchtime
                        playback?.let { InnerTube.ping(it, mapOf("ver" to "2", "cpn" to c)) }
                    }
                }
            } else if (!isPlaying && player.playbackState != Player.STATE_BUFFERING) {
                reportWatchTime()
            }
        }
    }

    private fun reportWatchTime() {
        val url = watchUrl ?: return
        val sec = (player.currentPosition / 1000).toString()
        val c = cpn
        Net.io.execute {
            InnerTube.ping(
                url, mapOf(
                    "ver" to "2", "cpn" to c, "cmt" to sec,
                    "st" to "0", "et" to sec, "el" to "detailpage"
                )
            )
        }
    }

    // ---------- очередь и автовоспроизведение ----------

    /** Ссылки текущего ролика старше 2 часов (с учётом кэша — до ~5 ч): обновляем и потом играем. true — обновление запущено. */
    private fun staleLinks(): Boolean {
        val id = player.currentMediaItem?.mediaId ?: return false
        if (id in Streams.viaAccount) return false
        val current = source(player.currentMediaItem) ?: return false
        if (current.localOwner != null) return false
        if (currentIsMusic && player.playerError != null && !requests.pending) {
            if (refreshingToken != requests.token) refreshLinks(id, resume = true)
            return true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val expired = current.remote?.let { System.currentTimeMillis() >= it.validUntil } == true
        if (!expired && now - current.resolvedAt < 2 * 3600_000L) return false
        if (refreshingToken == requests.token) return true
        refreshingToken = requests.token
        refreshLinks(id, resume = true)
        return true
    }

    private val preloadWorker = Executors.newSingleThreadExecutor()
    private val nextAudio = NextAudio(preloadWorker, ::preloadMusic)

    // Queue.poll() уведомляет слушателей до play(). Не выбрасываем подготовленную песню
    // между этими вызовами и не конкурируем с запуском выбранного пользователем трека.
    private val preloadNext = Runnable {
        if (requests.pending) return@Runnable
        val next = Queue.items.firstOrNull()
        if (next == null || sleepAtEnd || player.repeatMode == Player.REPEAT_MODE_ONE ||
            (next.music && (next.offline || OfflineMusic.local(next.id) != null || !Net.online()))) {
            nextAudio.clear()
        } else if (currentIsMusic && next.music) {
            nextAudio.schedule(next.id, Queue.musicSession, player.isPlaying)
        } else {
            nextAudio.clear()
            if (player.playbackState == Player.STATE_READY) Streams.prefetch(next.id, next.music)
        }
    }

    private fun prefetchNext() {
        main.removeCallbacks(preloadNext)
        main.postDelayed(preloadNext, 200)
    }

    private val queueListener: () -> Unit = { prefetchNext() }

    internal val requests = PlaybackRequests()

    val currentIsMusic: Boolean get() = isMusic(player.currentMediaItem)

    /** MediaController уже показывает выбранное видео, пока сервис ещё получает для него ссылки. */
    fun hasVideo(id: String): Boolean =
        player.currentMediaItem?.mediaId == id && !currentIsMusic && player.playbackState != Player.STATE_IDLE

    private fun extendCarQueue(library: CarLibrary, selection: CarPlaylist.Selection, sessionId: Long) {
        fun append(count: Int) {
            Net.io.execute {
                val next = runCatching { selection.list.after(count) }
                    .onFailure { ErrorLog.log("Android Auto: продолжение плейлиста", it) }.getOrNull()
                if (!next.isNullOrEmpty()) main.post {
                    if (sessionId != Queue.musicSession || !library.current()) return@post
                    Queue.extendMusic(sessionId, next)
                    append(count + next.size)
                }
            }
        }
        append(selection.tracks.size)
    }

    private fun queueItem(q: QItem) = MediaItem.Builder().setMediaId(q.id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(q.title.ifBlank { null }).setArtist(q.channel.ifEmpty { null })
            .setMediaType(if (q.music) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_VIDEO)
            .setArtworkUri(q.thumb?.let { Uri.parse(it) })
            .setExtras(android.os.Bundle().apply {
                putBoolean(EXTRA_MUSIC, q.music)
                putBoolean(EXTRA_OFFLINE, q.offline)
            })
            .build()
    ).build()

    /** Включить элемент очереди (потоки получаем в фоне). */
    fun play(q: QItem, skipOnFailure: Boolean = true, automatic: Boolean = false,
             onVerification: (() -> Unit)? = null) {
        if (!q.music) Queue.leaveMusic()
        val route = if (q.music) MusicProxy.route else null
        val config = MusicFallback.current
        val accountId = route?.accountFor(Auth.active?.id)
        val sessionId = Queue.musicSession
        val token = requests.begin()
        if (!q.music) Streams.prefetch(q.id)
        Net.io.execute {
            val result = runCatching {
                prepare(queueItem(q), token)
            }.onFailure { ErrorLog.log("Очередь ${q.id}", it) }
            main.post {
                if (!requests.finish(token)) return@post
                if (automatic && sessionId != Queue.musicSession) return@post
                if (q.music && (config !== MusicFallback.current || route !== MusicProxy.route ||
                        route?.accountFor(Auth.active?.id) != accountId)) return@post
                val item = result.getOrElse {
                    if (q.music && !q.offline && !Net.online()) {
                        Toast.makeText(this, R.string.offline_interrupted, Toast.LENGTH_SHORT).show()
                        return@post
                    }
                    if (it is MusicVerificationRequired) {
                        if (q.music && automatic && player.playWhenReady && skipOnFailure && onVerification == null) {
                            val next = Queue.pollMusic(sessionId)
                            if (next != null) {
                                play(next, automatic = true)
                                return@post
                            }
                        }
                        requests.cancel()
                        if (onVerification != null) onVerification()
                        else Toast.makeText(this, R.string.open_youtube_login_required, Toast.LENGTH_LONG).show()
                        return@post
                    }
                    // не открылось (например, 18+) — дальше по очереди
                    val reason = openFailure(it, q.title)
                    Toast.makeText(this, getString(R.string.open_failed, reason), Toast.LENGTH_LONG).show()
                    if (skipOnFailure && q.music) {
                        // При отказе всей подборки не запускаем её по кругу через «повторять всё».
                        if (!automatic || player.playWhenReady) {
                            Queue.pollMusic(sessionId)?.let { next -> play(next, automatic = automatic) }
                        }
                    } else if (skipOnFailure) playNext(fromUser = false) else {
                        requests.cancel()
                        Queue.leaveMusic()
                    }
                    return@post
                }
                if (source(item)?.currentAccount() != true) return@post
                saveResume()
                applyQuality(source(item))
                qualityFor = null
                val from = if (q.music || source(item)?.live?.isNotEmpty() == true) C.TIME_UNSET else Prefs.resumePosition(q.id)
                player.setMediaItem(item, from)
                player.prepare()
                // Автопереход сохраняет playWhenReady, в том числе паузу во время загрузки.
                if (!automatic) player.play()
            }
        }
    }

    fun onMusicAccountChanged() {
        nextAudio.clear()
        refreshCarLibrary()
        val current = player.currentMediaItem?.localConfiguration?.tag as? Resolved
        if (current?.currentAccount() == false) {
            player.stop()
            player.clearMediaItems()
            Queue.leaveMusic()
        }
        resolved.entries.removeIf { !it.value.currentAccount() }
        prefetchNext()
    }

    /** Добавить в очередь; если ничего не играет — сразу включить. */
    fun enqueue(q: QItem, next: Boolean) {
        if (player.currentMediaItem == null || player.playbackState == Player.STATE_IDLE) {
            play(q)
            return
        }
        if (next) Queue.addNext(q) else Queue.addLast(q)
    }

    private fun onEnded() {
        if (requests.pending) return // уже открываем другой трек или видео
        if (sleepAtEnd) {
            sleepAtEnd = false
            listeners()
            return
        }
        playNext(fromUser = false)
    }

    /**
     * Следующее: из очереди, иначе — по автовоспроизведению (рекомендации для видео, «радио» для музыки).
     * Кнопка «следующее» работает всегда, даже с выключенным автовоспроизведением.
     */
    fun playNext(fromUser: Boolean) {
        val head = Queue.items.firstOrNull()
        if (head != null && head.music && !head.offline && !Net.online() && OfflineMusic.local(head.id) == null) {
            Toast.makeText(this, R.string.offline_interrupted, Toast.LENGTH_SHORT).show()
            return
        }
        Queue.poll()?.let { play(it, automatic = !fromUser && it.music); return }
        val cur = player.currentMediaItem ?: return
        val music = isMusic(cur)
        // музыка: «повторять всё» — список заново
        if (music && Prefs.musicRepeat == 1 && Queue.source.isNotEmpty()) {
            val list = if (Queue.shuffled) Queue.source.shuffled() else Queue.source
            Queue.startMusic(Queue.source, list.drop(1), Queue.shuffled)
            play(list[0], automatic = !fromUser)
            return
        }
        if (music && (offlineOnly(cur) || !Net.online())) return
        if (!fromUser && !(if (music) Prefs.musicRadio else Prefs.autoplay)) return
        val token = requests.begin()
        val musicSession = Queue.musicSession
        val seen = Queue.history.map { it.id }.toSet()
        Net.io.execute {
            val next = runCatching { autoNext(cur.mediaId, music, seen) }
                .onFailure { ErrorLog.log("Автовоспроизведение ${cur.mediaId}", it) }.getOrNull()
            main.post {
                if (!requests.finish(token) || next.isNullOrEmpty() || musicSession != Queue.musicSession) return@post
                // для музыки «радио» — сразу несколько треков в очередь
                if (music) Queue.addRadio(next.drop(1))
                play(next.first(), automatic = !fromUser && music)
            }
        }
    }

    private fun autoNext(id: String, music: Boolean, seen: Set<String>): List<QItem> =
        if (music) Music.radio(id).filter { it.id !in seen }
        else InnerTube.next(id).related.items.filter { !it.isChannel && it.id !in seen }.take(1).map { QItem.of(it) }

    /** «Назад»: в начало ролика, а в самом начале — к предыдущему. */
    fun playPrevious() {
        val cur = player.currentMediaItem
        val h = Queue.history
        if (player.currentPosition > 3000 || cur == null || h.size < 2) {
            player.seekTo(0)
            return
        }
        val now = h.removeAt(h.size - 1)
        val prev = h.removeAt(h.size - 1)
        Queue.addNext(now, automaticMusic = now.music)
        play(prev)
    }

    private val NAV = intArrayOf(
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
    )

    private inner class QueuePlayer(p: Player) : ForwardingPlayer(p) {
        private fun withNav(c: Player.Commands) = c.buildUpon().addAll(*NAV).build()
        private val wrapped = HashMap<Player.Listener, Player.Listener>()

        /**
         * ExoPlayer сообщает подписчикам свои команды — без «следующего» (в плеере один ролик).
         * Без подмены сессия передаёт это экранам, и кнопка «Следующий» в приложении перестаёт работать.
         * Подмена — через прокси: все остальные события (в том числе методы по умолчанию) уходят как есть.
         */
        override fun addListener(listener: Player.Listener) {
            val w = wrapped.getOrPut(listener) { navListener(listener) }
            super.addListener(w)
        }

        override fun removeListener(listener: Player.Listener) {
            super.removeListener(wrapped.remove(listener) ?: listener)
        }

        private fun navListener(listener: Player.Listener): Player.Listener {
            lateinit var proxy: Player.Listener
            proxy = java.lang.reflect.Proxy.newProxyInstance(
                Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java)
            ) { _, m, args ->
                when {
                    m.declaringClass == Any::class.java -> when (m.name) {
                        "equals" -> args?.getOrNull(0) === proxy
                        "hashCode" -> System.identityHashCode(proxy)
                        else -> "QueueListener($listener)"
                    }
                    // единственный метод с одним параметром Player.Commands — onAvailableCommandsChanged
                    args?.size == 1 && args[0] is Player.Commands ->
                        m.invoke(listener, withNav(args[0] as Player.Commands))
                    else -> try {
                        m.invoke(listener, *(args ?: emptyArray()))
                    } catch (e: java.lang.reflect.InvocationTargetException) {
                        throw e.cause ?: e
                    }
                }
            } as Player.Listener
            return proxy
        }

        override fun getAvailableCommands(): Player.Commands = withNav(super.getAvailableCommands())
        override fun isCommandAvailable(command: Int) = command in NAV || super.isCommandAvailable(command)
        override fun hasNextMediaItem() = true
        override fun hasPreviousMediaItem() = true
        override fun seekToNext() = playNext(fromUser = true)
        override fun seekToNextMediaItem() = playNext(fromUser = true)
        override fun seekToPrevious() = playPrevious()

        /** После многих часов на паузе ссылки протухли — обновить заранее, а не ловить 403 и паузу. */
        override fun play() {
            if (!staleLinks()) super.play()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (!playWhenReady || !staleLinks()) super.setPlayWhenReady(playWhenReady)
        }
        override fun seekToPreviousMediaItem() = playPrevious()
    }

    private fun applyRepeat() {
        player.repeatMode = if (isMusic(player.currentMediaItem) && Prefs.musicRepeat == 2) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    // ---------- звук: выравнивание, усиление, ночной режим ----------

    private var enhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var dynamics: android.media.audiofx.AudioEffect? = null
    private var fade = 1f

    private fun releaseEffects() {
        runCatching { enhancer?.release() }
        runCatching { dynamics?.release() }
        enhancer = null
        dynamics = null
    }

    /** Эффекты висят на аудиосессии плеера. С ними звук идёт через процессор — offload выключаем. */
    private fun applySound() {
        releaseEffects()
        val session = player.audioSessionId
        val boost = Prefs.boostDb
        val night = Prefs.nightMode && android.os.Build.VERSION.SDK_INT >= 28
        if (session != C.AUDIO_SESSION_ID_UNSET) {
            if (boost > 0) enhancer = runCatching {
                android.media.audiofx.LoudnessEnhancer(session).apply { setTargetGain(boost * 100); enabled = true }
            }.onFailure { ErrorLog.log("Усиление звука", it) }.getOrNull()
            if (night && android.os.Build.VERSION.SDK_INT >= 28) dynamics = runCatching { nightMode(session) }
                .onFailure { ErrorLog.log("Ночной режим", it) }.getOrNull()
        }
        val offload = enhancer == null && dynamics == null
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder().setAudioOffloadMode(
                    if (offload) AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED else AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                ).build()
            ).build()
    }

    /** Компрессор: тихое громче, громкое тише (как «ночной режим» в телевизорах) + ограничитель от перегруза. */
    @androidx.annotation.RequiresApi(28)
    private fun nightMode(session: Int): DynamicsProcessing {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, false, 0, true, 1, false, 0, true
        ).build()
        return DynamicsProcessing(0, session, cfg).apply {
            setMbcBandAllChannelsTo(0, DynamicsProcessing.MbcBand(true, 20000f, 5f, 200f, 4f, -30f, 6f, -90f, 1f, 0f, 9f))
            setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -2f, 0f))
            enabled = true
        }
    }

    /** Громкие ролики приглушаем до эталона YouTube (только ослабление — работает и с offload). */
    private fun applyVolume() {
        val loud = source(player.currentMediaItem)?.loudnessDb ?: 0f
        val base = if (Prefs.normalize && loud > 0) Math.pow(10.0, -loud / 20.0).toFloat() else 1f
        player.volume = base * fade
    }

    // ---------- таймер сна ----------

    /** Когда остановить (elapsedRealtime), 0 — таймер выключен. */
    var sleepAt = 0L
        private set
    var sleepAtEnd = false
        private set
    private val sleepListeners = ArrayList<() -> Unit>()

    fun listenSleep(l: () -> Unit) { sleepListeners += l }
    fun unlistenSleep(l: () -> Unit) { sleepListeners -= l }
    private fun listeners() = sleepListeners.toList().forEach { it() }

    private val sleepRun = object : Runnable {
        override fun run() {
            val left = sleepAt - android.os.SystemClock.elapsedRealtime()
            if (left > FADE_MS) {
                main.postDelayed(this, left - FADE_MS)
                return
            }
            // плавное затухание за 10 секунд, потом пауза
            fade = (left.toFloat() / FADE_MS).coerceIn(0f, 1f)
            applyVolume()
            if (left > 0) main.postDelayed(this, 250) else {
                player.pause()
                sleepAt = 0
                fade = 1f
                applyVolume()
                listeners()
            }
        }
    }

    /** minutes > 0 — через N минут; 0 — выключить; -1 — в конце текущего видео. */
    fun setSleep(minutes: Int) {
        main.removeCallbacks(sleepRun)
        fade = 1f
        applyVolume()
        sleepAt = 0
        sleepAtEnd = minutes < 0
        prefetchNext()
        if (minutes > 0) {
            sleepAt = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L
            main.post(sleepRun)
        }
        listeners()
    }

    private fun newCpn(): String = (1..16).map { CPN[Random.nextInt(CPN.length)] }.joinToString("")

    companion object {
        const val HINT_VIDEO = "video"
        const val EXTRA_MUSIC = "music"
        private const val EXTRA_OFFLINE = "offline"
        fun offlineOnly(item: MediaItem?) = item?.mediaMetadata?.extras?.getBoolean(EXTRA_OFFLINE) == true
        const val EXTRA_REQUEST = "by.hradovich.ytlite.playbackRequest"
        private const val FADE_MS = 10_000L

        fun isMusic(item: MediaItem?) = item?.mediaMetadata?.extras?.getBoolean(EXTRA_MUSIC) == true

        /** Сервис работает в том же процессе — экраны обращаются к нему напрямую (только из главного потока). */
        var instance: PlaybackService? = null
            private set

        /** Режим «только звук»: видео не грузится даже при открытом экране плеера. */
        @Volatile
        var audioOnly = false
        private const val CPN = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
    }
}
