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
    fun greyEntryWithInvalidIdCannotEnterQueueOrImport() {
        val json = shelf("""
            "playlistItemData":{"videoId":"blocked"},
            "musicItemRendererDisplayPolicy":"MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"
        """)
        val item = Music.sections(json).single().items.single()
        assertEquals("Blinding Lights", item.title)
        assertFalse(item.playable)
        assertEquals("blocked", item.unavailableId)
        assertNull(item.queueId)
        assertEquals("", item.id)
        assertEquals("blocked", SpotifyData.decode(SpotifyData.encode(item)).unavailableId)
        assertEquals("", SpotifyData.decode("""["SONG","","Title","Artist",""]""").unavailableId)
        assertEquals("The Weeknd", item.artist)
        assertTrue(SpotifyMatch.rank(SpotifyEntry(SpotifyKind.TRACK, item.title), listOf(item)).isEmpty())
    }

    @Test
    fun hiddenRecordingCanBeQueuedWithoutMakingItWritable() {
        val recording = "X6xXbRSt5bs"
        val item = Music.sections(shelf("""
            "playlistItemData":{"videoId":"$recording"}, "isPlayable":false
        """)).single().items.single()
        assertFalse(item.playable)
        assertEquals("", item.id)
        assertEquals(recording, item.toQueue("cover").id)
        assertEquals("cover", item.toQueue("cover").thumb)
        assertTrue(item.toQueue().music)
        assertEquals(recording, SpotifyData.decode(SpotifyData.encode(item)).queueId)
        assertTrue(SpotifyMatch.rank(SpotifyEntry(SpotifyKind.TRACK, item.title), listOf(item)).isEmpty())
    }

    @Test
    fun artistIncludesHiddenSongsFromSeveralCollectionsWithVerifiedIdentity() {
        val artist = MusicItem(MusicItem.Type.ARTIST, "UCartist", "Ado", "", null)
        val public = listOf("All Songs", "Playlist").mapIndexed { i, name ->
            MusicItem(MusicItem.Type.PLAYLIST, "VLPL$i", "Ado $name", "", null)
        }
        fun grey(id: String) = MusicItem(MusicItem.Type.SONG, "", "ROCKSTAR",
            "Ado • Ado's Best Adobum • 3:44", null, unavailableId = id)
        val a = grey("X6xXbRSt5bs")
        val b = grey("anotherId01")
        val duet = MusicItem(MusicItem.Type.SONG, "", "Duet", "Singer и Адо • Album • 3:10", null,
            unavailableId = "anotherId02")
        val fan = MusicItem(MusicItem.Type.SONG, "", "Cover", "Ado Fan • Album • 3:10", null,
            unavailableId = "anotherId03")
        val loads = mutableListOf<String>()
        val source = MusicRecordings({ if (it == "Адо") listOf(artist) + public else public }, {
            loads += it
            if (it == "VLPL0") listOf(a) else listOf(a, b, duet, fan)
        })
        assertTrue(source.forArtistPage("other", "Адо").isEmpty())
        assertTrue(loads.isEmpty())
        assertEquals(listOf(a, b, duet), source.forArtistPage(artist.id, "Duo", "Адо"))
        assertEquals(listOf("VLPL0", "VLPL1"), loads)
    }

    @Test
    fun hiddenAlbumRowRetainsDurationAndGuestIdentityButNeverBecomesAVideo() {
        val json = shelf("""
            "index":{"simpleText":"1"},
            "fixedColumns":[{"musicResponsiveListItemFixedColumnRenderer":{"text":{"simpleText":"3:44"}}}]
        """)
        val cols = json.getJSONObject("musicShelfRenderer").getJSONArray("contents").getJSONObject(0)
            .getJSONObject("musicResponsiveListItemRenderer").getJSONArray("flexColumns")
        cols.remove(1)
        val local = Music.sections(json)
        fun merge(guest: MusicItem) = MusicCatalog.merge(local, listOf(MusicSection("", listOf(guest), true)),
            album = true).single().items.single()
        val clip = MusicItem(MusicItem.Type.SONG, "clip", "Blinding Lights", "", null, videoType = "MUSIC_VIDEO_TYPE_OMV")
        assertFalse(merge(clip).playable)
        val gray = MusicItem(MusicItem.Type.SONG, "", "Blinding Lights", "", null, unavailableId = "hidden")
        val item = merge(gray)
        assertEquals("hidden", item.unavailableId)
        assertEquals("3:44", item.subtitle)
        assertTrue(item.artist.isEmpty())
    }

    @Test
    fun artistPlaylistFindsBilingualRecordingButSkipsGreyClipAndOtherArtist() {
        fun item(type: MusicItem.Type, id: String, title: String, sub: String = "") =
            MusicItem(type, id, title, sub, null)
        val artist = item(MusicItem.Type.ARTIST, "UCartist", "Ado")
        val collection = item(MusicItem.Type.PLAYLIST, "VLPLsongs", "ADO All Songs")
        val title = "ロックスター - ROCKSTAR"
        val studio = item(MusicItem.Type.SONG, "", title, "Ado • Ado's Best Adobum • 3:44")
        val clip = item(MusicItem.Type.SONG, "", title, "Ado • 3:51")
        val cover = item(MusicItem.Type.SONG, "", title, "Another • Covers • 3:44")
        var loads = 0
        val catalog = MusicRecordings({ listOf(artist, collection) }, { id ->
            assertEquals("VLPLsongs", id)
            loads++
            listOf(clip, cover, studio)
        })
        for (query in listOf("Ado", "ado rockstar", "ROCKSTAR — Ado", "ロックスター Ado")) {
            assertEquals(listOf(studio), catalog.forQuery(query))
        }
        assertTrue(catalog.forQuery("Ado Odo").isEmpty())
        assertEquals(1, loads)
        val entry = SpotifyEntry(SpotifyKind.TRACK, "ROCKSTAR", "Ado", "Ado's Best Adobum", 223154)
        val options = SpotifyMatch.rank(entry, catalog.byArtist("Ado"), includeUnavailable = true)
        val row = ImportRow(1, entry, MatchState.PENDING, null).matched(options)
        assertFalse(options.single().confident)
        assertSame(studio, row.item)
        assertEquals(MatchState.MISSING, row.state)
        val available = item(MusicItem.Type.SONG, "audio", title, studio.subtitle)
        val found = row.matched(SpotifyMatch.rank(entry, listOf(studio, available), includeUnavailable = true))
        assertEquals(MatchState.FOUND, found.state)
        assertSame(available, found.item)
    }

    @Test
    fun musicVideoTypeOverridesSongLabel() {
        for (type in listOf("ATV", "OMV", "UGC", "PODCAST_EPISODE")) {
            val json = shelf("""
                "playlistItemData":{"videoId":"id"},
                "overlay":{"watchEndpoint":{"videoId":"id","watchEndpointMusicSupportedConfigs":{
                    "watchEndpointMusicConfig":{"musicVideoType":"MUSIC_VIDEO_TYPE_$type"}
                }}}
            """)
            val song = Music.sections(json).single().items.single()
            val entry = SpotifyEntry(SpotifyKind.TRACK, "Blinding Lights", "The Weeknd")
            assertEquals(type, type == "ATV", SpotifyMatch.rank(entry, listOf(song)).isNotEmpty())
        }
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
