package by.hradovich.ytlite

import java.util.UUID

/** Строка в автомобиле адресует позицию в конкретном списке, включая повторы одной песни. */
internal class CarPlaylist(
    page: MusicPage,
    private val playlist: Boolean,
    private val more: (MusicCursor) -> Pair<List<MusicItem>, MusicCursor?>,
) {
    val id = UUID.randomUUID().toString()
    private val cover = page.cover
    private var rows = page.sections.filter { it.list }.flatMap { it.items }.filter { it.queueId != null }
    private var cursor = page.continuation
    private val seen = HashSet<MusicCursor>()
    @Volatile var tracks = page.tracks
        private set

    data class Selection(val list: CarPlaylist, val index: Int, val tracks: List<QItem>) {
        val song get() = tracks[index]
        fun start() {
            // «Назад» с руля не должен вернуть видео, открытое до поездки.
            Queue.history.clear()
            Queue.history.addAll(tracks.subList(maxOf(0, index - 99), index))
            Queue.startMusic(tracks, tracks.drop(index + 1), shuffle = false)
        }
    }

    fun select(index: Int): Selection? {
        val current = tracks
        return if (index in current.indices) Selection(this, index, current) else null
    }

    // Чтение из браузера и продолжение очереди разделяют один курсор. Только фоновый поток.
    @Synchronized fun page(offset: Int): Pair<List<QItem>, Boolean> {
        require(offset in 0..tracks.size)
        while (offset == tracks.size && advance()) Unit
        val end = minOf(tracks.size, offset + PAGE_SIZE)
        return tracks.subList(offset, end) to (end < tracks.size || cursor != null)
    }

    @Synchronized fun after(count: Int): List<QItem> {
        while (count == tracks.size && advance()) Unit
        return tracks.drop(count)
    }

    private fun advance(): Boolean {
        val token = cursor ?: return false
        val (items, next) = more(token)
        seen += token
        cursor = next?.takeUnless { it in seen || seen.size >= 30 }
        val merged = MusicCatalog.appendTracks(rows, items.filter { it.queueId != null },
            playlist = playlist && token.region.isEmpty())
        tracks = tracks + merged.drop(rows.size).map { it.toQueue(cover) }
        rows = merged
        return true
    }

    companion object {
        const val PAGE_SIZE = 80
    }
}

internal fun <T> List<T>.carPage(page: Int, size: Int): List<T> {
    if (page < 0 || size <= 0) return emptyList()
    val from = page.toLong() * size
    if (from >= this.size) return emptyList()
    return subList(from.toInt(), minOf(from + size, this.size.toLong()).toInt())
}
