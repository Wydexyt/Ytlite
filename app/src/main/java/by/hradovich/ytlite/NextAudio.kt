package by.hradovich.ytlite

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.util.concurrent.Executor

/** Только один кандидат. Очередь принадлежит главному потоку, фоновая задача её не меняет. */
internal class NextAudio(
    private val executor: Executor,
    private val load: (String, () -> Boolean) -> Pair<Resolved, ByteArray>?,
) {
    private class Job(val id: String, val session: Long) {
        @Volatile var ready: Pair<Resolved, ByteArray>? = null
    }

    @Volatile private var job: Job? = null

    fun clear() { job = null }

    fun schedule(id: String, session: Long, playing: Boolean = true) {
        val old = job
        if (old?.id == id && old.session == session) return
        if (!playing) {
            clear()
            return
        }
        val target = Job(id, session)
        job = target
        executor.execute {
            if (job !== target) return@execute
            // Ошибка подготовки не пропускает песню. Обычный запуск попробует ещё раз.
            val result = try { load(id) { job === target } } catch (_: Exception) { null }
            if (job === target) target.ready = result
        }
    }

    /** Совпадения ID недостаточно: при обновлении ссылки формат и байты могут измениться. */
    fun take(id: String, session: Long, source: Resolved): ByteArray? {
        val target = job ?: return null
        if (target.id != id || target.session != session) return null
        clear()
        return target.ready?.takeIf { it.first === source }?.second
    }

    companion object {
        const val LIMIT = 256 * 1024
    }
}

/** Храним только полностью прочитанный начальный диапазон. */
@UnstableApi
internal fun DataSource.readStart(uri: Uri, total: Long?, active: () -> Boolean): ByteArray? {
    val size = minOf(NextAudio.LIMIT.toLong(), total ?: Long.MAX_VALUE)
    if (size <= 0 || !active()) return null
    try {
        open(DataSpec.Builder().setUri(uri).setLength(size).build())
        val bytes = ByteArray(size.toInt())
        var count = 0
        while (count < bytes.size) {
            if (!active()) return null
            val n = read(bytes, count, bytes.size - count)
            if (n <= 0) return null
            count += n
        }
        return bytes
    } finally {
        close()
    }
}

/** Начало файла из памяти. Первое обращение к сети — с первого недостающего байта. */
@UnstableApi
internal class PrefixReader(
    private val bytes: ByteArray, private val position: Int, private val length: Long,
    private val upstream: DataReader, private val connect: (Long) -> Unit,
) : DataReader {
    private var offset = 0L
    private var connected = false

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val remaining = if (this.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else this.length - this.offset
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val count = minOf(length.toLong(), remaining).toInt()
        val cached = bytes.size - position - this.offset
        if (cached > 0) {
            val n = minOf(count, cached.toInt())
            val start = position + this.offset.toInt()
            bytes.copyInto(buffer, offset, start, start + n)
            this.offset += n
            return n
        }
        if (!connected) {
            connect(this.offset)
            connected = true
        }
        val n = upstream.read(buffer, offset, count)
        if (n > 0) this.offset += n
        return n
    }
}

/** Снаружи ResolvingDataSource, пока смещения DASH ещё не перенесены в URL. */
@UnstableApi
internal class PrefixDataSource(
    private val upstream: DataSource, private val uri: Uri, private val bytes: ByteArray, private val total: Long?,
) : DataSource by upstream {
    private var reader: PrefixReader? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri != uri || dataSpec.position >= bytes.size) {
            opened = true
            return upstream.open(dataSpec)
        }
        val length = when {
            total == null -> dataSpec.length
            dataSpec.length == C.LENGTH_UNSET.toLong() -> total - dataSpec.position
            else -> minOf(dataSpec.length, total - dataSpec.position)
        }
        reader = PrefixReader(bytes, dataSpec.position.toInt(), length, upstream) { offset ->
            opened = true
            upstream.open(dataSpec.subrange(offset))
        }
        return length
    }

    override fun getUri(): Uri? = if (opened) upstream.uri else if (reader != null) uri else null

    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        (reader ?: upstream).read(buffer, offset, length)

    override fun close() {
        reader = null
        if (opened) {
            opened = false
            upstream.close()
        }
    }
}
