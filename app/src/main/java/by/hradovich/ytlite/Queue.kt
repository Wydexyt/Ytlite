package by.hradovich.ytlite

/** Элемент очереди: видео или музыкальный трек. */
data class QItem(
    val id: String,
    val title: String,
    val channel: String,
    val thumb: String?,
    val music: Boolean = false,
    val offline: Boolean = false,
) {
    companion object {
        fun of(v: Video, music: Boolean = false) = QItem(v.id, v.title, v.channel, v.thumb, music)
    }
}

/**
 * Общая очередь воспроизведения для видео и музыки. Одна на всё приложение (экраны и сервис в одном процессе),
 * все вызовы — из главного потока.
 */
object Queue {
    private data class Entry(val item: QItem, val automaticMusic: Boolean = false)

    private val entries = ArrayList<Entry>()
    val items: List<QItem> = object : AbstractList<QItem>() {
        override val size get() = entries.size
        override fun get(index: Int) = entries[index].item
    }

    /** Сыгранное в этой сессии — для «Назад» и чтобы автовоспроизведение не повторялось. */
    val history = ArrayList<QItem>()

    /** Исходный список (альбом, плейлист) — для «повторять всё» и отмены перемешивания. */
    var source: List<QItem> = emptyList()
        private set

    var shuffled = false
        private set

    /** Позволяет отбрасывать результаты загрузки радио после смены или очистки очереди. */
    var musicSession = 0L
        private set

    /** upcoming уже упорядочен вызывающим кодом, который выбирает первый трек. */
    fun startMusic(source: List<QItem>, upcoming: List<QItem>, shuffle: Boolean) {
        musicSession++
        this.source = source.toList()
        shuffled = shuffle
        val next = upcoming.map { Entry(it, automaticMusic = true) }
        entries.clear()
        entries += next
        changed()
    }

    fun addRadio(list: List<QItem>) {
        val pendingIds = items.map { it.id }.toMutableSet()
        val additions = list.filter { pendingIds.add(it.id) }
        if (additions.isEmpty()) return
        entries += additions.map { Entry(it, automaticMusic = true) }
        changed()
    }

    /** Только добавленные строки текущей сессии, включая намеренные повторы одной записи. */
    fun extendMusic(session: Long, tracks: List<QItem>) {
        if (session != musicSession || source.isEmpty() || tracks.isEmpty()) return
        source = source + tracks
        entries += (if (shuffled) tracks.shuffled() else tracks).map { Entry(it, automaticMusic = true) }
        changed()
    }

    fun leaveMusic() {
        musicSession++
        entries.removeAll { it.automaticMusic }
        source = emptyList()
        shuffled = false
        history.removeAll { it.music }
        changed()
    }

    fun endSession() {
        musicSession++
        entries.clear()
        source = emptyList()
        shuffled = false
        history.clear()
        changed()
    }

    fun setShuffle(on: Boolean) {
        shuffled = on
        val indices = entries.indices.filter { entries[it].automaticMusic }
        val automatic = indices.map { entries[it] }
        val reordered = if (on) automatic.shuffled() else {
            val order = source.withIndex().associate { it.value.id to it.index }
            automatic.sortedBy { order[it.item.id] ?: Int.MAX_VALUE }
        }
        indices.forEachIndexed { index, position -> entries[position] = reordered[index] }
        changed()
    }

    private val listeners = ArrayList<() -> Unit>()

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    private fun changed() = listeners.toList().forEach { it() }

    fun addLast(q: QItem) {
        entries.removeAll { it.item.id == q.id }
        entries += Entry(q)
        changed()
    }

    fun addNext(q: QItem, automaticMusic: Boolean = false) {
        entries.removeAll { it.item.id == q.id }
        entries.add(0, Entry(q, automaticMusic))
        changed()
    }

    fun addAll(list: List<QItem>) {
        val ids = list.map { it.id }.toSet()
        val additions = list.map { Entry(it) }
        entries.removeAll { it.item.id in ids }
        entries += additions
        changed()
    }

    fun replace(list: List<QItem>) {
        musicSession++
        val additions = list.map { Entry(it) }
        entries.clear()
        entries += additions
        changed()
    }

    fun removeAt(i: Int) {
        if (i in entries.indices) entries.removeAt(i)
        changed()
    }

    fun move(from: Int, to: Int) {
        if (from !in entries.indices || to !in entries.indices) return
        entries.add(to, entries.removeAt(from))
        changed()
    }

    fun clear() {
        musicSession++
        entries.clear()
        source = emptyList()
        shuffled = false
        changed()
    }

    fun poll(): QItem? = entries.removeFirstOrNull()?.item?.also { changed() }

    /** После отказа не запускаем видео, радио или повтор всего недоступного списка. */
    fun pollMusic(session: Long): QItem? =
        if (session == musicSession && items.firstOrNull()?.music == true) poll() else null

    fun played(q: QItem) {
        val last = history.lastOrNull()
        if (last?.id == q.id && last.music == q.music) return
        history.removeAll { it.id == q.id && it.music == q.music }
        history += q
        if (history.size > 100) history.removeAt(0)
    }
}
