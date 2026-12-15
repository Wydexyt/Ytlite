package by.hradovich.ytlite

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException

@UnstableApi
class AudioChunksTest {
    private val chunk = 256 * 1024L
    private val ranges = mutableListOf<LongRange>()
    private val unknown = C.LENGTH_UNSET.toLong()

    private fun read(total: Long, position: Long, requested: Long, size: Long) {
        var next = position
        var end = position
        val reader = DataReader { bytes, offset, length ->
            val count = minOf(length, 7901)
            assertTrue(next + count <= end)
            for (i in 0 until count) bytes[offset + i] = (next++ % 251).toByte()
            count
        }
        val file = AudioChunks(total, position, requested, reader) { offset, length ->
            assertEquals(next, position + offset)
            assertTrue(length in 1..chunk)
            end = next + length
            assertTrue(end <= total)
            ranges.add(next until end)
        }
        assertEquals(size, file.length)
        val buffer = ByteArray(16000)
        var verified = position
        while (true) {
            assertEquals(0, file.read(buffer, 7, 0))
            val n = file.read(buffer, 7, buffer.size - 7)
            if (n == C.RESULT_END_OF_INPUT) break
            assertTrue(n > 0)
            for (i in 0 until n) assertEquals((verified++ % 251).toByte(), buffer[7 + i])
        }
        assertEquals(position + size, verified)
        assertEquals(C.RESULT_END_OF_INPUT, file.read(buffer, 0, 1))
    }

    @Test
    fun fullPlaybackHasNoGapsOrUnboundedRequestsForAffectedTracks() {
        for (total in listOf(4_184_473L, 4_118_816L, 3_150_798L)) {
            ranges.clear()
            read(total, 0, unknown, total)
            assertEquals(0L until chunk, ranges.first())
            assertEquals(total - 1, ranges.last().last)
            assertEquals((total + chunk - 1) / chunk, ranges.size.toLong())
        }
    }

    @Test
    fun seekAndFiniteReadKeepAbsoluteOffsets() {
        read(3_150_798, 790_233, chunk + 37, chunk + 37)
        assertEquals(listOf(790_233L..1_052_376L, 1_052_377L..1_052_413L), ranges)
        ranges.clear()
        read(1024, 998, 600, 26)
        assertEquals(listOf(998L..1023L), ranges)
    }

    @Test
    fun exactEndAndOutOfBoundsDoNotOpenAnotherRequest() {
        read(chunk, 0, unknown, chunk)
        assertEquals(1, ranges.size)
        ranges.clear()
        read(chunk, chunk, unknown, 0)
        assertThrows(DataSourceException::class.java) { read(chunk, chunk + 1, unknown, 0) }
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun truncatedResponseIsNotSilentlyTreatedAsSongEnd() {
        val file = AudioChunks(1000, 0, unknown, DataReader { _, _, _ -> C.RESULT_END_OF_INPUT }) { _, _ -> }
        assertThrows(EOFException::class.java) { file.read(ByteArray(16), 0, 16) }
    }
}
