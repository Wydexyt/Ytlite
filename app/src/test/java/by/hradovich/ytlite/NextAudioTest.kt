package by.hradovich.ytlite

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executor

@UnstableApi
class NextAudioTest {
    private val source = Resolved(emptyList(), Src("url", null), "", "", null)
    private val bytes = ByteArray(NextAudio.LIMIT) { (it % 251).toByte() }
    private val tasks = ArrayList<Runnable>()
    private val executor = Executor { tasks += it }

    @Test fun onlyTheHeadIsPreparedAndItCanBeConsumedOnce() {
        val seen = mutableListOf<String>()
        val warm = NextAudio(executor) { id, _ -> seen += id; source to bytes }
        warm.schedule("old", 1)
        warm.schedule("next", 1)
        warm.schedule("next", 1)
        tasks.forEach { it.run() }
        assertEquals(listOf("next"), seen)
        assertNull(warm.take("old", 1, source))
        assertNull(warm.take("next", 2, source))
        assertSame(bytes, warm.take("next", 1, source))
        assertNull(warm.take("next", 1, source))
    }

    @Test fun lateReadsCannotReplaceANewSelectionOrSurviveClear() {
        lateinit var warm: NextAudio
        var cancelled = false
        warm = NextAudio(executor) { id, active ->
            if (id == "first") {
                warm.schedule("other", 2)
                cancelled = !active()
            }
            source to bytes
        }
        warm.schedule("first", 1)
        tasks.first().run()
        assertTrue(cancelled)
        assertNull(warm.take("first", 1, source))
        tasks.last().run()
        warm.clear()
        assertNull(warm.take("other", 2, source))
    }

    @Test fun immediateSkipDoesNotWaitAndChangedSourcesCannotUseOldBytes() {
        val warm = NextAudio(executor) { _, _ -> source to bytes }
        warm.schedule("song", 1)
        assertNull(warm.take("song", 1, source))
        tasks.single().run()
        assertNull(warm.take("song", 1, source))
        warm.schedule("song", 2)
        tasks.last().run()
        val renewed = Resolved(emptyList(), Src("new", null), "", "", null)
        assertNull(warm.take("song", 2, renewed))
    }

    @Test fun aFailedPreloadDoesNotStopTheNextOne() {
        val warm = NextAudio(executor) { id, _ ->
            if (id == "missing") throw IOException()
            source to bytes
        }
        warm.schedule("missing", 1)
        tasks.last().run()
        assertNull(warm.take("missing", 1, source))
        warm.schedule("available", 1)
        tasks.last().run()
        assertSame(bytes, warm.take("available", 1, source))
    }

    @Test fun pausedQueueKeepsTheSameHeadButDoesNotFetchANewOne() {
        val warm = NextAudio(executor) { _, _ -> source to bytes }
        warm.schedule("song", 1)
        tasks.single().run()
        warm.schedule("song", 1, playing = false)
        assertSame(bytes, warm.take("song", 1, source))
        warm.schedule("song", 2)
        tasks.last().run()
        warm.schedule("new", 2, playing = false)
        assertEquals(2, tasks.size)
        assertNull(warm.take("song", 2, source))
    }

    private fun verifyRead(position: Int, length: Int?, expectedOpens: Int) {
        val file = ByteArray(bytes.size + 70000) { (it % 251).toByte() }
        var opens = 0
        var next = -1
        val network = DataReader { buffer, offset, count ->
            assertTrue(next >= bytes.size)
            val n = minOf(count, file.size - next, 1741)
            if (n == 0) C.RESULT_END_OF_INPUT else {
                file.copyInto(buffer, offset, next, next + n)
                next += n
                n
            }
        }
        val result = ByteArrayOutputStream()
        val reader = PrefixReader(bytes, position, (length ?: C.LENGTH_UNSET).toLong(), network) { consumed ->
            opens++
            next = position + consumed.toInt()
            assertEquals(bytes.size, next)
            assertEquals(bytes.size - position, result.size())
        }
        val buf = ByteArray(8197)
        while (true) {
            assertEquals(0, reader.read(buf, 7, 0))
            val n = reader.read(buf, 7, buf.size - 7)
            if (n == C.RESULT_END_OF_INPUT) break
            assertTrue(n > 0)
            result.write(buf, 7, n)
        }
        assertEquals(expectedOpens, opens)
        assertArrayEquals(file.copyOfRange(position, length?.plus(position) ?: file.size), result.toByteArray())
    }

    @Test fun dashAndShortRangesCanStartOffline() {
        verifyRead(0, 4096, 0)
        verifyRead(729, 13522, 0)
        verifyRead(0, bytes.size, 0)
    }

    @Test fun networkContinuesExactlyWhereTheBufferEnds() {
        verifyRead(0, null, 1)
        verifyRead(200, bytes.size + 111, 1)
        verifyRead(bytes.size - 1, 2, 1)
    }
}
