package by.hradovich.ytlite

import org.json.JSONObject
import java.io.IOException

internal class MusicVerificationRequired : IOException("YouTube Music: требуется вход или проверка аккаунта")
internal class MusicUnavailable(val unplayable: Boolean = false) : IOException()

internal class MusicInterruption {
    private var interruptedToken: Long? = null

    // При повторном открытии потока Media3 может сообщить нулевую позицию.
    fun started(token: Long, positionMs: Long, bytePosition: Long?): Boolean {
        if (positionMs > 0L || (bytePosition ?: 0L) > 0L) interruptedToken = token
        return interruptedToken == token
    }
}

internal object MusicPlayerResponse {
    fun checked(id: String, response: JSONObject): JSONObject {
        val status = response.optJSONObject("playabilityStatus")?.optString("status")
        val signedOut = response.optJSONObject("responseContext")
            ?.optJSONObject("mainAppWebResponseContext")?.optBoolean("loggedOut") == true
        if (signedOut || status == "LOGIN_REQUIRED" || status == "AGE_CHECK_REQUIRED") {
            throw MusicVerificationRequired()
        }
        if (status != "OK" || response.optJSONObject("videoDetails")?.optString("videoId") != id) {
            val returned = response.optJSONObject("videoDetails")?.optString("videoId").orEmpty()
            throw MusicUnavailable(status == "UNPLAYABLE" && (returned.isEmpty() || returned == id))
        }
        return response
    }
}

/** Поток проверяем при выборе или подготовке следующего трека, без массовых запросов для очереди. */
internal object MusicPlayback {
    val videoId = Regex("[A-Za-z0-9_-]{11}")

    /** После ручной проверки подменяем только выбранную строку, сохраняя её соседей. */
    fun selection(items: List<MusicItem>, selected: MusicItem, confirmed: MusicItem): Pair<List<QItem>, Int> {
        var index = -1
        val queue = buildList {
            for (item in items) {
                if (item === selected) {
                    index = size
                    add(confirmed.toQueue())
                } else if (item.queueId != null) add(item.toQueue())
            }
        }
        return if (index >= 0) queue to index else listOf(confirmed.toQueue()) to 0
    }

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
