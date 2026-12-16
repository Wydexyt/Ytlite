package by.hradovich.ytlite

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Общие операции для ручного сохранения и переноса из Spotify. */
internal class MusicPlaylists(private val request: (String, JSONObject) -> JSONObject) {
    fun create(title: String, videoId: String? = null): String {
        val name = title.trim()
        require(name.isNotEmpty())
        val body = JSONObject().put("title", name).put("privacyStatus", "PRIVATE")
        if (videoId != null) {
            require(videoId.isNotBlank())
            body.put("videoIds", JSONArray().put(videoId))
        }
        val result = post("playlist/create", body)
        return result.optString("playlistId").takeIf { !result.isNull("playlistId") && it.isNotBlank() }
            ?: throw IOException("No playlist ID")
    }

    fun add(playlistId: String, videoId: String) {
        require(playlistId.isNotBlank() && videoId.isNotBlank())
        val action = JSONObject().put("action", "ACTION_ADD_VIDEO").put("addedVideoId", videoId)
        val result = post("browse/edit_playlist", JSONObject().put("playlistId", playlistId)
            .put("actions", JSONArray().put(action)))
        if (result.optString("status") != "STATUS_SUCCEEDED") throw IOException("Playlist edit not confirmed")
    }

    fun post(endpoint: String, body: JSONObject): JSONObject = checked(request(endpoint, body))

    companion object {
        fun checked(result: JSONObject): JSONObject {
            val status = result.optString("status")
            val alerts = result.optJSONArray("alerts")
            if (result.length() == 0 || result.has("error") || (status.isNotEmpty() && status != "STATUS_SUCCEEDED")
                || result.optJSONObject("responseContext")?.optJSONObject("mainAppWebResponseContext")
                    ?.optBoolean("loggedOut") == true
                || (0 until (alerts?.length() ?: 0)).any {
                    alerts?.optJSONObject(it)?.optJSONObject("alertRenderer")?.optString("type") == "ERROR"
                }
            ) throw IOException("Playlist request failed")
            return result
        }

        /** В меню музыки нужны только редактируемые списки, без системных разделов YouTube. */
        fun choices(options: List<Triple<String, String, Boolean>>) = options
            .filter { (id, name) -> id.isNotBlank() && name.isNotBlank() && id != "WL" && id != "LL" }
            .distinctBy { it.first }
    }
}
