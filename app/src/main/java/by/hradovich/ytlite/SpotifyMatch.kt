package by.hradovich.ytlite

import kotlin.math.abs
import by.hradovich.ytlite.RecordingNames.normalize

data class SpotifyCandidate(val item: MusicItem, val confident: Boolean)

object SpotifyMatch {
    private val typeLabels = setOf(
        "song", "track", "песня", "композиция", "трек", "album", "альбом", "single", "сингл", "ep",
    )
    private val videoLabels = setOf("video", "music video", "видео", "клип", "музыкальное видео")
    private val duration = Regex("(?:(\\d{1,5}):)?(\\d{1,5}):([0-5]\\d)")
    private val releaseYear = Regex("(?:18|19|20)\\d{2}")
    private val artistSeparator = Regex("\\s*[,;]\\s*|\\s+(?:[&+/×]|and|и|feat\\.?|ft\\.?)\\s+", RegexOption.IGNORE_CASE)
    private val bracket = Regex("\\(([^()]*)\\)|\\[([^\\[\\]]*)\\]")
    private val dash = Regex("\\s+[-–—]\\s+")
    private val featuring = Regex("^(?:feat|ft|featuring) ")
    private val versions = listOf(
        Regex("live|concert|unplugged|лайв|концерт\\p{L}*|(?:в )?живую"),
        Regex("remix\\p{L}*|mix|ремикс\\p{L}*|микс"),
        Regex("cover\\p{L}*|tribute|кавер\\p{L}*|трибьют"),
        Regex("acoustic|акустическ\\p{L}*|акустика"),
        Regex("instrumental|karaoke|инструментальн\\p{L}*|караоке|минусовка"),
        Regex("remaster\\p{L}*|ремастер\\p{L}*"),
        Regex("demo|демо|демоверсия"),
        Regex("sped up|speed up|ускоренн\\p{L}*"),
        Regex("slowed|замедленн\\p{L}*"),
        Regex("nightcore|найткор"),
        Regex("radio edit|radio version|радиоверсия|радио версия"),
        Regex("extended|расширенн\\p{L}*"),
        Regex("rerecorded|re recorded|taylors version|перезапис\\p{L}*"),
        Regex("clean|цензур\\p{L}*"),
        Regex("explicit|uncensored|без цензуры"),
        Regex("mono|моно"),
        Regex("stereo|стерео"),
        Regex("alternate take|alternate version|alternative version|альтернативн\\p{L}* версия"),
    ).map { words(it.pattern) }
    private val inlineVersion = Regex("${words("live (?:at|from|in)|концерт (?:в|на)").pattern}.*$")
    private val qualifier = words("version|edit|edition|recording|версия|издание|запись")

    private val instructional = words(
        "tutorial|how to play|lesson|sheet music|play along|урок|как сыграть|ноты|туториал|reaction|reacts|реакция",
    )
    private fun instructional(title: String) = instructional.containsMatchIn(normalize(title))

    internal fun searchWithGuestFallback(
        entry: SpotifyEntry,
        primary: () -> List<MusicItem>,
        guest: (() -> List<MusicItem>)? = null,
        alwaysSearchGuest: Boolean = false,
        editedQuery: Boolean = false,
        includeUnavailable: Boolean = false,
    ): List<SpotifyCandidate> {
        fun select(items: List<MusicItem>) = rank(entry, items, editedQuery, includeUnavailable)
        val initial = try {
            primary()
        } catch (failure: Exception) {
            if (guest == null) throw failure
            return select(guest())
        }
        val ranked = select(initial)
        if (guest == null || (!alwaysSearchGuest && ranked.any { it.confident })) return ranked
        val extra = try {
            guest()
        } catch (_: Exception) {
            return ranked
        }
        return select(initial + extra)
    }

    fun rank(entry: SpotifyEntry, candidates: List<MusicItem>, editedQuery: Boolean = false,
             includeUnavailable: Boolean = false): List<SpotifyCandidate> {
        val type = when (entry.kind) {
            SpotifyKind.TRACK -> MusicItem.Type.SONG
            SpotifyKind.ALBUM -> MusicItem.Type.ALBUM
            SpotifyKind.ARTIST -> MusicItem.Type.ARTIST
        }
        val title = parseTitle(entry.title, track = entry.kind == SpotifyKind.TRACK)
        val artists = entry.artist.split(';').map(::normalize).filter(String::isNotEmpty)
        val album = parseTitle(entry.album)
        val ranked = candidates.asSequence()
            .filter { it.type == type && (it.id.isNotBlank() ||
                (includeUnavailable && type == MusicItem.Type.SONG && !editedQuery)) }
            .filterNot { entry.kind == SpotifyKind.TRACK && !instructional(entry.title) && instructional(it.title) }
            .mapNotNull { score(entry, title, artists, album, it, editedQuery) }
            .filter { it.item.id.isNotBlank() || it.confident }
            .sortedWith(compareByDescending<Match> { it.item.id.isNotBlank() }
                .thenByDescending { it.confident }.thenByDescending { it.score })
            .distinctBy { it.item.id }
            .toList()
        val best = ranked.firstOrNull()
        val ambiguous = best?.confident == true && ranked.drop(1).any {
            it.item.id.isNotBlank() && it.confident && best.score - it.score <= 10 &&
                (entry.kind != SpotifyKind.TRACK || best.differsFrom(it))
        }
        return ranked.map { SpotifyCandidate(it.item, it.item.id.isNotBlank() && it.confident && !ambiguous) }
    }

    private data class Title(val full: String, val base: String, val versions: Set<Int>)

    private data class Match(
        val item: MusicItem,
        val score: Int,
        val confident: Boolean,
        val album: String = "",
        val durationMs: Long? = null,
    ) {
        fun differsFrom(other: Match): Boolean =
            (album.isNotEmpty() && other.album.isNotEmpty() && album != other.album) ||
                (durationMs != null && other.durationMs != null && abs(durationMs - other.durationMs) > 4_000)
    }

    private fun score(
        entry: SpotifyEntry,
        expected: Title,
        artists: List<String>,
        album: Title,
        item: MusicItem,
        editedQuery: Boolean,
    ): Match? {
        val track = entry.kind == SpotifyKind.TRACK
        val title = parseTitle(item.title, track)
        val exactTitle = expected.full.isNotEmpty() && (expected.full == title.full ||
            (track && RecordingNames.bilingualMatch(entry.title, item.title)))
        if (track && !editedQuery && !exactTitle) return null
        val titleScore = when {
            exactTitle -> 1_000
            expected.base.isNotEmpty() && expected.base == title.base -> 700
            else -> wordScore(expected.base, title.base)
        }
        if (entry.kind == SpotifyKind.ARTIST) return Match(item, titleScore, exactTitle)

        val fields = item.subtitle.split('•').map(String::trim).filter(String::isNotEmpty)
        val label = normalize(fields.firstOrNull().orEmpty())
        if (track && (item.isVideo || label in videoLabels)) return null
        val details = if (label in typeLabels) fields.drop(1) else fields
        val durationMs = if (track) parseDuration(details.lastOrNull().orEmpty()) else null
        val credits = when {
            durationMs != null -> details.dropLast(1)
            !track && releaseYear.matches(details.lastOrNull().orEmpty()) -> details.dropLast(1)
            else -> details
        }
        val hasAlbum = track && credits.size > 1 && !sameArtists(artists, credits.joinToString("; "))
        if (track && !item.playable && !hasAlbum && item.videoType != "MUSIC_VIDEO_TYPE_ATV" &&
            label !in setOf("song", "track", "песня", "композиция", "трек")) return null
        val artist = (if (hasAlbum) credits.dropLast(1) else credits).joinToString("; ")
        val exactArtist = sameArtists(artists, artist)
        val foundAlbum = if (hasAlbum) parseTitle(credits.last()) else parseTitle("")
        val exactAlbum = album.full.isNotEmpty() && album.full == foundAlbum.full
        val sameVersion = expected.versions + album.versions == title.versions + foundAlbum.versions
        val delta = if (entry.durationMs > 0) durationMs?.let { abs(entry.durationMs - it) } else null
        // Даже строка «Проверить» должна относиться к исходной записи. Другой
        // запрос пользователь может ввести сам, например для перевода названия.
        if (track && !editedQuery) {
            if (!sameVersion || (delta != null && delta > 10_000)) return null
            if (!exactArtist && (artists.isNotEmpty() || (!exactAlbum && delta == null))) return null
        }
        val closeDuration = when {
            !track || entry.durationMs <= 0 -> true
            delta != null -> delta <= 5_000
            else -> exactAlbum
        }
        val artistScore = when {
            exactArtist -> 300
            else -> wordScore(artists.joinToString(" "), normalize(artist)) / 3
        }
        val albumScore = if (exactAlbum) 60 else 0
        val durationScore = when {
            delta == null -> 0
            delta <= 5_000 -> 20 - (delta / 500).toInt()
            else -> -minOf(delta / 1_000, 100).toInt()
        }
        val versionScore = if (sameVersion) 0 else -240
        val confident = exactTitle && exactArtist && sameVersion && closeDuration
        return Match(
            item, titleScore + artistScore + albumScore + durationScore + versionScore,
            confident, foundAlbum.full, durationMs,
        )
    }

    private fun sameArtists(expected: List<String>, credit: String): Boolean {
        if (expected.isEmpty()) return false
        val actual = normalize(credit)
        if (actual == expected.joinToString(" ")) return true
        if (expected.size == 1) return false
        return expected.sorted() == credit.split(artistSeparator).map(::normalize).sorted()
    }

    private fun parseTitle(value: String, track: Boolean = false): Title {
        val name = if (track) value.replace(bracket) { match ->
            val description = normalize(match.value)
            if (featuring.containsMatchIn(description) && versions.none { it.containsMatchIn(description) }) "" else match.value
        } else value
        val full = normalize(name)
        val tags = mutableSetOf<Int>()
        val unbracketed = name.replace(bracket) { match ->
            if (collectVersions(normalize(match.value), tags)) "" else match.value
        }
        val parts = unbracketed.split(dash).toMutableList()
        while (parts.size > 1 && collectVersions(normalize(parts.last()), tags)) parts.removeAt(parts.lastIndex)

        val base = normalize(parts.joinToString(" "))
        val inline = inlineVersion.find(base)
        if (inline != null) {
            collectVersions(inline.value, tags)
            if (inline.range.first > 0) return Title(full, base.substring(0, inline.range.first).trim(), tags)
        }
        for (marker in versions) {
            val suffix = marker.findAll(base).lastOrNull() ?: continue
            val tail = base.substring(suffix.range.last + 1).trim()
            if (suffix.range.first > 0 && (tail.isEmpty() || qualifier.containsMatchIn(tail))) {
                collectVersions(base.substring(suffix.range.first), tags)
                return Title(full, base.substring(0, suffix.range.first).trim(), tags)
            }
        }
        return Title(full, base, tags)
    }

    private fun collectVersions(description: String, tags: MutableSet<Int>): Boolean {
        val detected = versions.indices.filter { versions[it].containsMatchIn(description) }
        tags.addAll(detected)
        return detected.isNotEmpty()
    }

    internal fun parseDuration(value: String): Long? {
        val groups = duration.matchEntire(value)?.groupValues ?: return null
        val hours = groups[1].toLongOrNull() ?: 0
        val minutes = groups[2].toLong()
        if (groups[1].isNotEmpty() && minutes >= 60) return null
        return (hours * 3_600 + minutes * 60 + groups[3].toLong()) * 1_000
    }

    private fun wordScore(expected: String, actual: String): Int {
        if (expected.isEmpty() || actual.isEmpty()) return 0
        val left = expected.split(' ').toSet()
        val right = actual.split(' ').toSet()
        return 400 * left.intersect(right).size / left.union(right).size
    }

    private fun words(pattern: String): Regex = Regex("(?<![\\p{L}\\p{N}])(?:$pattern)(?![\\p{L}\\p{N}])")
}
