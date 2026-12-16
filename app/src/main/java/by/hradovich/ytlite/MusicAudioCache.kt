package by.hradovich.ytlite

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.TreeMap

/** Записывает только пришедшие в плеер байты. Незавершённый файл принадлежит одному источнику. */
internal class MusicAudioCache(private val dir: File, limitBytes: Long) {
    @Volatile var limit: Long = limitBytes
        private set
    private var current: Capture? = null

    private fun path(id: String) = File(dir, "$id.audio")

    fun audio(id: String, touch: Boolean = false): File? {
        if (limit == 0L || !MusicPlayback.videoId.matches(id)) return null
        val file = path(id).takeIf { it.isFile && it.length() > 0L } ?: return null
        if (touch) file.setLastModified(System.currentTimeMillis())
        return file
    }

    private fun completed() = dir.listFiles().orEmpty().filter {
        it.extension == "audio" && MusicPlayback.videoId.matches(it.nameWithoutExtension)
    }

    fun bytes() = completed().sumOf { it.length() }

    @Synchronized fun configure(bytes: Long, clear: Boolean = false) {
        require(bytes >= 0)
        limit = bytes
        if (clear || bytes == 0L || (current?.size ?: 0) > bytes) {
            current?.abort()
            current = null
            File(dir, "playing.part").delete()
        }
        trim(if (clear) 0 else bytes)
    }

    private fun trim(max: Long) {
        val files = completed().sortedBy { it.lastModified() }
        var used = files.sumOf { it.length() }
        for (f in files) {
            if (used <= max) break
            val n = f.length()
            if (f.delete()) used -= n
        }
    }

    /** Перенос в постоянные загрузки до обращения к каталогу, в том числе в авиарежиме. */
    @Synchronized fun pin(id: String, store: OfflineStore): Boolean {
        if (store.audio(id) != null) return true
        val file = audio(id) ?: return false
        store.adopt(id, file)
        return true
    }

    @Synchronized fun begin(id: String, size: Long, keep: () -> Boolean): Capture? {
        current?.abort()
        current = null
        if (!MusicPlayback.videoId.matches(id) || size !in 8..limit || audio(id) != null) return null
        return Capture(id, size, keep).also { current = it }
    }

    inner class Capture(private val id: String, val size: Long, private val keep: () -> Boolean) {
        private val part = File(dir, "playing.part")
        private val spans = TreeMap<Long, Long>()
        private var writer: RandomAccessFile? = null
        private var started = false
        private var done = false

        private fun open(): RandomAccessFile {
            writer?.let { return it }
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException()
            if (!started) {
                part.delete()
                trim(limit - size)
                if (dir.usableSpace < size + 32L * 1024 * 1024) throw IOException()
            } else if (!part.isFile) throw IOException()
            return RandomAccessFile(part, "rw").also {
                writer = it
                if (!started) it.setLength(0)
                started = true
            }
        }

        // DASH может читать заголовок, индекс и фрагменты разными запросами, включая перемотку.
        fun record(position: Long, data: ByteArray, offset: Int, length: Int) = synchronized(this@MusicAudioCache) {
            if (done || current !== this || length <= 0) return@synchronized
            try {
                if (position < 0 || position > size - length) throw IOException()
                val out = open()
                if (out.filePointer != position) out.seek(position)
                out.write(data, offset, length)
                var start = position
                var end = position + length
                val prev = spans.floorEntry(start)
                if (prev != null && prev.value >= start) {
                    start = prev.key
                    end = maxOf(end, prev.value)
                }
                var next = spans.ceilingEntry(start)
                while (next != null && next.key <= end) {
                    end = maxOf(end, next.value)
                    spans.remove(next.key)
                    next = spans.ceilingEntry(start)
                }
                spans[start] = end
                if (start == 0L && end == size) {
                    if (!keep() || out.length() != size) throw IOException()
                    out.seek(0)
                    val head = ByteArray(8)
                    out.readFully(head)
                    if (!audioHeader(head)) throw IOException()
                    close()
                    Files.move(part.toPath(), path(id).toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                    done = true
                }
            } catch (_: Exception) {
                // Отказ дискового кэша не должен останавливать плеер.
                abort()
            }
        }

        fun close() = synchronized(this@MusicAudioCache) {
            runCatching { writer?.close() }
            writer = null
        }

        internal fun abort() {
            if (done) return
            done = true
            close()
            if (started) part.delete()
        }
    }
}

internal fun audioHeader(data: ByteArray) = data.size >= 8 &&
    (String(data, 4, 4, Charsets.US_ASCII) == "ftyp" ||
        data.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())))
