package by.hradovich.ytlite

import java.text.Normalizer
import java.util.Locale

internal object RecordingNames {
    private val latinMarks = Regex("(?<=\\p{IsLatin})\\p{M}+")
    private val apostrophes = Regex("['’ʼ]")
    private val nonWords = Regex("[^\\p{L}\\p{N}]+")
    private val dash = Regex("\\s+[-–—]\\s+")
    private val latin = Regex("\\p{IsLatin}")
    private val otherScript = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsCyrillic}]")
    private val version = Regex(
        "(?:^| )(?:live|version|edit|remix|mix|demo|cover|acoustic|karaoke|instrumental|remaster(?:ed)?|" +
            "лайв|версия|кавер|ремикс|караоке|инструментал|концерт)(?: |$)",
    )

    fun normalize(value: String): String {
        val decomposed = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
        return Normalizer.normalize(decomposed.replace(latinMarks, ""), Normalizer.Form.NFC)
            .replace('ё', 'е')
            .replace(apostrophes, "")
            .replace(nonWords, " ")
            .trim()
    }

    // «ロックスター - ROCKSTAR» содержит два названия. «Song - Another Song» — нет.
    fun titles(value: String): List<String> {
        val full = normalize(value)
        val halves = value.split(dash)
        if (halves.size != 2 || halves.none { otherScript.containsMatchIn(it) && !latin.containsMatchIn(it) } ||
            halves.none { latin.containsMatchIn(it) && !otherScript.containsMatchIn(it) }) return listOf(full)
        val names = halves.map(::normalize)
        if (names.any { it.isBlank() || version.containsMatchIn(it) }) return listOf(full)
        return listOf(full) + names
    }

    fun bilingualMatch(a: String, b: String): Boolean {
        val left = titles(a)
        val right = titles(b)
        if (left.size > 1 && right.size > 1) return left.drop(1).toSet() == right.drop(1).toSet()
        return left.any { it.isNotEmpty() && it in right }
    }

    fun matchesQuery(query: String, item: MusicItem): Boolean {
        val name = normalize(item.artist)
        if (name.isBlank()) return false
        val q = normalize(query)
        return titles(item.title).any { q == "$name $it" || q == "$it $name" }
    }
}

/** Источник — только результаты анонимного поиска. Из личных списков ID сюда не передаются. */
internal class MusicRecordings(
    private val search: (String) -> List<MusicItem>,
    private val playlist: (String) -> List<MusicItem>,
) {
    // Кэш живёт только на протяжении одного поиска или прохода по файлу.
    private val cache = LinkedHashMap<String, List<MusicItem>>()

    fun byArtist(artist: String, results: List<MusicItem>? = null, pageTitle: String? = null): List<MusicItem> {
        val name = RecordingNames.normalize(artist)
        if (name.isBlank()) return emptyList()
        val full = pageTitle != null
        if (!full) cache[name]?.let { return it }
        val candidates = results ?: search(artist)
        val names = setOf(name, RecordingNames.normalize(pageTitle.orEmpty())).filter { it.isNotBlank() }
        val titles = names.flatMap { listOf("$it all songs", "all $it songs", "$it discography", "$it все песни",
            "$it playlist", it) }
        val separator = Regex("""\s*(?:,|&|×|\s+(?:feat\.?|ft\.?|и|and)\s+)\s*""", RegexOption.IGNORE_CASE)
        fun credited(value: String) = RecordingNames.normalize(value) in names ||
            (full && value.split(separator).any { RecordingNames.normalize(it) in names })
        val sources = candidates.filter { it.type == MusicItem.Type.PLAYLIST && it.id.startsWith("VLPL") }
        val selected = titles.mapNotNull { title ->
            sources.firstOrNull { RecordingNames.normalize(it.title) == title }
        }.distinctBy { it.id }.take(if (full) 3 else 1)
        val tracks = selected.flatMap { source ->
            if (full) runCatching { playlist(source.id) }.getOrDefault(emptyList()) else playlist(source.id)
        }.filter {
            // У серых клипов тоже бывает ID, но нет ни типа аудиозаписи, ни колонки альбома.
            it.type == MusicItem.Type.SONG && credited(it.artist) &&
                (it.videoType == "MUSIC_VIDEO_TYPE_ATV" ||
                    (!it.playable && !it.isVideo && it.subtitle.split(" • ").size >= 3))
        }
        if (full) return MusicCatalog.appendTracks(emptyList(), tracks)
        if (cache.size >= 16) cache.remove(cache.keys.first())
        return tracks.sortedByDescending { it.playable }.also { cache[name] = it }
    }

    fun forArtistPage(id: String, name: String, alias: String = ""): List<MusicItem> {
        for (query in listOf(name, alias).filter { it.isNotBlank() }.distinctBy(RecordingNames::normalize)) {
            val results = search(query)
            val artist = results.firstOrNull { it.type == MusicItem.Type.ARTIST && it.id == id } ?: continue
            val tracks = byArtist(artist.title, results, pageTitle = alias)
            if (tracks.isNotEmpty()) return tracks
            return byArtist(artist.title, search("${artist.title} all songs"), pageTitle = alias)
        }
        return emptyList()
    }

    fun forQuery(query: String): List<MusicItem> {
        val q = RecordingNames.normalize(query)
        if (q.isEmpty()) return emptyList()
        val results = search(query)
        val artist = results.firstOrNull {
            val name = RecordingNames.normalize(it.title)
            it.type == MusicItem.Type.ARTIST && name.isNotEmpty() &&
                (q == name || q.startsWith("$name ") || q.endsWith(" $name"))
        } ?: return emptyList()
        val name = RecordingNames.normalize(artist.title)
        if (q == name) return byArtist(artist.title, results)
        return byArtist(artist.title).filter { RecordingNames.matchesQuery(q, it) }
    }
}
