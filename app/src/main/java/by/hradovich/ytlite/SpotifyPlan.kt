package by.hradovich.ytlite

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

enum class MatchState { PENDING, FOUND, REVIEW, MISSING, SKIPPED, SAVED }
enum class ImportStep { IDLE, READING, SEARCHING, SAVING, PAUSING }

data class ImportRow(
    val id: Long,
    val entry: SpotifyEntry,
    val state: MatchState,
    val item: MusicItem?,
) {
    fun matched(candidates: List<SpotifyCandidate>): ImportRow {
        val best = candidates.firstOrNull() ?: return copy(state = MatchState.MISSING, item = null)
        if (best.item.id.isBlank()) return copy(state = MatchState.MISSING, item = best.item)
        return copy(state = if (best.confident) MatchState.FOUND else MatchState.REVIEW, item = best.item)
    }

    fun chosen(choice: MusicItem?) =
        copy(state = if (choice == null) MatchState.SKIPPED else MatchState.FOUND, item = choice)

    /** Для разных плейлистов одна запись сохраняется независимо. */
    fun playlistKey() = JSONArray().put(entry.playlist).put(entry.playlistIndex).toString()
    fun destinationKey() = JSONArray().put(entry.kind.name).put(playlistKey()).put(requireNotNull(item).id).toString()
}

/** Формат не зависит от имён полей после R8. Имя плейлиста не влияет на ручной выбор записи. */
internal object SpotifyData {
    fun source(e: SpotifyEntry): String = JSONArray().put(e.kind.name).put(e.title).put(e.artist)
        .put(e.album).put(e.durationMs).toString()

    fun entry(source: String, playlist: String, index: Int = 0): SpotifyEntry = JSONArray(source).run {
        SpotifyEntry(SpotifyKind.valueOf(getString(0)), getString(1), getString(2), getString(3), getLong(4), playlist, index)
    }

    fun encode(item: MusicItem): String = JSONArray().put(item.type.name).put(item.id).put(item.title)
        .put(item.subtitle).put(item.thumb.orEmpty()).put(item.videoType).put(item.unavailableId).toString()

    fun decode(data: String): MusicItem = JSONArray(data).run {
        MusicItem(MusicItem.Type.valueOf(getString(0)), getString(1), getString(2), getString(3), getString(4).ifEmpty { null },
            videoType = optString(5, ""), unavailableId = optString(6, ""))
    }
}

/** Одна операция за раз. Подтверждённые сервером изменения записываются до следующего запроса. */
internal class SpotifyTransfer(
    private val request: (String, JSONObject) -> JSONObject,
    private val page: (String) -> MusicPage,
) {
    /** Только при создании плейлиста возвращает новый playlistId. */
    fun send(row: ImportRow, playlistId: String?): String? {
        require(row.state == MatchState.FOUND)
        val item = requireNotNull(row.item)
        when (row.entry.kind) {
            SpotifyKind.TRACK -> {
                require(item.playable)
                if (row.entry.playlist.isBlank()) {
                    like("videoId", item.id)
                } else if (playlistId == null) {
                    val response = post("playlist/create", JSONObject().put("title", row.entry.playlist)
                        .put("privacyStatus", "PRIVATE").put("videoIds", JSONArray().put(item.id)))
                    return response.optString("playlistId").takeIf { it.isNotBlank() } ?: throw IOException()
                } else {
                    val add = JSONObject().put("action", "ACTION_ADD_VIDEO").put("addedVideoId", item.id)
                    val response = post("browse/edit_playlist", JSONObject().put("playlistId", playlistId)
                        .put("actions", JSONArray().put(add)))
                    if (response.optString("status") != "STATUS_SUCCEEDED") throw IOException()
                }
            }
            SpotifyKind.ALBUM -> {
                require(item.type == MusicItem.Type.ALBUM)
                val album = page(item.id)
                if (!album.saved) like("playlistId", album.savePlaylistId ?: throw IOException())
            }
            SpotifyKind.ARTIST -> {
                require(item.type == MusicItem.Type.ARTIST)
                val channel = if (item.id.startsWith("UC")) item.id else page(item.id).channelId ?: throw IOException()
                post("subscription/subscribe", JSONObject().put("channelIds", JSONArray().put(channel)))
            }
        }
        return null
    }

    private fun like(field: String, id: String) {
        post("like/like", JSONObject().put("target", JSONObject().put(field, id)))
    }

    private fun post(endpoint: String, body: JSONObject): JSONObject {
        val result = request(endpoint, body)
        val status = result.optString("status")
        if (result.length() == 0 || result.has("error") || (status.isNotEmpty() && status != "STATUS_SUCCEEDED")
            || result.optJSONArray("alerts")?.optJSONObject(0)?.optJSONObject("alertRenderer")?.optString("type") == "ERROR"
        ) throw IOException()
        return result
    }
}
