package by.hradovich.ytlite

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class MusicPlaylistsTest {
    private val id = "s-pOep1o98Y"

    @Test fun emptyLibraryCanStartWithAPrivateEmptyPlaylist() {
        val lists = MusicPlaylists { endpoint, body ->
            assertEquals("playlist/create", endpoint)
            assertEquals("Ado", body.getString("title"))
            assertEquals("PRIVATE", body.getString("privacyStatus"))
            assertFalse(body.has("videoIds"))
            JSONObject().put("playlistId", "PL123")
        }
        assertEquals("PL123", lists.create(" Ado "))
    }

    @Test fun createWithSongMakesOneRequestAndKeepsTheOriginalRecording() {
        var calls = 0
        val lists = MusicPlaylists { endpoint, body ->
            calls++
            assertEquals("playlist/create", endpoint)
            assertEquals("PRIVATE", body.getString("privacyStatus"))
            assertEquals(1, body.getJSONArray("videoIds").length())
            assertEquals(id, body.getJSONArray("videoIds").getString(0))
            JSONObject().put("playlistId", "PL123")
        }
        assertEquals("PL123", lists.create("Music", id))
        assertEquals(1, calls)
    }

    @Test fun appendsToTheChosenPlaylistWithoutCreatingAnotherOne() {
        MusicPlaylists { endpoint, body ->
            assertEquals("browse/edit_playlist", endpoint)
            assertEquals("PL123", body.getString("playlistId"))
            val actions = body.getJSONArray("actions")
            assertEquals(1, actions.length())
            assertEquals("ACTION_ADD_VIDEO", actions.getJSONObject(0).getString("action"))
            assertEquals(id, actions.getJSONObject(0).getString("addedVideoId"))
            JSONObject().put("status", "STATUS_SUCCEEDED")
        }.add("PL123", id)
    }

    @Test fun invalidInputNeverSendsARequest() {
        val lists = MusicPlaylists { _, _ -> error("unexpected write") }
        assertThrows(IllegalArgumentException::class.java) { lists.create("  ") }
        assertThrows(IllegalArgumentException::class.java) { lists.create("Music", "") }
        assertThrows(IllegalArgumentException::class.java) { lists.add("", id) }
        assertThrows(IllegalArgumentException::class.java) { lists.add("PL123", "") }
    }

    @Test fun failedOrUnconfirmedWritesAreNotReportedAsSuccess() {
        val loggedOut = JSONObject().put("responseContext", JSONObject().put("mainAppWebResponseContext",
            JSONObject().put("loggedOut", true)))
        val alerts = JSONArray().put(JSONObject()).put(JSONObject().put("alertRenderer", JSONObject().put("type", "ERROR")))
        for (result in listOf(JSONObject().put("responseContext", JSONObject()), JSONObject().put("error", "failure"),
            loggedOut.put("status", "STATUS_SUCCEEDED").put("playlistId", "PL123"),
            JSONObject().put("status", "STATUS_SUCCEEDED").put("playlistId", "PL123").put("alerts", alerts))) {
            val lists = MusicPlaylists { _, _ -> result }
            assertThrows(IOException::class.java) { lists.create("Music") }
            assertThrows(IOException::class.java) { lists.add("PL123", id) }
        }
    }

    @Test fun choicesExcludeSystemListsAndKeepMembershipById() {
        val saved = Triple("PL123", "Mix", true)
        val empty = Triple("PL456", "Mix", false)
        val options = listOf(Triple("WL", "Later", false), Triple("LL", "Likes", true), saved, saved, empty)
        assertEquals(listOf(saved, empty), MusicPlaylists.choices(options))
    }

    @Test fun readsTitlesAndMembershipFromNestedPlaylistPicker() {
        fun option(id: String, title: JSONObject, selection: String) = JSONObject().put("playlistAddToOptionRenderer",
            JSONObject().put("playlistId", id).put("title", title).put("containsSelectedVideos", selection))
        val options = JSONArray()
            .put(option("PL1", JSONObject().put("simpleText", "Ado"), "ALL"))
            .put(option("PL2", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Mix"))), "NONE"))
        val response = JSONObject().put("contents", JSONArray().put(JSONObject().put("addToPlaylistRenderer",
            JSONObject().put("playlists", options))))
        assertEquals(listOf(Triple("PL1", "Ado", true), Triple("PL2", "Mix", false)), InnerTube.playlistOptions(response))
    }
}
