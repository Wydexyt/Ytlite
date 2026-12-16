package by.hradovich.ytlite

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Адреса задаёт пользователь. Один дополнительный сервер, без обхода публичных списков. */
internal data class AudioServer(val base: HttpUrl, val piped: Boolean) {
    companion object {
        fun parse(address: String, piped: Boolean = false): AudioServer {
            val url = requireNotNull(address.trim().toHttpUrlOrNull())
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.encodedPath == "/" && url.query == null && url.fragment == null)
            return AudioServer(url, piped)
        }
    }

    fun api(id: String): HttpUrl {
        require(id.matches(Regex("[A-Za-z0-9_-]{11}")))
        return base.resolve(if (piped) "/streams/$id" else "/api/v1/videos/$id?local=true")!!
    }

    /** Не следуем на CDN YouTube и посторонние хосты даже при HTTP-редиректе. */
    fun accepts(url: HttpUrl): Boolean {
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.port != base.port || url.fragment != null) return false
        if (url.host == base.host) return true
        val domain = base.topPrivateDomain() ?: return false
        if (url.topPrivateDomain() != domain) return false
        val suffix = base.host.substringAfter('.')
        return when {
            !piped && base.host.startsWith("yt.") -> url.host.substringAfter('.') == suffix &&
                url.host.substringBefore('.').matches(Regex("yt-comp[0-9]*"))
            piped && base.host.startsWith("pipedapi.") -> url.host == "piped-proxy.$suffix"
            piped && base.host.startsWith("api.piped.") -> url.host == "proxy.$suffix"
            else -> false
        }
    }

    fun audio(id: String, json: JSONObject): HttpUrl? = format(id, json)?.first

    fun format(id: String, json: JSONObject, requiredItag: String? = null): Pair<HttpUrl, String>? {
        if ((!piped || json.has("videoId")) && json.optString("videoId") != id) return null
        if (json.has("error") || json.optBoolean("liveNow") || json.optBoolean("livestream")) return null
        val formats = json.optJSONArray(if (piped) "audioStreams" else "adaptiveFormats") ?: return null
        for (itag in listOf("140", "139")) for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            if (f.optString("itag") != itag || (requiredItag != null && requiredItag != itag)) continue
            val mime = f.optString(if (piped) "mimeType" else "type").substringBefore(';').trim()
            if (mime != "audio/mp4") continue
            val raw = f.optString("url")
            if (raw.isBlank() || raw == "null") continue
            val url = base.resolve(raw) ?: continue
            if (accepts(url)) return url to itag
        }
        return null
    }

    /** Одна политика для пробы и Media3. Проверка адреса происходит до каждого нового соединения. */
    fun mediaClient(client: OkHttpClient, expectedTotal: Long? = null,
                    renew: (() -> HttpUrl?)? = null): OkHttpClient {
        val attempted = AtomicBoolean()
        val replacement = AtomicReference<HttpUrl?>()
        return client.newBuilder().followRedirects(false).addInterceptor { chain ->
            val initial = chain.request().newBuilder()
                .removeHeader("Cookie").removeHeader("Authorization").removeHeader("Proxy-Authorization").build()
            var request = replacement.get()?.let { initial.newBuilder().url(it).build() } ?: initial
            var redirects = 0
            while (redirects <= 3) {
                if (request.method != "GET" || !accepts(request.url)) throw IOException("Untrusted audio URL")
                val response = chain.proceed(request)
                // После начала трека сервер иногда отклоняет следующий Range. Не сбрасываем
                // буфер Media3 и не меняем смещение. На весь сеанс чтения — одно обновление.
                if (response.code == 403 && renew != null && expectedTotal != null &&
                    request.header("Range")?.matches(Regex("bytes=[1-9][0-9]*-[0-9]+")) == true &&
                    !chain.call().isCanceled() && attempted.compareAndSet(false, true)) {
                    val url = try { renew() } catch (_: IOException) { null } catch (_: org.json.JSONException) { null }
                    if (url == null || !accepts(url) || chain.call().isCanceled()) return@addInterceptor response
                    response.close()
                    replacement.set(url)
                    request = initial.newBuilder().url(url).build()
                    redirects = 0
                    continue
                }
                if (!response.isRedirect) {
                    if (response.isSuccessful && !validMedia(response, request.header("Range"), expectedTotal)) {
                        response.close()
                        throw IOException("Invalid audio response")
                    }
                    return@addInterceptor response
                }
                val next = response.use { it.header("Location")?.let(request.url::resolve) }
                redirects++
                if (next == null) throw IOException("Invalid audio redirect")
                request = request.newBuilder().url(next).build()
            }
            throw IOException("Too many audio redirects")
        }.build()
    }

    private fun validMedia(response: Response, range: String?, expectedTotal: Long?): Boolean {
        if (response.header("Content-Type")?.substringBefore(';')?.trim() != "audio/mp4") return false
        if (range == null || response.code != 206) return false
        val content = response.header("Content-Range") ?: return false
        val parts = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(content)?.groupValues ?: return false
        val start = parts[1].toLongOrNull() ?: return false
        val end = parts[2].toLongOrNull() ?: return false
        val total = parts[3].toLongOrNull() ?: return false
        return range == "bytes=$start-$end" && end >= start && end < total &&
            (expectedTotal == null || total == expectedTotal)
    }
}

internal class RemoteAudio(val server: AudioServer, private val http: OkHttpClient, val validUntil: Long,
                           val size: Long, val itag: String,
                           private val lower: ((() -> Boolean) -> Resolved?)?, private val renew: () -> HttpUrl?) {
    fun lowerBitrate(active: () -> Boolean) = lower?.invoke(active)
    fun playbackClient(active: () -> Boolean) = server.mediaClient(http, size) {
        if (active()) renew()?.takeIf { active() } else null
    }
}

internal class MusicFallback(val servers: List<AudioServer>) {
    init {
        require(servers.size <= 2 && servers.distinctBy { it.base }.size == servers.size)
    }

    companion object {
        @Volatile var current = MusicFallback(emptyList())
        private val direct by lazy { OkHttpClient() }

        fun eligible(error: Throwable): Boolean = when {
            error is MusicUnavailable -> error.unplayable
            error is SignInConfirmNotBotException || error is GeographicRestrictionException -> true
            error is StreamInfo.StreamExtractException -> error.cause == null &&
                error.message?.startsWith("Could not get any stream.") == true
            // NewPipe использует также общий класс для UNPLAYABLE. Подклассы 18+, private, premium исключены.
            error.javaClass == ContentNotAvailableException::class.java ->
                error.message?.contains("UNPLAYABLE") == true
            else -> false
        }

        fun deadline(url: HttpUrl, now: Long): Long {
            val seconds = url.queryParameter("expire")?.toLongOrNull() ?: return now + 300_000
            if (seconds !in 1..Long.MAX_VALUE / 1000) return 0
            return minOf(now + 10_800_000, seconds * 1000 - 120_000)
        }

        private val range = Regex("bytes 0-4095/([0-9]+)")
        fun probeSize(r: Response): Long? {
            if (r.code != 206 || r.header("Content-Type")?.substringBefore(';')?.trim() != "audio/mp4") return null
            val total = range.matchEntire(r.header("Content-Range").orEmpty())?.groupValues?.get(1)?.toLongOrNull()
            if (total == null || total < 4096) return null
            val source = r.body?.source() ?: return null
            if (!source.request(4096)) return null
            return total.takeIf { source.readUtf8(8).endsWith("ftyp") }
        }
    }

    private val cooldown = java.util.concurrent.ConcurrentHashMap<AudioServer, Long>()
    /** Очередь загрузок ждёт, только когда пауза действует для всех настроенных источников. */
    fun retryIn(now: Long = System.currentTimeMillis()): Long =
        servers.minOfOrNull { ((cooldown[it] ?: 0L) - now).coerceAtLeast(0L) } ?: 0L
    @Volatile private var lastSuccess: AudioServer? = null

    private fun metadata(server: AudioServer, id: String, http: OkHttpClient, limit: Long): JSONObject? {
        val call = http.newCall(Request.Builder().url(server.api(id)).build())
        call.timeout().deadlineNanoTime(limit)
        return call.execute().use { r ->
            when (r.code) {
                401, 403, 429 -> {
                    val wait = r.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 86400) ?: 300L
                    cooldown[server] = System.currentTimeMillis() + wait * 1000
                    return null
                }
                in 500..599 -> throw IOException()
            }
            if (r.code != 200 || r.header("Content-Type")?.substringBefore(';')?.trim() != "application/json")
                return null
            val source = r.body?.source() ?: return null
            if (source.request(2_097_153)) return null
            JSONObject(source.readUtf8())
        }
    }

    /** Для выбранной записи или подготовки ближайшего трека очереди. */
    fun resolve(id: String, client: OkHttpClient? = null, skip: AudioServer? = null,
                active: () -> Boolean = { true }): Resolved? = resolveFormat(id, client, skip, null, active)

    private fun resolveFormat(id: String, client: OkHttpClient?, skip: AudioServer?, lowerOn: AudioServer?,
                              active: () -> Boolean): Resolved? {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val http = (client ?: direct).newBuilder().followRedirects(false).retryOnConnectionFailure(false).build()
        val available = servers.filter { it != skip && (lowerOn == null || it == lowerOn) &&
            (cooldown[it] ?: 0L) <= System.currentTimeMillis() }
            .sortedByDescending { it == lastSuccess }
        for ((index, server) in available.withIndex()) {
            if (!active() || System.nanoTime() >= end) break
            val limit = if (index == available.lastIndex) end else end - TimeUnit.SECONDS.toNanos(3)
            fun fetch(connection: OkHttpClient, request: Request): Response {
                val call = connection.newCall(request)
                call.timeout().deadlineNanoTime(limit)
                return call.execute()
            }
            try {
                val json = metadata(server, id, http, limit) ?: return null
                val (url, itag) = server.format(id, json, if (lowerOn != null) "139" else null) ?: continue
                if (!active()) return null
                val media = server.mediaClient(http)
                val request = Request.Builder().url(url).header("Range", "bytes=0-4095").build()
                val remote = fetch(media, request).use { r ->
                    if (r.code == 401 || r.code == 403 || r.code == 429) return null
                    val size = probeSize(r) ?: throw IOException()
                    val now = System.currentTimeMillis()
                    val expiry = minOf(deadline(url, now), deadline(r.request.url, now))
                    val lower: ((() -> Boolean) -> Resolved?)? =
                        if (itag == "140" && server.format(id, json, "139") != null)
                            { alive -> resolveFormat(id, http, null, server, alive) }
                        else null
                    RemoteAudio(server, http, expiry, size, itag, lower) renew@{
                        if ((cooldown[server] ?: 0L) > System.currentTimeMillis()) return@renew null
                        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                        val updated = metadata(server, id, http, until) ?: return@renew null
                        server.format(id, updated, itag)?.first?.takeIf {
                            val time = System.currentTimeMillis()
                            deadline(it, time) > time
                        }
                    }
                }
                if (remote.validUntil <= System.currentTimeMillis() || !active()) return null
                lastSuccess = server
                return Resolved(emptyList(), Src(url.toString(), null), "", "", null).apply {
                    this.remote = remote
                }
            } catch (_: IOException) {
                cooldown[server] = System.currentTimeMillis() + 30_000
            } catch (_: org.json.JSONException) {
                return null
            }
        }
        return null
    }
}
