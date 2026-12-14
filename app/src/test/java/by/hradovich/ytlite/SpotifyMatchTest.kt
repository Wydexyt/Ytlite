package by.hradovich.ytlite

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyMatchTest {
    @Test
    fun ranksOriginalUsingRussianAndEnglishMetadata() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Ёлка — всё", "Beyoncé; Андрей", "Зелёный", 201_300)
        val wrongArtist = song("other", "Елка - Все", "Песня • Another Artist • Зеленый • 3:21")
        val otherAlbum = song("collection", "Елка - Все", "Song • Beyoncé & Андрей • Hits • 3:21")
        val original = song("original", "Елка - Все", "Песня • Андрей, Beyonce • Зеленый • 3:21")

        val matches = SpotifyMatch.rank(entry, listOf(wrongArtist, otherAlbum, original))

        assertEquals(listOf("original", "collection"), matches.map { it.item.id })
        assertTrue(matches.first().confident)
    }

    @Test
    fun keepsTheRicherDuplicateAndFiltersOtherTypes() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", "Release", 180_000)
        val card = song("same", "Title", "Song • Artist")
        val row = song("same", "Title", "Artist • Release • 3:00")
        val album = MusicItem(MusicItem.Type.ALBUM, "album", "Title", "Album • Artist", null)

        val matches = SpotifyMatch.rank(entry, listOf(album, card, row))

        assertEquals(listOf(SpotifyCandidate(row, true)), matches)
    }

    @Test
    fun dropsAlternateRecordingsInsteadOfProposingThemForReview() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", durationMs = 180_000)
        val matches = SpotifyMatch.rank(entry, listOf(
            song("live", "Title (Live)", "Song • Artist • 3:00"),
            song("remix", "Title - Remix", "Song • Artist • 3:00"),
            song("cover", "Title", "Song • Artist • Hits (Cover Versions) • 3:00"),
            song("concert", "Title", "Песня • Artist • Концерт в Москве • 3:00"),
            song("video", "Title", "Видео • Artist • 3:00"),
            song("differentLength", "Title", "Song • Artist • 3:15"),
        ))

        assertTrue(matches.isEmpty())
    }

    @Test
    fun matchesAnExplicitLiveVersionAndFeaturedArtists() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title (feat. Guest) - Live", "Artist; Guest", durationMs = 180_000)
        val live = song("live", "Title (Live)", "Song • Artist • Guest • 3:00")
        val original = song("original", "Title", "Song • Artist & Guest • 3:00")

        val matches = SpotifyMatch.rank(entry, listOf(original, live))

        assertEquals(listOf(SpotifyCandidate(live, true)), matches)
    }

    @Test
    fun disputesSimilarMatchesWithConflictingReleaseOrDuration() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", durationMs = 180_000)
        val releaseA = song("a", "Title", "Song • Artist • Release A • 2:57")
        val releaseB = song("b", "Title", "Song • Artist • Release B • 3:03")
        val sameReleaseOtherDuration = song("c", "Title", "Song • Artist • Release A • 3:03")

        assertTrue(SpotifyMatch.rank(entry, listOf(releaseA, releaseB)).none { it.confident })
        assertTrue(SpotifyMatch.rank(entry, listOf(releaseA, sameReleaseOtherDuration)).none { it.confident })
        assertEquals(SpotifyCandidate(releaseB, true), SpotifyMatch.rank(
            entry.copy(album = "Release B"), listOf(releaseA, releaseB),
        ).first())
    }

    @Test
    fun matchesAlbumByTitleAndArtistAndArtistByName() {
        val wanted = MusicItem(MusicItem.Type.ALBUM, "wanted", "Release", "Альбом • Artist • 2026", null)
        val other = MusicItem(MusicItem.Type.ALBUM, "other", "Release", "Album • Other Artist • 2026", null)
        val artist = MusicItem(MusicItem.Type.ARTIST, "artist", "Artist", "Исполнитель • 100 подписчиков", null)
        val items = listOf(other, artist, wanted)

        assertEquals(listOf(SpotifyCandidate(wanted, true), SpotifyCandidate(other, false)), SpotifyMatch.rank(
            SpotifyEntry(SpotifyKind.ALBUM, "Release", "Artist"), items,
        ))
        assertEquals(listOf(SpotifyCandidate(artist, true)), SpotifyMatch.rank(
            SpotifyEntry(SpotifyKind.ARTIST, "Artist"), items,
        ))
    }

    @Test
    fun rockstarTutorialIsNotOfferedAndJapaneseTitleIsNotAutoSelected() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "ROCKSTAR", "Ado", "Ado's Best Adobum")
        val tutorial = song("tutorial", "Ado - ROCKSTAR Piano Tutorial", "Video • Piano Lessons")
        val localized = song("X6xXbRSt5bs", "ロックスター", "Song • Ado")
        val live = song("live", "ROCKSTAR (Live)", "Song • Ado")
        val result = SpotifyMatch.rank(entry, listOf(tutorial, localized, live))
        assertTrue(result.isEmpty())
    }

    @Test
    fun exportifyRowDoesNotPickOtherSongsCoversOrClips() {
        val entry = SpotifyFiles.parse("Ado.csv", """
            Track Name,Artist Name(s),Album Name,Duration (ms)
            ROCKSTAR,Ado,Ado's Best Adobum,223154
        """.trimIndent()).single()
        val row = ImportRow(1, entry, MatchState.PENDING, null)
        val wrong = listOf(
            song("other", "踊 - Odo", "Ado • Kyougen • 3:31"),
            song("another", "ROCKSTAR", "Other • Ado's Best Adobum • 3:44"),
            song("cover", "ROCKSTAR (Cover)", "Ado • Ado's Best Adobum • 3:44"),
            song("live", "ROCKSTAR (Live)", "Ado • Ado's Best Adobum • 3:44"),
            song("medley", "Other Song - ROCKSTAR", "Ado • Ado's Best Adobum • 3:44"),
            song("clip", "ROCKSTAR", "Видео • Ado • 3:44"),
            MusicItem(MusicItem.Type.SONG, "mv", "ROCKSTAR", "Ado • 3:44", null, videoType = "MUSIC_VIDEO_TYPE_OMV"),
        )
        val missing = row.matched(SpotifyMatch.searchWithGuestFallback(entry, { wrong }, { wrong }))
        assertEquals(MatchState.MISSING, missing.state)
        assertEquals(null, missing.item)
        val studio = song("X6xXbRSt5bs", "ロックスター - ROCKSTAR", "Ado • Ado's Best Adobum • 3:44")
        val match = row.matched(SpotifyMatch.searchWithGuestFallback(entry, { wrong }, { listOf(studio) }))
        assertEquals(MatchState.FOUND, match.state)
        assertSame(studio, match.item)
        assertTrue(SpotifyMatch.rank(entry, wrong, editedQuery = true).none { it.item.id in setOf("mv", "clip") })
    }

    @Test
    fun sharedVersionOrTranslationDoesNotJoinDifferentSongs() {
        for (suffix in listOf("Live", "English Version", "Translation")) {
            val entry = SpotifyEntry(SpotifyKind.TRACK, "Песня - $suffix", "Artist")
            val other = song("other", "Другая - $suffix", "Artist • 3:44")
            assertTrue(SpotifyMatch.rank(entry, listOf(other)).isEmpty())
        }
        assertFalse(RecordingNames.bilingualMatch("Live", "Песня - Live"))
    }

    @Test
    fun unavailableSearchResultSurvivesWithoutPlaylistButNeverOverridesAvailableAudio() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "ROCKSTAR", "Ado")
        val blocked = song("", "ROCKSTAR", "Ado • Ado's Best Adobum • 3:44")
        val clip = song("", "ROCKSTAR", "Ado • 3:51")
        val available = song("studio", "ROCKSTAR", "Ado • Ado's Best Adobum • 3:44")
        val missing = SpotifyMatch.searchWithGuestFallback(entry, { listOf(clip, blocked) },
            { emptyList() }, includeUnavailable = true)
        assertEquals(SpotifyCandidate(blocked, false), missing.single())
        val found = SpotifyMatch.searchWithGuestFallback(entry, { listOf(blocked) },
            { listOf(available) }, includeUnavailable = true)
        assertEquals(SpotifyCandidate(available, true), found.first())
    }

    @Test
    fun usesGuestOnlyWhenPrimaryHasNoConfidentMatch() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "ROCKSTAR", "Ado")
        val original = song("X6xXbRSt5bs", "ROCKSTAR", "Song • Ado")
        val tutorial = song("tutorial", "ROCKSTAR (Piano Tutorial)", "Video • Piano Lessons")
        assertEquals(listOf(SpotifyCandidate(original, true)), SpotifyMatch.searchWithGuestFallback(
            entry, { listOf(original) }, { error("guest must not be queried") },
        ))
        assertEquals(listOf(SpotifyCandidate(original, true)), SpotifyMatch.searchWithGuestFallback(
            entry, { listOf(tutorial) }, { listOf(original) },
        ))
        assertTrue(SpotifyMatch.searchWithGuestFallback(
            entry, { listOf(tutorial) }, { throw IOException("guest search failed") },
        ).isEmpty())
    }

    @Test
    fun usesGuestWhenPrimarySearchFails() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist")
        val original = song("original", "Title", "Song • Artist")

        assertEquals(listOf(SpotifyCandidate(original, true)), SpotifyMatch.searchWithGuestFallback(
            entry, { throw IllegalStateException("primary response failed") }, { listOf(original) },
        ))
    }

    @Test
    fun propagatesSearchErrorWhenNeitherSearchSucceeds() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist")
        val primaryError = IOException("primary search failed")
        val guestError = IOException("guest search failed")

        assertSame(guestError, assertThrows(IOException::class.java) {
            SpotifyMatch.searchWithGuestFallback(entry, { throw primaryError }, { throw guestError })
        })
        assertSame(primaryError, assertThrows(IOException::class.java) {
            SpotifyMatch.searchWithGuestFallback(entry, { throw primaryError }, alwaysSearchGuest = true)
        })
    }

    @Test
    fun guestCanResolveAmbiguousPrimaryMatches() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", "Original", 180_000)
        val releaseA = song("a", "Title", "Song • Artist • Release A • 3:00")
        val releaseB = song("b", "Title", "Song • Artist • Release B • 3:00")
        val original = song("original", "Title", "Song • Artist • Original • 3:00")

        val matches = SpotifyMatch.searchWithGuestFallback(entry, { listOf(releaseA, releaseB) }, { listOf(original) })

        assertEquals(SpotifyCandidate(original, true), matches.first())
        assertEquals(setOf(original, releaseA, releaseB), matches.map { it.item }.toSet())
    }

    @Test
    fun manualSearchAddsGuestCandidatesEvenWithAConfidentPrimaryMatch() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", durationMs = 180_000)
        val releaseA = song("a", "Title", "Song • Artist • Release A • 3:00")
        val releaseB = song("b", "Title", "Song • Artist • Release B • 3:00")

        val matches = SpotifyMatch.searchWithGuestFallback(
            entry, { listOf(releaseA) }, { listOf(releaseB, releaseA) }, alwaysSearchGuest = true,
        )

        assertEquals(listOf(SpotifyCandidate(releaseA, false), SpotifyCandidate(releaseB, false)), matches)
    }

    private fun song(id: String, title: String, subtitle: String) =
        MusicItem(MusicItem.Type.SONG, id, title, subtitle, null)
}
