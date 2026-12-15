package by.hradovich.ytlite

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CarPlaylistTest {
    private val cursor = MusicCursor("start", null, "", false)

    private fun song(id: String, entry: String = id, grey: Boolean = false) =
        MusicItem(MusicItem.Type.SONG, if (grey) "" else id, entry, "Ado", null,
            unavailableId = if (grey) id else "", playlistEntryId = entry)

    private fun playlist(rows: List<MusicItem>, next: MusicCursor? = null,
                         more: (MusicCursor) -> Pair<List<MusicItem>, MusicCursor?> = { error("Unexpected request") }) =
        CarPlaylist(MusicPage("", "", "cover", listOf(MusicSection("", rows, true)),
            rows.map { it.toQueue("cover") }, continuation = next), true, more)

    @After fun reset() = Queue.endSession()

    @Test fun startFromSecondOccurrenceKeepsOriginalIdAndOnlyFollowingTracks() {
        val list = playlist(listOf(song("U8BlNEKq0r8", "one"), song("83zmIfIiNWc"),
            song("U8BlNEKq0r8", "two", grey = true), song("NB94LKrLEt4")))
        val chosen = list.select(2)!!
        assertEquals("U8BlNEKq0r8", chosen.song.id)
        assertEquals("two", chosen.song.title)
        assertEquals("Ado", chosen.song.channel)
        assertTrue(chosen.song.music)
        Queue.played(QItem("video", "Video", "", null))
        chosen.start()
        assertEquals("83zmIfIiNWc", Queue.history.last().id)
        assertTrue(Queue.history.all { it.music })
        assertEquals(listOf("NB94LKrLEt4"), Queue.items.map { it.id })
        assertEquals(4, Queue.source.size)
        assertNull(list.select(4))
        assertNull(list.select(-1))
    }

    @Test fun browsingAndPlayingSharePagesAndDiscardOverlapsAndCycles() {
        val first = song("U8BlNEKq0r8", "one")
        var requests = 0
        val list = playlist(listOf(first), cursor) {
            requests++
            listOf(first, song("U8BlNEKq0r8", "two"), song("83zmIfIiNWc", grey = true)) to cursor
        }
        val selection = list.select(0)!!
        assertTrue(list.page(0).second)
        assertEquals(0, requests)
        val (second, more) = list.page(1)
        assertFalse(more)
        assertEquals(listOf("two", "83zmIfIiNWc"), second.map { it.title })
        selection.start()
        Queue.extendMusic(Queue.musicSession, list.after(selection.tracks.size))
        assertEquals(second, Queue.items)
        assertTrue(list.after(3).isEmpty())
        assertEquals(1, requests)
    }

    @Test fun latePagesCannotAppendToANewPlaylist() {
        val old = playlist(listOf(song("U8BlNEKq0r8")), cursor) { listOf(song("NB94LKrLEt4")) to null }
        old.select(0)!!.start()
        val previous = Queue.musicSession
        playlist(listOf(song("83zmIfIiNWc"))).select(0)!!.start()
        Queue.extendMusic(previous, old.after(1))
        assertTrue(Queue.items.isEmpty())
        assertEquals("83zmIfIiNWc", Queue.source.single().id)
    }

    @Test fun limitsLongListsAndHandlesLegacyBrowserPageSize() {
        val list = playlist((0..100).map { song(it.toString()) })
        val (first, more) = list.page(0)
        assertTrue(more)
        assertEquals(CarPlaylist.PAGE_SIZE, first.size)
        assertEquals(first, first.carPage(0, Int.MAX_VALUE))
        assertTrue(first.carPage(Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
        assertEquals(first.subList(4, 8), first.carPage(1, 4))
        assertEquals(list.tracks, first + list.page(first.size).first)
        assertFalse(list.page(first.size).second)
    }

    @Test fun defaultServerOnlyFillsMissingAddress() {
        for (saved in listOf(null, "", "   ")) {
            assertEquals("https://yt.chocolatemoo53.com", MusicFallbackSettings.primaryAddress(saved))
        }
        assertEquals("https://custom.example", MusicFallbackSettings.primaryAddress("https://custom.example"))
    }
}
