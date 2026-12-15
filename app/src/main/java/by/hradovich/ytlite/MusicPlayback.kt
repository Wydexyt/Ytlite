package by.hradovich.ytlite

/** Серые строки проверяются только при явном выборе. В очередь попадает проверенный ID. */
internal object MusicPlayback {
    private val videoId = Regex("[A-Za-z0-9_-]{11}")

    fun resolve(
        item: MusicItem,
        search: (String) -> List<MusicItem>,
        probe: (String) -> Boolean,
    ): MusicItem? {
        require(item.type == MusicItem.Type.SONG)
        val original = item.id.ifBlank { item.unavailableId }
        if (videoId.matches(original) && probe(original)) {
            return MusicItem(item.type, original, item.title, item.subtitle, item.thumb,
                liked = item.liked, videoType = item.videoType)
        }
        // Без исполнителя и длительности безопасно попробовать только исходный ID.
        val fields = item.subtitle.split('•').map(String::trim)
        val duration = SpotifyMatch.parseDuration(fields.last()) ?: return null
        val artist = item.artist
        if (item.isVideo || artist.isBlank() || duration <= 0 || SpotifyMatch.parseDuration(artist) != null) return null
        val album = fields.dropLast(1).dropWhile { it != artist }.getOrNull(1).orEmpty()
        val entry = SpotifyEntry(SpotifyKind.TRACK, item.title, artist, album, duration)
        val tried = mutableSetOf(original)
        for (title in RecordingNames.titles(item.title).drop(1).ifEmpty { listOf(item.title) }.asReversed()) {
            val candidates = search("$artist $title").filter {
                it.videoType == "MUSIC_VIDEO_TYPE_ATV" && videoId.matches(it.id) && it.id !in tried &&
                    SpotifyMatch.parseDuration(it.subtitle.substringAfterLast('•').trim()) != null
            }
            for (match in SpotifyMatch.rank(entry, candidates)) {
                if (!match.confident || !tried.add(match.item.id)) continue
                if (probe(match.item.id)) return match.item
                if (tried.size >= 4) return null
            }
        }
        return null
    }
}
