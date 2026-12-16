package by.hradovich.ytlite

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import coil.imageLoader
import coil.request.ImageRequest
import androidx.core.graphics.drawable.toBitmap
import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

/** Неполный ответ и HTML вместо аудио никогда не попадают в библиотеку. */
internal fun copySong(total: Long, out: OutputStream, active: () -> Boolean,
                      range: (Long, Int) -> ByteArray) {
    if (total < 8) throw IOException("Missing audio length")
    var start = 0L
    while (start < total) {
        if (!active()) throw CancellationException()
        val size = minOf(256L * 1024, total - start).toInt()
        val data = range(start, size)
        if (data.size != size) throw EOFException()
        if (start == 0L && !audioHeader(data)) throw IOException("Invalid container")
        if (start > 0 && audioHeader(data)) throw IOException("Repeated audio header")
        out.write(data)
        start += size
    }
    if (!active()) throw CancellationException()
}

@UnstableApi
internal object MusicDownload {
    fun save(store: OfflineStore, q: QItem, active: () -> Boolean) {
        if (!active()) throw CancellationException()
        if (store.audio(q.id) != null) return
        val initial = Streams.get(q.id, true, active = active)
        store.saveTrack(q.id) { file ->
            var source = initial
            try {
                try {
                    transferWithAlternate(source, file, active)
                } catch (e: IOException) {
                    val code = (e as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                    if (!active() || !Net.online() || e.message == "Storage full" ||
                        (code != null && code !in setOf(403, 404, 410) && code !in 500..599)) throw e
                    source = Streams.afterCdnFailure(q.id, initial, active) ?: run {
                        val failed = initial.remote ?: throw e
                        Streams.discardRemote(q.id, failed)
                        Streams.get(q.id, true, active = active)
                    }
                    // При смене источника байты и формат могут измениться.
                    transferWithAlternate(source, file, active)
                }
            } catch (e: IOException) {
                if (e.message == "Storage full") throw e
                source.remote?.let { Streams.discardRemote(q.id, it) }
                val via = source.remote?.let { if (it.server.piped) "Piped" else "Invidious" } ?: "YouTube"
                throw DownloadIssue("transfer $via bytes=${file.length()} ${describe(e)}")
            }
            if (!active()) throw CancellationException()
            try {
                MusicFileCheck.check(file)
            } catch (e: Exception) {
                throw DownloadIssue("check bytes=${file.length()} ${describe(e)}")
            }
            if (!active() || !source.currentAccount()) throw CancellationException()
        }
        val cover = q.thumb ?: return
        if (!active() || !cover.startsWith("https://")) return
        runCatching {
            val ctx = App.instance
            val request = ImageRequest.Builder(ctx).data(Music.sized(cover, 544)).size(544).allowHardware(false).build()
            val image = runBlocking { ctx.imageLoader.execute(request) }.drawable ?: return@runCatching
            if (active()) store.saveArt(q.id) { file ->
                file.outputStream().use { image.toBitmap().compress(Bitmap.CompressFormat.JPEG, 88, it) }
            }
        }
    }

    /** Не записываем подписанные URL, Cookie, названия треков или текст ответа. */
    class DownloadIssue(detail: String) : IOException(detail)

    /** После отказа на середине файла и обновления ссылки доступна вторая AAC-дорожка того же ID.
     * Данные разных дорожек не склеиваются. Обычное воспроизведение остаётся на исходном качестве. */
    fun transferWithAlternate(r: Resolved, file: File, active: () -> Boolean) {
        try {
            transfer(r, file, active)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 403 || e.dataSpec.position <= 0 || !active() || !r.currentAccount()) throw e
            val alt = r.remote?.lowerBitrate { active() && r.currentAccount() } ?: throw e
            alt.musicRoute = r.musicRoute
            alt.musicAccountId = r.musicAccountId
            alt.fallback = r.fallback
            transfer(alt, file, active)
        }
    }

    fun describe(e: Throwable): String = when (e) {
        is DownloadIssue -> e.message.orEmpty()
        is MusicVerificationRequired -> "LOGIN_REQUIRED"
        is MusicUnavailable -> "UNAVAILABLE"
        is HttpDataSource.InvalidResponseCodeException -> "HTTP ${e.responseCode} position=${e.dataSpec.position}"
        is EOFException -> "incomplete range"
        else -> e.message?.takeIf { it in setOf("Missing length", "Storage full", "No separate audio",
            "Live or segmented source", "Invalid container", "Repeated audio header", "No playable audio sample") }
            ?: e.javaClass.simpleName
    }

    private fun transfer(r: Resolved, file: File, active: () -> Boolean) {
        val audio = r.audio ?: throw IOException("No separate audio")
        if (r.live.isNotEmpty() || audio.mpd?.contains("<SegmentTemplate") == true)
            throw IOException("Live or segmented source")
        val uri = Uri.parse(audio.url)
        val total = MusicTransport.audioSize(r, uri) ?: throw IOException("Missing length")
        if (file.usableSpace < total + 4L * 1024 * 1024) throw IOException("Storage full")
        val source = MusicTransport.musicFactory(r).createDataSource()
        val valid = { active() && r.currentAccount() }
        file.outputStream().use { out ->
            fun readRange(offset: Long, size: Int): ByteArray {
                val spec = DataSpec.Builder().setUri(uri).setPosition(offset).setLength(size.toLong()).build()
                try {
                    source.open(spec)
                    val block = ByteArray(size)
                    var count = 0
                    while (count < size) {
                        if (!valid()) throw CancellationException()
                        val n = source.read(block, count, size - count)
                        if (n <= 0) throw EOFException()
                        count += n
                    }
                    return block
                } finally {
                    source.close()
                }
            }
            copySong(total, out, valid) { offset, size ->
                try {
                    readRange(offset, size)
                } catch (e: IOException) {
                    if (!valid() || e is HttpDataSource.InvalidResponseCodeException) throw e
                    readRange(offset, size)
                }
            }
            out.fd.sync()
        }
    }
}
