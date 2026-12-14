package by.hradovich.ytlite

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

enum class SpotifyKind { TRACK, ALBUM, ARTIST }

data class SpotifyEntry(
    val kind: SpotifyKind,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0,
    val playlist: String = "",
    val playlistIndex: Int = 0,
)

object SpotifyFiles {
    private const val MAX_CSV_COLUMNS = 256
    // Одна лишняя запись позволяет обнаружить превышение лимита.
    private const val MAX_CSV_ENTRIES = 10_001

    fun parse(name: String, text: String): List<SpotifyEntry> {
        val filename = name.substringAfterLast('/').substringAfterLast('\\')
        val content = text.removePrefix("\uFEFF")
        if (content.isBlank()) return emptyList()
        val basename = filename.substringBeforeLast('.')
        return when (filename.substringAfterLast('.', "").lowercase()) {
            "csv" -> parseCsv(basename.ifBlank { "Playlist" }, content)
            "json" -> parseJson(content, basename.ifBlank { "Playlist" })
            else -> emptyList()
        }
    }

    private fun parseCsv(playlist: String, text: String): List<SpotifyEntry> {
        val rows = csvRows(text).iterator()
        if (!rows.hasNext()) return emptyList()
        val header = rows.next().map { it.lowercase().filter(Char::isLetterOrDigit) }
        fun column(vararg names: String): Int =
            names.firstNotNullOfOrNull { name -> header.indexOf(name).takeIf { it >= 0 } } ?: -1

        val titleIndex = column("trackname", "tracktitle", "track", "title", "name")
        if (titleIndex < 0) return emptyList()
        val artistIndex = column(
            "artistnames", "artistname", "trackartistnames", "trackartistname", "artists", "artist",
        )
        val albumIndex = column("albumname", "albumtitle", "album")
        val durationIndex = column("trackdurationms", "durationms", "trackduration", "duration")

        return buildList {
            for (row in rows) {
                val title = row.getOrNull(titleIndex).orEmpty()
                if (title.isBlank()) continue
                add(
                    SpotifyEntry(
                        kind = SpotifyKind.TRACK,
                        title = title,
                        artist = row.getOrNull(artistIndex).orEmpty(),
                        album = row.getOrNull(albumIndex).orEmpty(),
                        durationMs = row.getOrNull(durationIndex).durationMillis(),
                        playlist = playlist,
                    ),
                )
                if (size == MAX_CSV_ENTRIES) break
            }
        }
    }

    private fun csvRows(text: String): Sequence<List<String>> = sequence {
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < text.length) {
            val char = text[index++]
            when {
                quoted && char == '"' -> {
                    if (text.getOrNull(index) == '"') {
                        field.append(char)
                        index++
                    } else {
                        require(index == text.length || text[index] in ",\r\n") { "Invalid CSV field" }
                        quoted = false
                    }
                }
                quoted -> field.append(char)
                char == '"' -> {
                    require(field.isEmpty()) { "Invalid CSV field" }
                    quoted = true
                }
                char == ',' -> {
                    row.add(field.toString())
                    require(row.size < MAX_CSV_COLUMNS) { "Too many CSV fields" }
                    field.clear()
                }
                char == '\r' || char == '\n' -> {
                    if (char == '\r' && text.getOrNull(index) == '\n') index++
                    row.add(field.toString())
                    if (row.any(String::isNotBlank)) yield(row)
                    row = mutableListOf()
                    field.clear()
                }
                else -> field.append(char)
            }
        }
        require(!quoted) { "Unclosed CSV field" }
        row.add(field.toString())
        if (row.any(String::isNotBlank)) yield(row)
    }

    private fun parseJson(text: String, fallbackPlaylist: String): List<SpotifyEntry> {
        val root = try {
            val parser = JSONTokener(text)
            val value = parser.nextValue()
            require(value is JSONObject && parser.nextClean() == '\u0000' && !parser.more()) {
                "Invalid Spotify JSON"
            }
            value
        } catch (_: JSONException) {
            throw IllegalArgumentException("Invalid Spotify JSON")
        } catch (_: StackOverflowError) {
            // Android's JSON parser descends recursively into nested objects and arrays.
            throw IllegalArgumentException("Spotify JSON nested too deeply")
        }

        return buildList {
            for (track in root.objects("tracks")) {
                track.trackEntry()?.let { add(it) }
            }
            for (album in root.objects("albums")) {
                val title = album.text("album", "albumName", "name")
                if (title.isNotEmpty()) {
                    add(SpotifyEntry(SpotifyKind.ALBUM, title, artist = album.text("artist", "artistName")))
                }
            }
            for (artist in root.objects("artists")) {
                val title = artist.text("name", "artist", "artistName")
                if (title.isNotEmpty()) add(SpotifyEntry(SpotifyKind.ARTIST, title))
            }
            val occurrences = mutableMapOf<String, Int>()
            for (playlist in root.objects("playlists")) {
                val name = playlist.text("name").ifBlank { fallbackPlaylist }
                val index = occurrences[name] ?: 0
                occurrences[name] = index + 1
                for (item in playlist.objects("items")) {
                    item.optJSONObject("track")?.trackEntry(name)?.let { add(it.copy(playlistIndex = index)) }
                }
            }
        }
    }

    private fun JSONObject.trackEntry(playlist: String = ""): SpotifyEntry? {
        val title = text("track", "trackName", "name")
        if (title.isEmpty()) return null
        return SpotifyEntry(
            kind = SpotifyKind.TRACK,
            title = title,
            artist = text("artist", "artistName"),
            album = text("album", "albumName"),
            durationMs = (opt("durationMs") ?: opt("duration_ms"))?.toString().durationMillis(),
            playlist = playlist,
        )
    }

    private fun JSONObject.objects(key: String): Sequence<JSONObject> {
        val array = optJSONArray(key) ?: return emptySequence()
        return (0 until array.length()).asSequence().mapNotNull(array::optJSONObject)
    }

    private fun JSONObject.text(vararg keys: String): String =
        keys.firstNotNullOfOrNull { (opt(it) as? String)?.takeIf(String::isNotBlank) }.orEmpty()

    private fun String?.durationMillis(): Long =
        this?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0
}
