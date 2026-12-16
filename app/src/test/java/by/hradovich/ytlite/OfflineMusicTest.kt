package by.hradovich.ytlite

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

class OfflineMusicTest {
    @get:Rule val folder = TemporaryFolder()
    private val a = QItem("rkjE9khVrlQ", "А", "Арт", "https://example.test/cover", true)
    private val b = QItem("s-pOep1o98Y", "Б", "Арт", null, true)
    private val c = QItem("VJDbgtc692k", "В", "Арт", null, true)
    private val playlist = OfflineSet("list:test", "Мой плейлист", listOf(a, b, a))
    private fun save(store: OfflineStore, song: QItem) = store.saveTrack(song.id) { it.writeText(song.title) }

    @Test fun reloadAfterRestartPreservesOrderAndReusesAudio() {
        val store = OfflineStore(folder.root)
        store.save(playlist)
        save(store, a)
        save(store, b)
        store.saveArt(a.id) { it.writeText("cover") }
        val state = OfflineStore(folder.root).snapshot()
        assertEquals(2, state.songs.size)
        assertEquals(playlist.rows.map { it.id }, state.sets.single().tracks.map { it.id })
        assertTrue(state.songs.all { it.offline && it.music })
        assertEquals("Мой плейлист", state.sets.single().original.title)
        assertTrue(state.songs.first().thumb!!.startsWith("file:"))
        assertFalse(folder.root.listFiles()!!.first { it.extension == "json" }.readText().contains("https:"))
        assertTrue(OfflineStore(folder.newFolder()).snapshot().songs.isEmpty())
    }

    @Test fun interruptionsNeverPublishAPartialFileOrDamageCompletedSongs() {
        val store = OfflineStore(folder.root)
        store.save(playlist)
        save(store, a)
        assertThrows(EOFException::class.java) {
            store.saveTrack(b.id) { it.writeText("partial"); throw EOFException() }
        }
        assertNull(store.audio(b.id))
        assertEquals(listOf(a.id, a.id), store.snapshot().sets.single().tracks.map { it.id })
        assertFalse(folder.root.listFiles()!!.any { it.extension == "part" })
        val reopened = OfflineStore(folder.root)
        val missing = reopened.snapshot().sets.single().original.rows.filter { reopened.audio(it.id) == null }
        assertEquals(b.id, missing.single().id)
        save(reopened, missing.single())
        assertEquals(3, reopened.snapshot().sets.single().tracks.size)
    }

    @Test fun deletingListsKeepsOtherDownloadsAndIndividualRemovalIsExplicit() {
        val store = OfflineStore(folder.root)
        store.save(playlist)
        store.save(OfflineSet("list:second", "Another", listOf(b, c)))
        store.save(OfflineSet.song(a))
        for (song in listOf(a, b, c)) save(store, song)
        store.remove(playlist.key)
        assertEquals(3, store.snapshot().songs.size)
        store.remove("song:" + b.id)
        assertNull(store.audio(b.id))
        assertEquals(2, store.snapshot().songs.size)
        store.remove("list:second")
        assertNull(store.audio(c.id))
        assertEquals(a.id, store.snapshot().songs.single().id)
    }

    @Test fun pathsAreRestrictedAndTempFilesCanBeReclaimed() {
        val store = OfflineStore(folder.root)
        File(folder.root, "pending-interrupted.part").writeText("incomplete")
        store.clean()
        assertTrue(folder.root.listFiles()!!.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { store.saveTrack("../invalid!") { fail() } }
        assertNull(store.audio("a/b"))
        assertThrows(IOException::class.java) { store.saveTrack(a.id) {} }
    }

    private fun row(q: QItem, entry: String, grey: Boolean = false) =
        MusicItem(MusicItem.Type.SONG, if (grey) "" else q.id, q.title, q.channel, q.thumb,
            unavailableId = if (grey) q.id else "", playlistEntryId = entry)

    @Test fun playlistContinuesBeyondTheVisiblePageAndKeepsGreySongsAndRepeats() {
        val cursor = MusicCursor("start", null, "", false)
        val page = MusicPage("Test", "", null, listOf(MusicSection("", listOf(row(a, "1")), true)),
            listOf(a), continuation = cursor)
        var calls = 0
        val set = OfflineSet.playlist("id", page, { true }) {
            calls++
            if (it.local == "start") listOf(row(a, "1"), row(b, "2", true)) to cursor.copy(local = "next")
            else listOf(row(a, "3"), MusicItem(MusicItem.Type.SONG, "", "Unknown", "", null)) to null
        }
        assertEquals(2, calls)
        assertEquals(playlist.rows.map { it.id }, set.rows.map { it.id })
        assertEquals(1, set.unavailable)
        assertThrows(IOException::class.java) {
            OfflineSet.playlist("id", page, { true }) { emptyList<MusicItem>() to it }
        }
    }

    @Test fun entireAffectedFileIsWrittenExactlyOncePerRange() {
        val audio = ByteArray(3_395_502) { (it % 239).toByte() }
        "ftyp".toByteArray().copyInto(audio, 4)
        val out = ByteArrayOutputStream()
        copySong(audio.size.toLong(), out, { true }) { start, size ->
            assertEquals(out.size().toLong(), start)
            assertTrue(size <= 262144)
            audio.copyOfRange(start.toInt(), start.toInt() + size)
        }
        assertArrayEquals(audio, out.toByteArray())
    }

    @Test fun rejectsTruncationErrorPagesAndCancellation() {
        val out = ByteArrayOutputStream()
        assertThrows(EOFException::class.java) { copySong(4096, out, { true }) { _, _ -> ByteArray(8) } }
        assertThrows(IOException::class.java) { copySong(4096, out, { true }) { _, n -> ByteArray(n) } }
        assertThrows(CancellationException::class.java) { copySong(4096, out, { false }) { _, _ -> error("network") } }
        assertEquals(0, out.size())
    }

    @Test fun midTrackFailuresAreNotStartupFailures() {
        val interruption = MusicInterruption()
        assertTrue(interruption.started(1, 0, 1048576))
        assertTrue(interruption.started(2, 62123, null))
        assertFalse(interruption.started(3, 0, 0))
        assertFalse(interruption.started(4, 0, null))
    }

    @Test fun failedRetryAtZeroProtectsOnlyTheInterruptedSelection() {
        val interruption = MusicInterruption()
        assertTrue(interruption.started(1, 65120, 1048576))
        assertTrue(interruption.started(1, 0, 0))
        assertFalse(interruption.started(2, 0, 0))
    }
}
