package by.hradovich.ytlite

object MusicCatalog {
    /** Для продолжений и дискографии ключом служит ID записи, в том числе у серой строки.
     * Разные версии с одинаковым названием сохраняются. */
    fun appendTracks(current: List<MusicItem>, extra: List<MusicItem>, playlist: Boolean = false): List<MusicItem> {
        val result = current.toMutableList()
        val positions = HashMap<String, Int>()
        fun key(song: MusicItem) = if (playlist && song.playlistEntryId.isNotBlank()) "entry:${song.playlistEntryId}"
            else song.queueId ?: "row:${song.title}\n${song.subtitle}"
        current.forEachIndexed { index, song -> positions.putIfAbsent(key(song), index) }
        for (song in extra) {
            if (song.type != MusicItem.Type.SONG) continue
            val index = positions.putIfAbsent(key(song), result.size)
            if (index == null) result.add(song)
            else if (!result[index].playable && song.playable) result[index] = song
        }
        return result
    }

    fun artistSections(sections: List<MusicSection>, extra: List<MusicItem>, title: String): List<MusicSection> {
        val index = sections.indexOfFirst { it.isTrackList() }
        val first = sections.getOrNull(index)?.items.orEmpty()
        val songs = appendTracks(emptyList(), first + extra)
        if (songs.isEmpty()) return sections
        val all = MusicSection(title, songs, list = true)
        return sections.toMutableList().apply {
            if (index < 0) add(0, all) else set(index, all)
        }
    }

    /** Добавляет гостевые позиции, сохраняя порядок и метаданные ответа аккаунта. */
    fun merge(
        primary: List<MusicSection>,
        extra: List<MusicSection>,
        album: Boolean = false,
    ): List<MusicSection> {
        val result = primary.toMutableList()
        // Если в другом каталоге есть открытая версия того же ID, не оставляем её серой.
        if (!album && extra.isNotEmpty()) {
            val available = extra.flatMap { it.items }.filter { it.playable }.associateBy { it.id }
            primary.forEachIndexed { index, section ->
                if (section.items.any { !it.playable && it.queueId in available }) {
                    result[index] = section.withItems(section.items.map { item ->
                        if (item.playable) item else available[item.queueId] ?: item
                    })
                }
            }
        }
        val seen = primary.flatMapTo(mutableSetOf()) { section -> section.items.mapNotNull { it.key() } }
        val primaryTracks = if (album) primary.indexOfFirst { it.isTrackList() } else -1
        val extraTracks = if (primaryTracks >= 0) extra.indexOfFirst { it.isTrackList() } else -1

        if (extraTracks >= 0) {
            val section = primary[primaryTracks]
            result[primaryTracks] = section.withItems(mergeTracks(section.items, extra[extraTracks].items, seen))
        }

        extra.forEachIndexed { index, section ->
            if (index == extraTracks) return@forEachIndexed
            val items = section.items.filter { seen.accept(it) }
            if (items.isEmpty()) return@forEachIndexed
            val matching = result.indexOfFirst { it.title == section.title && it.list == section.list }
            if (matching == -1) {
                result += section.withItems(items)
            } else {
                val target = result[matching]
                result[matching] = target.withItems(target.items + items)
            }
        }
        return result
    }

    private fun mergeTracks(
        primary: List<MusicItem>,
        extra: List<MusicItem>,
        seen: MutableSet<Pair<MusicItem.Type, String>>,
    ): List<MusicItem> {
        val tracks = primary.toMutableList()
        val positionsByKey = mutableMapOf<Pair<MusicItem.Type, String>, Int>()
        primary.forEachIndexed { index, item -> item.key()?.let { positionsByKey.putIfAbsent(it, index) } }
        val primaryByTitle = primary.indices.groupBy { primary[it].trackTitle() }
        val extraByTitle = extra.groupingBy { it.trackTitle() }.eachCount()

        val matches = extra.map { item ->
            item.key()?.let { positionsByKey[it] } ?: item.trackTitle()?.let { title ->
                val position = primaryByTitle[title]?.singleOrNull()
                position?.takeIf {
                    extraByTitle[title] == 1 && (primary[it].queueId == null || item.queueId == null)
                }
            }
        }
        matches.forEachIndexed { index, position ->
            if (position == null) return@forEachIndexed
            val item = extra[index]
            val key = item.key()
            val original = tracks[position]
            if (original.id.isBlank() && !item.isVideo &&
                ((key != null && (original.key() == key || seen.add(key))) ||
                    (key == null && original.unavailableId.isBlank() && item.unavailableId.isNotBlank()))) {
                tracks[position] = MusicItem(
                    original.type, item.id, original.title, original.subtitle.ifBlank { item.subtitle },
                    original.thumb ?: item.thumb, original.playlistId ?: item.playlistId, original.liked,
                    item.videoType, item.unavailableId,
                )
            }
        }

        // У отсутствующего трека ближайшее совпадение справа задаёт место вставки.
        // Если совпадения противоречат порядку аккаунта, сохраняем порядок аккаунта.
        val nextMatches = arrayOfNulls<Int>(extra.size)
        var nextMatch: Int? = null
        for (index in extra.indices.reversed()) {
            nextMatches[index] = nextMatch
            matches[index]?.let { nextMatch = it }
        }

        val insertions = mutableMapOf<Int, MutableList<MusicItem>>()
        var previousMatch = -1
        var previousInsertion = 0
        extra.forEachIndexed { index, item ->
            val match = matches[index]
            if (match != null) {
                previousMatch = maxOf(previousMatch, match)
            } else if (seen.accept(item)) {
                val before = nextMatches[index]?.takeIf { it > previousMatch }
                    ?: if (previousMatch >= 0) previousMatch + 1 else tracks.size
                previousInsertion = maxOf(before, previousInsertion)
                insertions.getOrPut(previousInsertion) { mutableListOf() } += item
            }
        }
        return buildList {
            tracks.forEachIndexed { index, item ->
                insertions[index]?.let { addAll(it) }
                add(item)
            }
            insertions[tracks.size]?.let { addAll(it) }
        }
    }

    private fun MusicSection.isTrackList() = list && items.any { it.type == MusicItem.Type.SONG }

    private fun MusicSection.withItems(items: List<MusicItem>) =
        MusicSection(title, items, list, moreId, continuation)

    private fun MusicItem.trackTitle(): String? =
        title.trim().lowercase().takeIf { type == MusicItem.Type.SONG && it.isNotBlank() }

    private fun MusicItem.key(): Pair<MusicItem.Type, String>? =
        (id.takeIf { it.isNotBlank() } ?: queueId)?.let { type to it }

    private fun MutableSet<Pair<MusicItem.Type, String>>.accept(item: MusicItem): Boolean =
        item.key()?.let { add(it) } ?: item.title.isNotBlank()
}
