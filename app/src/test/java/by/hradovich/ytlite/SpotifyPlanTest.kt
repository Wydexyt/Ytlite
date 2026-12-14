package by.hradovich.ytlite

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SpotifyPlanTest {
    private val source = SpotifyEntry(SpotifyKind.TRACK, "Трек", "Artist", "Album", 182000, "My Mix")
    private val song = MusicItem(MusicItem.Type.SONG, "id", "Трек", "Artist • Album • 3:02", null)
    private val row = ImportRow(1, source, MatchState.PENDING, null)
    private val calls = mutableListOf<Pair<String, JSONObject>>()
    private val transfer = SpotifyTransfer({ endpoint, body ->
        calls += endpoint to body
        JSONObject().put("status", "STATUS_SUCCEEDED").put("playlistId", "PL123")
    }, { MusicPage("Album", "", null, emptyList(), emptyList(), savePlaylistId = "album-id") })

    @Test
    fun manualChoiceSurvivesRoundTripAndDoesNotDependOnPlaylist() {
        val key = SpotifyData.source(source)
        assertEquals(key, SpotifyData.source(source.copy(playlist = "Other")))
        assertEquals(source, SpotifyData.entry(key, source.playlist))
        val item = SpotifyData.decode(SpotifyData.encode(song))
        assertEquals(song.id, item.id)
        assertEquals(song.type, item.type)
        assertNull(item.thumb)
        val pick = row.chosen(item)
        assertEquals(MatchState.FOUND, pick.state)
        assertEquals(pick.destinationKey(), row.copy(id = 3).chosen(song).destinationKey())
        assertNotEquals(pick.destinationKey(), pick.copy(entry = source.copy(playlist = "B")).destinationKey())
    }

    @Test
    fun samePlaylistTitleDoesNotMergeSeparateLists() {
        val playlist = """{"name":"Mix","items":[{"track":{"trackName":"Song","artistName":"Band"}}]}"""
        val entries = SpotifyFiles.parse("Playlist1.json", """{"playlists":[$playlist,$playlist]}""")
        val first = row.copy(entry = entries.first()).chosen(song)
        val second = row.copy(entry = entries.last()).chosen(song)
        assertEquals(first.entry.playlist, second.entry.playlist)
        assertNotEquals(first.playlistKey(), second.playlistKey())
        assertNotEquals(first.destinationKey(), second.destinationKey())
    }

    @Test
    fun identicallyNamedArtistsNeedReviewBeforeSubscription() {
        val artist = SpotifyEntry(SpotifyKind.ARTIST, "Artist")
        val options = listOf("UC1", "UC2").map { MusicItem(MusicItem.Type.ARTIST, it, "Artist", "", null) }
        assertEquals(MatchState.REVIEW, row.copy(entry = artist).matched(SpotifyMatch.rank(artist, options)).state)
    }

    @Test
    fun uncertainOrMissingTracksAreNeverWritten() {
        val review = row.matched(listOf(SpotifyCandidate(song, false)))
        assertEquals(MatchState.REVIEW, review.state)
        val missing = row.matched(emptyList())
        assertEquals(MatchState.MISSING, missing.state)
        for (blocked in listOf(row, review, missing, review.chosen(null), review.copy(state = MatchState.SAVED))) {
            assertThrows(IllegalArgumentException::class.java) { transfer.send(blocked, null) }
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun createsPrivatePlaylistOnceAndAppendsInFileOrder() {
        val first = row.matched(SpotifyMatch.rank(source, listOf(song)))
        val playlistId = transfer.send(first, null)
        assertEquals("PL123", playlistId)
        val second = MusicItem(MusicItem.Type.SONG, "second", "B", "Artist", null)
        assertNull(transfer.send(row.chosen(second), playlistId))
        assertEquals(listOf("playlist/create", "browse/edit_playlist"), calls.map { it.first })
        val create = calls[0].second
        assertEquals("PRIVATE", create.getString("privacyStatus"))
        assertEquals("My Mix", create.getString("title"))
        assertEquals("id", create.getJSONArray("videoIds").getString(0))
        assertEquals("PL123", calls[1].second.getString("playlistId"))
        assertEquals("second", calls[1].second.getJSONArray("actions").getJSONObject(0).getString("addedVideoId"))
    }

    @Test
    fun libraryActionsHaveDistinctTargets() {
        transfer.send(row.copy(entry = source.copy(playlist = "")).chosen(song), null)
        val album = MusicItem(MusicItem.Type.ALBUM, "browse", "Album", "", null)
        val artist = MusicItem(MusicItem.Type.ARTIST, "UCartist", "Artist", "", null)
        transfer.send(row.copy(entry = SpotifyEntry(SpotifyKind.ALBUM, "Album")).chosen(album), null)
        transfer.send(row.copy(entry = SpotifyEntry(SpotifyKind.ARTIST, "Artist")).chosen(artist), null)
        assertEquals("id", calls[0].second.getJSONObject("target").getString("videoId"))
        assertEquals("album-id", calls[1].second.getJSONObject("target").getString("playlistId"))
        assertEquals("subscription/subscribe", calls[2].first)
        assertEquals("UCartist", calls[2].second.getJSONArray("channelIds").getString(0))
    }

    @Test
    fun rejectsApiFailureEvenOnHttpSuccess() {
        for (result in listOf(JSONObject(), JSONObject().put("status", "STATUS_FAILED"), JSONObject().put("error", "reason"))) {
            val fail = SpotifyTransfer({ _, _ -> result }, { error("unexpected") })
            assertThrows(IOException::class.java) { fail.send(row.chosen(song), "existing") }
        }
    }
}
