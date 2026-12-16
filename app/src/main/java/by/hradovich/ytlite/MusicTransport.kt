package by.hradovich.ytlite

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
internal object MusicTransport {
    private val POST_BODY = byteArrayOf(0x78, 0)
    private val rn = AtomicInteger()

    private val dataSource: DataSource.Factory by lazy {
        ResolvingDataSource.Factory(
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setKeepPostFor302Redirects(true)
        ) { spec -> youtubeSpec(spec) }
    }

    fun streamFactory(routed: DataSource.Factory?): DataSource.Factory =
        routed?.let { ResolvingDataSource.Factory(it) { spec -> youtubeSpec(spec) } } ?: dataSource

    /** И подготовка, и сам плеер используют один маршрут, включая HTTP-прокси и резерв. */
    fun musicFactory(r: Resolved): DataSource.Factory {
        val remote = r.remote ?: return streamFactory(r.musicRoute?.let { OkHttpDataSource.Factory(it.client) })
        val http = OkHttpDataSource.Factory(remote.playbackClient { r.currentAccount() })
        return DataSource.Factory { RemoteAudioDataSource(http.createDataSource(), remote.size) }
    }

    fun audioSize(r: Resolved, uri: Uri) =
        r.remote?.size ?: r.audio?.size ?: uri.getQueryParameter("clen")?.toLongOrNull()?.takeIf { it > 0 }

    fun cachePlayback(factory: DataSource.Factory, id: String, r: Resolved, owner: String): DataSource.Factory {
        val audio = r.audio ?: return factory
        if (audio.mpd?.contains("<SegmentTemplate") == true || r.live.isNotEmpty()) return factory
        val uri = Uri.parse(audio.url)
        val size = audioSize(r, uri) ?: return factory
        val capture by lazy {
            if (owner != OfflineMusic.owner) null else OfflineMusic.cache(owner).begin(id, size) {
                owner == OfflineMusic.owner && r.currentAccount() && OfflineMusic.store(owner).audio(id) == null
            }
        }
        return DataSource.Factory {
            val upstream = factory.createDataSource()
            capture?.let { RecordingSource(upstream, uri, it) } ?: upstream
        }
    }

    /** Запросы к googlevideo в том виде, в каком их ждёт YouTube (как в NewPipe). */
    private fun youtubeSpec(spec: DataSpec): DataSpec {
        val uri = spec.uri
        if (uri.host?.endsWith(".googlevideo.com") != true || uri.path?.startsWith("/videoplayback") != true) return spec
        val url = uri.toString()
        val b = uri.buildUpon()
        val unset = C.LENGTH_UNSET.toLong()
        if (uri.getQueryParameter("range") == null && (spec.position != 0L || spec.length != unset)) {
            val end = if (spec.length == unset) "" else (spec.position + spec.length - 1).toString()
            b.appendQueryParameter("range", "${spec.position}-$end")
        }
        b.appendQueryParameter("rn", rn.incrementAndGet().toString())

        val headers = HashMap(spec.httpRequestHeaders)
        headers["User-Agent"] = if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) {
            YoutubeParsingHelper.getVisionOsUserAgent(null)
        } else Net.UA
        if (YoutubeParsingHelper.isWebStreamingUrl(url)) {
            headers["Origin"] = "https://www.youtube.com"
            headers["Referer"] = "https://www.youtube.com/"
        }
        return spec.buildUpon()
            .setUri(b.build())
            .setUriPositionOffset(0)
            .setPosition(0)
            .setLength(unset)
            .setHttpMethod(DataSpec.HTTP_METHOD_POST)
            .setHttpBody(POST_BODY)
            .setHttpRequestHeaders(headers)
            .build()
    }
}

/** Видит логические позиции до преобразования Range и получает также подготовленное начало песни. */
@UnstableApi
private class RecordingSource(
    private val upstream: DataSource, private val uri: Uri, private val target: MusicAudioCache.Capture,
) : DataSource by upstream {
    private var position = -1L
    override fun open(dataSpec: DataSpec): Long {
        position = if (dataSpec.uri == uri) dataSpec.position else -1L
        return upstream.open(dataSpec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream.read(buffer, offset, length)
        if (position >= 0 && n > 0) {
            target.record(position, buffer, offset, n)
            position += n
        }
        return n
    }
    override fun close() {
        try { upstream.close() } finally { target.close() }
    }
}
