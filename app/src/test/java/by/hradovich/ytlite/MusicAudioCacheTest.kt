package by.hradovich.ytlite

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException

class MusicAudioCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val a = "GtPLYvYeZ_4"
    private val b = "X6xXbRSt5bs"
    private val c = "U8BlNEKq0r8"
    private val bytes = ByteArray(160) { it.toByte() }.apply { "ftyp".toByteArray().copyInto(this, 4) }
    private fun MusicAudioCache.write(id: String) {
        requireNotNull(begin(id, bytes.size.toLong()) { true }).record(0,bytes,0,bytes.size)
    }

    @Test fun outOfOrderDashRangesMustCoverEveryByteAndSurviveReopen() {
        val cache = MusicAudioCache(folder.root, 512)
        val cap = requireNotNull(cache.begin(a,160) { true })
        cap.record(80, bytes, 80, 80)
        cap.close()
        cap.record(0, bytes, 0, 40)
        cap.record(0, bytes, 0, 60)
        cap.close()
        assertNull(cache.audio(a))
        cap.record(60, bytes, 60, 25)
        assertArrayEquals(bytes,MusicAudioCache(folder.root,512).audio(a)!!.readBytes())
        assertEquals(160L,cache.bytes())
        assertEquals(1,folder.root.listFiles()!!.size)
    }

    @Test fun aTrackAppearingInMultipleListsIsPinnedOnlyOnceWithoutNetwork() {
        val cache = MusicAudioCache(folder.newFolder("playing"),512)
        val store = OfflineStore(folder.newFolder("saved"))
        cache.write(a)
        val q = QItem(a,"test","artist",null,true)
        store.save(OfflineSet("list:first","First",listOf(q,q)))
        store.save(OfflineSet("list:second","Second",listOf(q)))
        assertTrue(cache.pin(a,store))
        assertTrue(cache.pin(a,store))
        assertNull(cache.audio(a))
        cache.configure(0, clear = true)
        val snapshot = store.snapshot()
        assertEquals(1,snapshot.songs.size)
        assertEquals(3,snapshot.sets.sumOf { it.tracks.size })
        assertEquals(160L,snapshot.bytes)
        store.remove("list:first")
        assertArrayEquals(bytes,store.audio(a)!!.readBytes())
    }

    @Test fun explicitDownloadAndPreviousStreamCannotOverwriteNewSource() {
        val cache = MusicAudioCache(folder.root, 512)
        val old = cache.begin(a,160) { true }!!
        old.record(0,bytes,0,40)
        val fresh = cache.begin(a,160) { true }!!
        old.record(40,bytes,40,120)
        fresh.record(40,bytes,40,120)
        assertNull(cache.audio(a))
        fresh.record(0,bytes,0,40)
        assertArrayEquals(bytes,cache.audio(a)!!.readBytes())
        cache.begin(b,160) { false }!!.record(0,bytes,0,160)
        assertNull(cache.audio(b))
    }

    @Test fun lruLimitAndCacheClearLeaveNoPartialFiles() {
        val cache = MusicAudioCache(folder.root, 320)
        cache.write(a)
        cache.write(b)
        cache.audio(b)!!.setLastModified(10000)
        cache.audio(a, touch = true)
        cache.write(c)
        assertNotNull(cache.audio(a))
        assertNull(cache.audio(b))
        assertNotNull(cache.audio(c))
        assertEquals(320L,cache.bytes())
        val partial = cache.begin(b, 160) { true }!!
        partial.record(0,bytes,0,30)
        cache.configure(0)
        partial.record(30,bytes,30,130)
        assertNull(cache.begin(b,160) { true })
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun invalidContainerAndInvalidKeysCannotBeCached() {
        val cache = MusicAudioCache(folder.root,512)
        assertNull(cache.begin("../invalid!",160) {true})
        assertNull(cache.begin(a,513) {true})
        cache.begin(a,160) { true }!!.record(0, ByteArray(160),0,160)
        assertNull(cache.audio(a))
        cache.begin(b,160) { true }!!.record(10,bytes,0,160)
        assertNull(cache.audio(b))
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun serverReturningTheFirstRangeTwiceIsRejected() {
        assertThrows(IOException::class.java) {
            copySong(512L * 1024, ByteArrayOutputStream(), { true }) { _, count -> bytes.copyOf(count) }
        }
    }

    @Test fun sensitiveDetailsAreNotLogged() {
        val e = IOException("https://media.example/audio?token=secret")
        assertEquals("IOException", MusicDownload.describe(e))
        assertEquals("LOGIN_REQUIRED", MusicDownload.describe(MusicVerificationRequired()))
    }
}
