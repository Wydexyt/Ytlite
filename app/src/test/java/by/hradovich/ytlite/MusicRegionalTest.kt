package by.hradovich.ytlite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MusicRegionalTest {
    private fun shelf(extra: String): JSONObject = JSONObject("""
        {"musicShelfRenderer":{"contents":[{"musicResponsiveListItemRenderer":{
            "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"simpleText":"Blinding Lights"}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"simpleText":"Композиция • The Weeknd"}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"simpleText":"3,7 млрд прослушиваний"}}}
            ],
            $extra
        }}]}}
    """)

    @Test
    fun individualSearchRowsFormAPlayableList() {
        val rows = org.json.JSONArray()
        for (id in listOf("first", "second")) {
            val shelf = shelf(""""playlistItemData":{"videoId":"$id"}""").getJSONObject("musicShelfRenderer")
            rows.put(JSONObject().put("itemSectionRenderer", shelf))
        }
        val section = Music.sections(JSONObject().put("contents", rows)).single()
        assertTrue(section.list)
        assertEquals(listOf("first", "second"), section.items.map { it.id })
    }

    @Test
    fun greyEntryIsVisibleButNotQueuedEvenWithVideoId() {
        val json = shelf("""
            "playlistItemData":{"videoId":"blocked"},
            "musicItemRendererDisplayPolicy":"MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"
        """)
        val item = Music.sections(json).single().items.single()
        assertEquals("Blinding Lights", item.title)
        assertFalse(item.playable)
        assertEquals("The Weeknd", item.artist)
        assertTrue(SpotifyMatch.rank(SpotifyEntry(SpotifyKind.TRACK, item.title), listOf(item)).isEmpty())
    }

    @Test
    fun publicCatalogNeverChangesLikesAndCanFillMissingRecording() {
        val original = Music.sections(shelf(""""index":{"simpleText":"2"}"""))
        val guest = Music.sections(shelf("""
            "playlistItemData":{"videoId":"guest-song"},
            "menu":{"likeButtonRenderer":{"likeStatus":"LIKE"}}
        """), trackLikes = false)
        val song = MusicCatalog.merge(original, guest, album = true).single().items.single()
        assertTrue(song.playable)
        assertEquals("guest-song", song.id)
        assertFalse(song.liked)
        assertFalse(Likes.liked(song.id))
        assertEquals("The Weeknd", song.toQueue().channel)
        assertEquals("Композиция • The Weeknd", song.subtitle)
    }

    @Test
    fun personalPagesAndUnlistedPlaylistIdsStayLocal() {
        for (id in listOf("VLLM", "VLWL", "VLPLprivate", "FEmusic_library", "VLSE")) {
            assertFalse(id, Music.publicPage(id))
        }
        for (id in listOf("MPREb_album", "UCartist", "VLOLAKalbum", "VLRDCLAKmix")) {
            assertTrue(id, Music.publicPage(id))
        }
    }
}
