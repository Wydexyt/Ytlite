package by.hradovich.ytlite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class PlaylistCopyTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = "PL1"
    private val a = "rkjE9khVrlQ"
    private val b = "X6xXbRSt5bs"
    private val c = "s-pOep1o98Y"
    private fun store() = PlaylistCopyStore(folder.root)
    private fun song(video: String, entry: String = video, grey: Boolean = false) =
        MusicItem(MusicItem.Type.SONG, if (grey) "" else video, if (video == b) "ROCKSTAR" else video, "Ado",
            null, unavailableId = if (grey) video else "", playlistEntryId = entry)
    private fun page(vararg rows: MusicItem, next: MusicCursor? = null) =
        MusicPage("Test", "", null, if (rows.isEmpty()) emptyList() else listOf(MusicSection("", rows.toList(), true)),
            rows.filter { it.queueId != null }.map { it.toQueue() }, continuation = next)
    private fun open(vararg songs: MusicItem) = store().load(id, { page(*songs) }) { error("unexpected") }
    private fun MusicPage.ids() = tracks.map { it.id }

    @Test fun missingGreyRowSurvivesProcessRestartAndReturnsOnce() {
        open(song(a), song(b, grey = true), song(c))
        val hidden = open(song(a), song(c))
        assertEquals(listOf(a,b,c), hidden.ids())
        val copy = hidden.sections.single().items[1]
        assertEquals("ROCKSTAR", copy.title)
        assertTrue(copy.copyOnly)
        assertFalse(copy.playable)
        assertEquals(b, copy.queueId)
        assertEquals(b, CarPlaylist(hidden, true) { error("unexpected") }.select(1)?.song?.id)
        assertEquals(hidden.ids(), OfflineSet.playlist("VL$id", hidden, {true}) { error("unexpected") }.rows.map { it.id })
        val returned = open(song(a), song(b), song(c))
        assertEquals(hidden.ids(), returned.ids())
        assertFalse(returned.sections.single().items[1].copyOnly)
    }

    @Test fun localAddIsIdempotentAndDoesNotNeedServerReadBack() {
        val track = song(b, grey = true).toQueue()
        repeat(2) { store().remember(id, "Test", track) }
        assertEquals(listOf(b), open().ids())
        assertEquals(listOf(a, c, b), open(song(a), song(c)).ids())
        assertEquals(listOf(b, c, a), open(song(b), song(c), song(a)).ids())
    }

    @Test fun repeatedEntriesMatchByPositionIdBeforeVideoId() {
        open(song(a), song(b,"one"), song(c), song(b,"two"))
        val result = open(song(a), song(c), song(b,"two"))
        assertEquals(listOf(a,b,c,b), result.ids())
        assertEquals(listOf("one"), result.sections.single().items.filter { it.copyOnly }.map { it.playlistEntryId })
        assertEquals(listOf(a,b,c,b),open(song(a), song(b,"one"), song(c), song(b,"two")).ids())
    }

    @Test fun unknownPlaceholderCanRecoverOnlyAnExactEntry() {
        open(song(b,"original"))
        val unknown = MusicItem(MusicItem.Type.SONG,"","Unavailable","",null,playlistEntryId="original")
        val merged = open(unknown)
        assertEquals(listOf(b),merged.ids())
        assertEquals(1,merged.sections.single().items.size)
        assertEquals("ROCKSTAR",merged.tracks.single().title)
    }

    @Test fun interruptedContinuationDoesNotOverwriteSnapshot() {
        open(song(a),song(b),song(c))
        val next = MusicCursor("start",null,"",false)
        val result = store().load(id, {page(song(a),next=next)}) { throw IOException() }
        assertEquals(listOf(a,b,c),result.ids())
        val offline = store().load(id, {throw IOException()}) { error("unexpected") }
        assertEquals(listOf(a,b,c),offline.ids())
        assertTrue(offline.sections.single().items.all { it.copyOnly })
        assertEquals(listOf("VL$id"),store().library(emptyList()).map { it.id })
    }

    @Test fun laterPagesAreMergedBeforeClassifyingMissingSongs() {
        open(song(a),song(b),song(c))
        val next = MusicCursor("more",null,"",false)
        val result = store().load(id,{page(song(a),next=next)}) { listOf(song(a),song(b),song(c)) to null }
        assertNull(result.continuation)
        assertEquals(listOf(a,b,c), result.ids())
        assertTrue(result.sections.single().items.none { it.copyOnly })
    }

    @Test fun manualRemovalDuringRefreshWinsAndDoesNotWriteBackToYoutube() {
        val s = store()
        s.remember(id,"Test",song(b).toQueue())
        val result = s.load(id, { s.discard(id,b); page(song(b)) }) { error("unexpected") }
        assertTrue(result.tracks.isEmpty())
        assertTrue(requireNotNull(store().read(id)).songs.isEmpty())
        s.discard(id)
        assertNull(store().read(id))
    }

    @Test fun separateAccountsAndInvalidPaths() {
        val s = store()
        s.remember(id,"Test",null)
        val other = PlaylistCopyStore(folder.newFolder("other"))
        assertNull(other.read(id))
        assertTrue(other.library(emptyList()).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { s.remember("PL../bad","bad",null) }
        assertFalse(s.tracks("LM"))
        assertFalse(s.tracks("OLAK5"))
        assertFalse(s.tracks("PLnew"))
        val live = MusicItem(MusicItem.Type.PLAYLIST, "VLPLnew", "List", "", null)
        assertEquals(2,s.library(listOf(live)).size)
        assertTrue(s.tracks("PLnew"))
        assertEquals(1,s.library(listOf(requireNotNull(s.read(id)).card())).size)
    }

    @Test fun remembersOnlyRecordingMetadata() {
        val track = QItem(b, "ROCKSTAR","Ado","file:///private",music=true)
        store().remember(id,"Test",track)
        val row = JSONObject(folder.root.listFiles()!!.single().readText()).getJSONArray("songs").getJSONObject(0)
        assertEquals(b,row.getString("id"))
        assertFalse(row.has("thumb"))
        assertFalse(row.has("url"))
    }

    @Test fun longListKeepsRepeatedSongWithoutEntryIds() {
        val next = MusicCursor("start",null,"",false)
        val result = store().load(id, { page(song(a,""),song(b,""),next=next) }) {
            listOf(song(c,""),song(b,"",grey=true)) to null
        }
        assertEquals(listOf(a,b,c,b), result.ids())
    }

    @Test fun missingLastSongStaysBeforeNewAdditions() {
        open(song(a), song(b))
        assertEquals(listOf(a,b,c),open(song(a),song(c)).ids())
    }

    @Test fun playlistShelfExcludesRecommendationsAndKeepsTitlelessGreyId() {
        val json = JSONObject("""
          {"contents":[{"musicPlaylistShelfRenderer":{"contents":[
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$b"},"isPlayable":false}}
          ]}},{"musicShelfRenderer":{"contents":[
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$c"}}}
          ]}}]}
        """)
        val rows = Music.playlistSections(json).single().items
        assertEquals(b, rows.single().queueId)
        open(song(b))
        assertEquals("ROCKSTAR", open(rows.single()).tracks.single().title)
        json.getJSONArray("contents").getJSONObject(0).getJSONObject("musicPlaylistShelfRenderer")
            .put("contents", org.json.JSONArray())
        assertTrue(Music.playlistSections(json).isEmpty())
    }
}
