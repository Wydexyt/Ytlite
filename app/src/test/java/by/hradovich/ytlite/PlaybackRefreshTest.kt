package by.hradovich.ytlite

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackRefreshTest {
    private val dash = Resolved(listOf(Src("video", "<MPD/>")), null, "", "", null)
    private val live = Resolved(emptyList(), null, "", "", null,
        live = listOf(LiveManifest("live", MimeTypes.APPLICATION_MPD)))

    @Test
    fun staticDashKeepsPositionEvenInFirstMinute() {
        assertEquals(32_450L, dash.positionAfterRefresh(dash, 32_450L))
        assertEquals(4_000L, dash.positionAfterRefresh(dash, 4_000L))
    }

    @Test
    fun liveTimelineDoesNotCarryOverToRecording() {
        assertEquals(C.TIME_UNSET, live.positionAfterRefresh(live, 32_450L))
        assertEquals(C.TIME_UNSET, dash.positionAfterRefresh(live, 32_450L))
        assertEquals(C.TIME_UNSET, live.positionAfterRefresh(dash, 32_450L))
    }
}
