package by.hradovich.ytlite

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class MusicPlaybackTest {
    @Test
    fun playerRequiresTheRequestedRecordingAndAnAuthenticatedSession() {
        val response = JSONObject("""{"videoDetails":{"videoId":"track"},"playabilityStatus":{"status":"OK"}}""")
        assertSame(response, MusicPlayerResponse.checked("track", response))
        assertThrows(MusicUnavailable::class.java) { MusicPlayerResponse.checked("other", response) }
        response.getJSONObject("playabilityStatus").put("status", "UNPLAYABLE")
        assertThrows(MusicUnavailable::class.java) { MusicPlayerResponse.checked("track", response) }
        response.getJSONObject("playabilityStatus").put("status", "LOGIN_REQUIRED")
        assertThrows(MusicVerificationRequired::class.java) { MusicPlayerResponse.checked("track", response) }
        response.getJSONObject("playabilityStatus").put("status", "OK")
        response.put("responseContext", JSONObject("""{"mainAppWebResponseContext":{"loggedOut":true}}"""))
        assertThrows(MusicVerificationRequired::class.java) { MusicPlayerResponse.checked("track", response) }
    }

    @Test
    fun verificationStopsSearchBeforeAnyOtherTrackIsTried() {
        assertThrows(MusicVerificationRequired::class.java) {
            MusicPlayback.resolve(source, { error("unexpected search") }, { throw MusicVerificationRequired() })
        }
    }

    private val source = MusicItem(MusicItem.Type.SONG, "", "ロックスター - ROCKSTAR",
        "Ado • Ado's Best Adobum • 3:44", null, unavailableId = "X6xXbRSt5bs")

    @Test
    fun listSelectionKeepsHiddenTracksAndStartsAtTheRightIndexAfterManualCheck() {
        val intro = MusicItem(MusicItem.Type.SONG, "intro", "Intro", "Ado", null)
        val unknown = MusicItem(MusicItem.Type.SONG, "", "Unknown", "Ado", null)
        val outro = MusicItem(MusicItem.Type.SONG, "outro", "Outro", "Ado", null)
        val list = listOf(intro, unknown, source, outro)
        val (all, index) = MusicPlayback.selection(list, intro, intro)
        assertEquals(0, index)
        assertEquals(listOf("intro", "X6xXbRSt5bs", "outro"), all.map { it.id })
        val checked = MusicPlayback.resolve(source, { error("search") }, { true })!!
        val (same, start) = MusicPlayback.selection(list, source, checked)
        assertEquals(all, same)
        assertEquals(1, start)
        val replacement = MusicItem(MusicItem.Type.SONG, "confirmed01", source.title, source.subtitle, null)
        val (changed, position) = MusicPlayback.selection(list, unknown, replacement)
        assertEquals(1, position)
        assertEquals(listOf("intro", "confirmed01", "X6xXbRSt5bs", "outro"), changed.map { it.id })
    }

    @Test
    fun originalIsCheckedFirstWithoutChangingThePlaylist() {
        val result = MusicPlayback.resolve(source, { error("unexpected search") }, { it == "X6xXbRSt5bs" })
        assertEquals("X6xXbRSt5bs", result?.toQueue()?.id)
        assertFalse(source.playable)
    }

    @Test
    fun triesOnlyVerifiedStudioAudioWithMatchingCreditsAndLength() {
        fun song(id: String, title: String, sub: String, type: String = "ATV") =
            MusicItem(MusicItem.Type.SONG, id, title, sub, null, videoType = "MUSIC_VIDEO_TYPE_$type")
        val options = listOf(
            song("hRJpiCZlLX8", "ROCKSTAR", "Ado • 3:44", "OMV"),
            song("uploaded123", "ROCKSTAR", "Ado • 3:44", "UGC"),
            song("different12", "ROCKSTAR", "Ado • 4:00"),
            song("otherartist", "ROCKSTAR", "Other • 3:44"),
            song("anotherlive", "ROCKSTAR (Live)", "Ado • 3:44"),
            song("noplaytime1", "ROCKSTAR", "Ado • Ado's Best Adobum"),
            song("newstudioid", "ROCKSTAR", "Ado • Compilation • 3:43"),
        )
        val attempts = mutableListOf<String>()
        val result = MusicPlayback.resolve(source, { options }) {
            attempts += it
            it != source.unavailableId
        }
        assertEquals(listOf("X6xXbRSt5bs", "newstudioid"), attempts)
        assertSame(options.last(), result)
    }

    @Test
    fun noAccessDoesNotFallThroughToAnotherSong() {
        assertNull(MusicPlayback.resolve(source, { emptyList() }, { false }))
        val unknown = MusicItem(MusicItem.Type.SONG, "", "Title", "", null)
        assertNull(MusicPlayback.resolve(unknown, { error("no credits") }, { error("no ID") }))
    }
}
