package by.hradovich.ytlite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SpotifyFilesTest {
    @Test
    fun exportifyKeepsRecordOrderAndUnplayableTracks() {
        val csv = "\uFEFFTrack URI,Track Name,Artist Name(s),Album Name,Track Duration (ms),Is Playable\r\n" +
            "spotify:track:1,\"One, \"\"Two\"\"\r\nThree\",\"A, B\",\"Disc, Vol. 2\",123456,false\r\n" +
            ",Still Here,,,234567,false\r\n" +
            "\r\n" +
            "spotify:track:1,\"One, \"\"Two\"\"\r\nThree\",\"A, B\",\"Disc, Vol. 2\",123456,false"

        val repeated = SpotifyEntry(
            SpotifyKind.TRACK, "One, \"Two\"\r\nThree", "A, B", "Disc, Vol. 2", 123456, "Road Mix",
        )
        assertEquals(
            listOf(
                repeated,
                SpotifyEntry(SpotifyKind.TRACK, "Still Here", durationMs = 234567, playlist = "Road Mix"),
                repeated,
            ),
            SpotifyFiles.parse("Road Mix.CSV", csv),
        )
    }

    @Test
    fun csvAcceptsReorderedHeaderVariantsAndMissingMetadata() {
        val csv = "duration_ms, Artist Name ,track_title,Album\n" +
            "15000,Band,Song,EP\n" +
            "not a duration,,Other\n" +
            "9000,Band,,EP\n"

        assertEquals(
            listOf(
                SpotifyEntry(SpotifyKind.TRACK, "Song", "Band", "EP", 15000, "Mix"),
                SpotifyEntry(SpotifyKind.TRACK, "Other", playlist = "Mix"),
            ),
            SpotifyFiles.parse("Mix.csv", csv),
        )
    }

    @Test
    fun libraryParsesTracksAlbumsAndArtists() {
        val json = """
            {
                "tracks": [
                    {"track":"Locked Song","artist":"Band","album":"EP","uri":null,"isPlayable":false},
                    {"track":"No Metadata","artist":null,"album":null},
                    {"track":null,"artist":"Band"}
                ],
                "albums": [{"album":"EP","artist":"Band"}],
                "artists": [{"name":"Band"}],
                "shows": [{"name":"Show"}]
            }
        """.trimIndent()

        assertEquals(
            listOf(
                SpotifyEntry(SpotifyKind.TRACK, "Locked Song", "Band", "EP"),
                SpotifyEntry(SpotifyKind.TRACK, "No Metadata"),
                SpotifyEntry(SpotifyKind.ALBUM, "EP", artist = "Band"),
                SpotifyEntry(SpotifyKind.ARTIST, "Band"),
            ),
            SpotifyFiles.parse("YourLibrary.json", "\uFEFF$json"),
        )
    }

    @Test
    fun playlistExportKeepsNamesAndTrackOrder() {
        val json = """
            {
                "playlists": [
                    {
                        "name":"First Mix",
                        "items":[
                            {"track":{"trackName":"Side B","artistName":"Band","albumName":"EP","trackUri":null}},
                            {"track":null,"episode":{"episodeName":"Episode"}},
                            {"track":{"trackName":"Side A","artistName":"Band","albumName":"EP","duration_ms":90000}}
                        ]
                    },
                    {
                        "name":"Second Mix",
                        "items":[{"track":{"trackName":"Side B","artistName":"Band","albumName":"EP"}}]
                    },
                    {
                        "items":[{"track":{"trackName":"Hidden Track"}}]
                    }
                ]
            }
        """.trimIndent()

        assertEquals(
            listOf(
                SpotifyEntry(SpotifyKind.TRACK, "Side B", "Band", "EP", playlist = "First Mix"),
                SpotifyEntry(SpotifyKind.TRACK, "Side A", "Band", "EP", 90000, "First Mix"),
                SpotifyEntry(SpotifyKind.TRACK, "Side B", "Band", "EP", playlist = "Second Mix"),
                SpotifyEntry(SpotifyKind.TRACK, "Hidden Track", playlist = "Playlist1"),
            ),
            SpotifyFiles.parse("Playlist1.json", json),
        )
    }

    @Test
    fun damagedFileErrorsOmitContents() {
        val csvError = assertThrows(IllegalArgumentException::class.java) {
            SpotifyFiles.parse("Mix.csv", "Track Name\n\"Private Song")
        }
        assertEquals("Unclosed CSV field", csvError.message)

        val jsonError = assertThrows(IllegalArgumentException::class.java) {
            SpotifyFiles.parse("YourLibrary.json", "{\"tracks\":[{\"track\": \"Private Song\"")
        }
        assertEquals("Invalid Spotify JSON", jsonError.message)
        assertNull(jsonError.cause)

        assertThrows(IllegalArgumentException::class.java) {
            SpotifyFiles.parse("YourLibrary.json", "{\"tracks\":[]} trailing text")
        }
    }

    @Test
    fun csvReadsARecordNearTheFileSizeLimit() {
        val start = "Track Name,Unused\nSong,"
        val end = "\nOther,"
        val text = start + "x".repeat(8 * 1024 * 1024 - start.length - end.length) + end

        assertEquals(
            listOf(
                SpotifyEntry(SpotifyKind.TRACK, "Song", playlist = "Mix"),
                SpotifyEntry(SpotifyKind.TRACK, "Other", playlist = "Mix"),
            ),
            SpotifyFiles.parse("Mix.csv", text),
        )
    }

    @Test
    fun csvBoundsRecordAndFieldCounts() {
        val manyTracks = "Track Name\n" + "Song\n".repeat(12_000)
        assertEquals(10_001, SpotifyFiles.parse("Mix.csv", manyTracks).size)

        assertThrows(IllegalArgumentException::class.java) {
            SpotifyFiles.parse("Mix.csv", "Track Name\nSong" + ",".repeat(256))
        }
    }
}
