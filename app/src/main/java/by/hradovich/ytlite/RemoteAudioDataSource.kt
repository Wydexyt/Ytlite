package by.hradovich.ytlite

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.EOFException

/** Для Media3 это один файл. Сервер получает только запросы с обеими границами Range. */
@UnstableApi
internal class RemoteAudioDataSource(
    private val upstream: DataSource,
    private val total: Long,
) : DataSource by upstream {
    private var chunks: AudioChunks? = null
    private var uri: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val stream = AudioChunks(total, dataSpec.position, dataSpec.length, upstream) { offset, size ->
            if (offset > 0) upstream.close()
            upstream.open(dataSpec.subrange(offset, size))
        }
        chunks = stream
        return stream.length
    }

    override fun getUri(): Uri? = upstream.uri ?: uri

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(chunks).read(buffer, offset, length)

    override fun close() {
        chunks = null
        uri = null
        upstream.close()
    }
}

@UnstableApi
internal class AudioChunks(
    total: Long, position: Long, requested: Long,
    private val upstream: DataReader,
    private val openRange: (offset: Long, size: Long) -> Unit,
) : DataReader {
    private val window = 256 * 1024L
    val length: Long
    private var consumed = 0L
    private var left = 0

    init {
        if (position > total) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        length = if (requested == C.LENGTH_UNSET.toLong()) total - position else minOf(total - position, requested)
        if (length > 0) openNext()
    }

    private fun openNext() {
        val size = minOf(window, length - consumed)
        openRange(consumed, size)
        left = size.toInt()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (consumed == this.length) return C.RESULT_END_OF_INPUT
        if (left == 0) openNext()
        val n = upstream.read(buffer, offset, minOf(length, left))
        if (n == C.RESULT_END_OF_INPUT) throw EOFException("Incomplete audio range")
        consumed += n
        left -= n
        return n
    }
}
