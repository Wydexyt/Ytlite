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

    fun byArtist(artist: String, results: List<MusicItem>? = null): List<MusicItem> {
        val name = RecordingNames.normalize(artist)
        if (name.isBlank()) return emptyList()
        cache[name]?.let { return it }
        val candidates = results ?: search(artist)
        val titles = listOf("$name all songs", "all $name songs", "$name discography", "$name все песни",
            "$name playlist", name)
        val sources = candidates.filter { it.type == MusicItem.Type.PLAYLIST && it.id.startsWith("VLPL") }
        val source = titles.firstNotNullOfOrNull { title ->
            sources.firstOrNull { RecordingNames.normalize(it.title) == title }
        }
        val tracks = source?.let { playlist(it.id) }.orEmpty().filter {
            // У серых клипов тоже бывает ID, но нет ни типа аудиозаписи, ни колонки альбома.
            it.type == MusicItem.Type.SONG && RecordingNames.normalize(it.artist) == name &&
                (it.videoType == "MUSIC_VIDEO_TYPE_ATV" ||
                    (!it.playable && it.subtitle.split(" • ").size >= 3))
        }.sortedByDescending { it.playable }
        if (cache.size >= 16) cache.remove(cache.keys.first())
        cache[name] = tracks
        return tracks
    }

    fun forArtistPage(id: String, name: String): List<MusicItem> {
        if (name.isBlank()) return emptyList()
        val results = search(name)
        if (results.none { it.type == MusicItem.Type.ARTIST && it.id == id }) return emptyList()
        return byArtist(name, results)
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
