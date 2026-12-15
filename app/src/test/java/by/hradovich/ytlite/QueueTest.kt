package by.hradovich.ytlite

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueTest {
    @After
    fun resetQueue() {
        Queue.endSession()
    }

    @Test
    fun failedMusicOnlyAdvancesWithinTheCurrentQueue() {
        val next = item("next")
        val video = item("video", music = false)
        Queue.startMusic(listOf(next), listOf(next), shuffle = false)
        val session = Queue.musicSession
        Queue.addLast(video)
        assertEquals(next, Queue.pollMusic(session))
        assertEquals(null, Queue.pollMusic(session))
        assertEquals(video, Queue.items.single())
        Queue.startMusic(listOf(next), listOf(next), shuffle = false)
        assertEquals(null, Queue.pollMusic(session))
        assertEquals(next, Queue.items.single())
    }

    @Test
    fun continuingPlaylistAddsHiddenTracksOnlyToTheSessionThatStartedIt() {
        val first = item("C7YQq-nup3A")
        val later = item("X6xXbRSt5bs")
        Queue.startMusic(listOf(first), emptyList(), shuffle = true)
        val session = Queue.musicSession
        Queue.extendMusic(session, listOf(later, later))
        Queue.setShuffle(false)
        assertEquals(listOf(first, later, later), Queue.source)
        assertEquals(later, Queue.poll())
        assertEquals(later, Queue.poll())
        assertTrue(Queue.items.isEmpty())
        Queue.startMusic(listOf(first), emptyList(), shuffle = false)
        Queue.extendMusic(session, listOf(later))
        assertEquals(listOf(first), Queue.source)
        assertTrue(Queue.items.isEmpty())
    }

    @Test
    fun leavingMusicPreservesExplicitQueueEntries() {
        val video = item("video", music = false)
        val current = item("current")
        val manualNext = item("manual-next")
        val manualLast = item("manual-last")
        val manualBatch = item("manual-batch")
        val automatic = item("automatic")
        val radio = item("radio")
        Queue.startMusic(
            listOf(current, manualNext, manualLast, manualBatch, automatic),
            listOf(manualNext, manualLast, manualBatch, automatic),
            shuffle = true,
        )
        Queue.addNext(manualNext)
        Queue.addLast(video)
        Queue.addLast(manualLast)
        Queue.addAll(listOf(manualBatch))
        Queue.addRadio(listOf(radio, manualNext, radio))
        assertEquals(listOf(manualNext, automatic, video, manualLast, manualBatch, radio), Queue.items)
        Queue.move(5, 0)
        Queue.addNext(item("from-history"), automaticMusic = true)
        val previouslyPlayedVideo = current.copy(music = false)
        Queue.played(previouslyPlayedVideo)
        Queue.played(current)

        Queue.leaveMusic()

        assertEquals(listOf(manualNext, video, manualLast, manualBatch), Queue.items)
        assertEquals(listOf(previouslyPlayedVideo), Queue.history)
        assertTrue(Queue.source.isEmpty())
        assertFalse(Queue.shuffled)
    }

    @Test
    fun leavingMusicPreservesTheNewVideoPlaylist() {
        val track = item("track")
        val video = item("video", music = false)
        Queue.startMusic(listOf(track), listOf(track), shuffle = true)
        Queue.replace(listOf(video))

        Queue.leaveMusic()

        assertEquals(listOf(video), Queue.items)
        assertTrue(Queue.source.isEmpty())
        assertFalse(Queue.shuffled)
    }

    @Test
    fun startingMusicReplacesTheQueueAndUsesTheGivenOrder() {
        val old = item("old")
        val manual = item("manual")
        val first = item("first")
        val second = item("second")
        Queue.startMusic(listOf(old), listOf(old), shuffle = false)
        Queue.addNext(item("old-manual"))
        Queue.addRadio(listOf(item("old-radio")))

        Queue.startMusic(listOf(first, second), listOf(second, first), shuffle = true)

        assertEquals(listOf(first, second), Queue.source)
        assertEquals(listOf(second, first), Queue.items)
        assertTrue(Queue.shuffled)
        Queue.addLast(manual)
        Queue.move(2, 1)
        Queue.setShuffle(false)
        assertEquals(listOf(first, manual, second), Queue.items)
        Queue.removeAt(0)
        assertEquals(manual, Queue.poll())
        Queue.leaveMusic()
        assertTrue(Queue.items.isEmpty())
    }

    @Test
    fun clearingQueueDropsRepeatSourceAndKeepsPlaybackHistory() {
        val track = item("track")
        Queue.startMusic(listOf(track), emptyList(), shuffle = true)
        Queue.played(track)
        val session = Queue.musicSession

        Queue.clear()

        assertTrue(Queue.items.isEmpty())
        assertTrue(Queue.source.isEmpty())
        assertFalse(Queue.shuffled)
        assertEquals(listOf(track), Queue.history)
        assertTrue(Queue.musicSession > session)
    }

    @Test
    fun endingSessionResetsQueueAndHistory() {
        val track = item("track")
        Queue.startMusic(listOf(track), listOf(track), shuffle = true)
        Queue.addLast(item("manual"))
        Queue.played(item("video", music = false))
        Queue.played(track)

        Queue.endSession()

        assertTrue(Queue.items.isEmpty())
        assertTrue(Queue.source.isEmpty())
        assertTrue(Queue.history.isEmpty())
        assertFalse(Queue.shuffled)
    }

    private fun item(id: String, music: Boolean = true) = QItem(id, id, "", null, music)
}
