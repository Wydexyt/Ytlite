package by.hradovich.ytlite

import android.media.MediaExtractor
import android.media.MediaFormat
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
        if (start == 0L && String(data, 4, 4, Charsets.US_ASCII) != "ftyp" &&
            !data.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())))
            throw IOException("Invalid container")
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
            try {
                transfer(initial, file, active)
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (!active() || e.responseCode !in setOf(403, 404, 410)) throw e
                val backup = Streams.afterCdnFailure(q.id, initial, active) ?: run {
                    Streams.discardRemote(q.id, initial.remote ?: throw e)
                    Streams.get(q.id, true, active = active)
                }
                // Новый источник может использовать другой формат. Перезаписываем временный файл.
                transfer(backup, file, active)
            }
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                if (extractor.trackCount != 1 ||
                    extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") != true)
                    throw IOException("Not an audio file")
                extractor.selectTrack(0)
                if (extractor.sampleTime < 0) throw IOException("No audio samples")
            } finally {
                extractor.release()
            }
            if (!active()) throw CancellationException()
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
            copySong(total, out, valid) { offset, size ->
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
                    block
                } finally {
                    source.close()
                }
            }
            out.fd.sync()
        }
    }
}
