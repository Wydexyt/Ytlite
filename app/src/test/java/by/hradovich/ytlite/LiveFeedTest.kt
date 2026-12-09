package by.hradovich.ytlite

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFeedTest {
    @Test
    fun showsLiveVideosAndPreservesOrdinaryVideos() {
        val page = InnerTube.parse(JSONObject("""
            {"contents": [
                {"videoRenderer": {
                    "videoId": "active", "title": {"simpleText": "Stream"},
                    "badges": [{"metadataBadgeRenderer": {"style": "BADGE_STYLE_TYPE_LIVE_NOW"}}],
                    "viewCountText": {"runs": [{"text": "1,234"}, {"text": " watching"}]}
                }},
                {"videoRenderer": {
                    "videoId": "replay", "title": {"simpleText": "LIVE_NOW replay"},
                    "lengthText": {"simpleText": "1:23:45"}
                }},
                {"videoRenderer": {
                    "videoId": "scheduled", "upcomingEventData": {"startTime": "1800000000"}
                }}
            ]}
        """.trimIndent()))

        assertEquals(listOf("active", "replay"), page.items.map { it.id })
        assertTrue(page.items[0].live)
        assertEquals("1,234 watching", page.items[0].meta)
        assertFalse(page.items[1].live)
        assertEquals("1:23:45", page.items[1].duration)
    }

    @Test
    fun keepsTheViewerCountInChannelCardsWithoutUploaderMetadata() {
        val page = InnerTube.parse(JSONObject("""
            {"lockupViewModel": {
                "contentType": "LOCKUP_CONTENT_TYPE_VIDEO", "contentId": "active",
                "contentImage": {"thumbnailViewModel": {"overlays": [{"thumbnailBottomOverlayViewModel": {
                    "badges": [{"thumbnailBadgeViewModel": {"badgeStyle": "THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"}}]
                }}]}},
                "metadata": {"lockupMetadataViewModel": {"metadata": {"contentMetadataViewModel": {
                    "metadataRows": [{"metadataParts": [{"text": {"content": "22 watching"}}]}]
                }}}}
            }}
        """.trimIndent()), forChannel = true)

        val stream = page.items.single()
        assertTrue(stream.live)
        assertEquals("", stream.channel)
        assertEquals("22 watching", stream.meta)
    }
}
