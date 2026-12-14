package by.hradovich.ytlite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRequestsTest {
    @Test
    fun delayedControllerCommandCannotReopenAnEarlierSelection() {
        val requests = PlaybackRequests()
        val firstOpen = requests.begin()
        val secondOpen = requests.begin()
        assertFalse(requests.isPending(firstOpen))
        assertTrue(requests.isPending(secondOpen))
        requests.cancel()
        assertFalse(requests.isPending(secondOpen))
    }

    @Test
    fun lateMusicCannotReplaceVideoOrUnblockAutoplay() {
        val requests = PlaybackRequests()
        val music = requests.begin()
        val video = requests.begin()

        assertFalse(requests.finish(music))
        assertTrue(requests.pending)
        assertTrue(requests.finish(video))
        assertFalse(requests.pending)
        assertFalse(requests.finish(music))
    }

    @Test
    fun closingCancelsPendingTrackAndInvalidatesItsRadio() {
        val requests = PlaybackRequests()
        val track = requests.begin()
        requests.cancel()

        assertFalse(requests.finish(track))
        assertFalse(requests.pending)
        assertNotEquals(track, requests.token)
    }
}
