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

        assertEquals(listOf("original", "collection", "other"), matches.map { it.item.id })
        assertTrue(matches.first().confident)
        assertFalse(matches.last().confident)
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
    fun keepsAlternateRecordingSuggestionsUnconfirmed() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title", "Artist", durationMs = 180_000)
        val matches = SpotifyMatch.rank(entry, listOf(
            song("live", "Title (Live)", "Song • Artist • 3:00"),
            song("remix", "Title - Remix", "Song • Artist • 3:00"),
            song("cover", "Title", "Song • Artist • Hits (Cover Versions) • 3:00"),
            song("concert", "Title", "Песня • Artist • Концерт в Москве • 3:00"),
            song("video", "Title", "Видео • Artist • 3:00"),
            song("differentLength", "Title", "Song • Artist • 3:15"),
        ))

        assertEquals(6, matches.size)
        assertTrue(matches.none { it.confident })
    }

    @Test
    fun matchesAnExplicitLiveVersionAndFeaturedArtists() {
        val entry = SpotifyEntry(SpotifyKind.TRACK, "Title (feat. Guest) - Live", "Artist; Guest", durationMs = 180_000)
        val live = song("live", "Title (Live)", "Song • Artist • Guest • 3:00")
        val original = song("original", "Title", "Song • Artist & Guest • 3:00")

        val matches = SpotifyMatch.rank(entry, listOf(original, live))

        assertEquals(listOf(SpotifyCandidate(live, true), SpotifyCandidate(original, false)), matches)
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
        assertEquals(setOf(localized.id, live.id), result.map { it.item.id }.toSet())
        assertTrue(result.none { it.confident })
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
