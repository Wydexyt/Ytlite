package by.hradovich.ytlite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicCatalogTest {
    @Test
    fun preservesAccountResultsAndAddsOnlyNewGuestIdentitiesAcrossShelves() {
        val liked = song("one", liked = true)
        val top = section("Лучший результат", liked)
        val songs = MusicSection("Композиции", listOf(song("two")), true, "account-more", "account-next")
        val primary = listOf(top, songs)
        val guest = listOf(
            section("Композиции", song("one"), song("two"), song("three")),
            MusicSection("Альбомы", listOf(item(MusicItem.Type.ALBUM, "one")), false, "guest-more"),
            section("Другая полка", song("three"), song("four"), song("four")),
            section("Полка с дублями", song("one")),
        )

        val merged = MusicCatalog.merge(primary, guest)

        assertEquals(listOf("Лучший результат", "Композиции", "Альбомы", "Другая полка"), merged.map { it.title })
        assertSame(top, merged[0])
        assertTrue(merged[0].items.single().liked)
        assertEquals(listOf("two", "three"), merged[1].items.map { it.id })
        assertEquals("account-more", merged[1].moreId)
        assertEquals("account-next", merged[1].continuation)
        assertEquals(MusicItem.Type.ALBUM, merged[2].items.single().type)
        assertEquals("guest-more", merged[2].moreId)
        assertEquals("four", merged[3].items.single().id)
        assertEquals(listOf("two"), songs.items.map { it.id })
    }

    @Test
    fun insertsTracksAroundSharedNeighborsEvenWhenAlbumShelfTitlesDiffer() {
        val accountTracks = listOf(song("two", liked = true), song("five"))
        val primary = listOf(MusicSection("", accountTracks, true, "account-more", "account-next"))
        val guestTracks = listOf("one", "two", "three", "four", "five", "six").map { song(it) }
        val guest = listOf(MusicSection("Композиции", guestTracks, true))

        val merged = MusicCatalog.merge(primary, guest, album = true).single()

        assertEquals("", merged.title)
        assertEquals("account-more", merged.moreId)
        assertEquals("account-next", merged.continuation)
        assertEquals(listOf("one", "two", "three", "four", "five", "six"), merged.items.map { it.id })
        assertSame(accountTracks[0], merged.items[1])
        assertSame(accountTracks[1], merged.items[4])
        assertEquals(listOf("two", "five"), accountTracks.map { it.id })
    }

    @Test
    fun resolvesUniqueGrayTracksAndKeepsUnmatchedGrayTracksFromBothLists() {
        val primary = listOf(section("Альбом",
            song("one", "First"), song("", "Second"), song("", "Account only"), song("four", "Fourth")))
        val guest = listOf(section("Композиции",
            song("", "First"), song("two", " second "), song("", "Guest only"), song("four", "Fourth")))

        val merged = MusicCatalog.merge(primary, guest, album = true).single().items

        assertEquals(listOf("one", "two", "", "", "four"), merged.map { it.id })
        assertEquals(listOf("First", "Second", "Account only", "Guest only", "Fourth"), merged.map { it.title })
        assertEquals("", primary.single().items[1].id)
    }

    @Test
    fun keepsDistinctIdentitiesAndDoesNotResolveAmbiguousGrayTracks() {
        val primary = listOf(section("Альбом", song("one", "Same"), song("", "Other"), song("four")))
        val guest = listOf(section("Композиции",
            song("two", "Same"), song("three", "Other"), song("five", "Other"), song("four")))

        val merged = MusicCatalog.merge(primary, guest, album = true).single().items

        assertEquals(listOf("one", "", "two", "three", "five", "four"), merged.map { it.id })
    }

    @Test
    fun retainsSeparateGrayRowsInSearch() {
        val primary = listOf(section("Композиции", song("", "First")))
        val guest = listOf(section("Композиции", song("", "Second"), song("", "Third")))

        val merged = MusicCatalog.merge(primary, guest).single().items

        assertEquals(listOf("First", "Second", "Third"), merged.map { it.title })
    }

    private fun section(title: String, vararg items: MusicItem) = MusicSection(title, items.toList(), true)

    private fun song(id: String, title: String = id, liked: Boolean = false) =
        MusicItem(MusicItem.Type.SONG, id, title, "", null, liked = liked)

    private fun item(type: MusicItem.Type, id: String) = MusicItem(type, id, id, "", null)
}
