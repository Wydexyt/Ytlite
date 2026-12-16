package by.hradovich.ytlite

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException

class MusicFallbackTest {
    private val id = "X6xXbRSt5bs"
    private val primary = AudioServer.parse("https://yt.example.org")
    private val secondary = AudioServer.parse("https://inv.example.net")
    private val body = """{"videoId":"$id","adaptiveFormats":[
        {"itag":139,"type":"audio/mp4","url":"/low"},
        {"itag":"140","type":"audio/mp4; codecs=mp4a.40.2","url":"/videoplayback"}
    ]}"""

    private fun response(request: Request, code: Int, bytes: ByteArray = byteArrayOf()) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(bytes.toResponseBody())

    private fun metadata(request: Request) = response(request, 200, body.toByteArray())
        .header("Content-Type", "application/json; charset=utf-8").build()

    private fun audio(request: Request, range: String = "bytes 0-4095/3613554") =
        response(request, 206, "0000ftyp".toByteArray().copyOf(4096))
            .header("Content-Type", "audio/mp4").header("Content-Range", range).build()

    @Test
    fun onlyMusicAvailabilityFailuresQualify() {
        assertTrue(MusicFallback.eligible(SignInConfirmNotBotException("guest")))
        assertTrue(MusicFallback.eligible(GeographicRestrictionException("geo")))
        assertTrue(MusicFallback.eligible(ContentNotAvailableException("Got error UNPLAYABLE: unavailable")))
        assertFalse(MusicFallback.eligible(ContentNotAvailableException("LOGIN_REQUIRED")))
        assertFalse(MusicFallback.eligible(AgeRestrictedContentException("UNPLAYABLE")))
        assertFalse(MusicFallback.eligible(MusicVerificationRequired()))
        assertFalse(MusicFallback.eligible(MusicUnavailable()))
        assertFalse(MusicFallback.eligible(IOException()))
        val json = JSONObject("""{"playabilityStatus":{"status":"UNPLAYABLE"}}""")
        val error = assertThrows(MusicUnavailable::class.java) { MusicPlayerResponse.checked(id, json) }
        assertTrue(MusicFallback.eligible(error))
        json.put("videoDetails", JSONObject().put("videoId", "another"))
        assertFalse(MusicFallback.eligible(assertThrows(MusicUnavailable::class.java) {
            MusicPlayerResponse.checked(id, json)
        }))
    }

    @Test
    fun sameIdAndOnlyAacAudio() {
        assertEquals("https://yt.example.org/api/v1/videos/$id?local=true", primary.api(id).toString())
        assertEquals("/videoplayback", primary.audio(id, JSONObject(body))?.encodedPath)
        assertNull(primary.audio("another", JSONObject(body)))
        assertNull(primary.audio(id, JSONObject(body).put("liveNow", true)))
        assertNull(primary.audio(id, JSONObject(body.replace("audio/", "video/"))))
        assertEquals("/low", primary.audio(id, JSONObject(body.replace("140", "251")))?.encodedPath)
        assertThrows(IllegalArgumentException::class.java) { primary.api("../private") }
        val piped = AudioServer.parse("https://api.piped.example.org", true)
        assertEquals("/streams/$id", piped.api(id).encodedPath)
        val streams = JSONObject("""{"audioStreams":[{"itag":140,"mimeType":"audio/mp4",
            "url":"https://proxy.piped.example.org/videoplayback"}]}""")
        assertNotNull(piped.audio(id, streams))
        assertNull(piped.audio(id, JSONObject("""{"audioStreams":[],"videoStreams":[{"itag":18}]}""")))
    }

    @Test
    fun restrictServersAndRedirects() {
        for (bad in listOf("http://server", "https://u:pw@test.org", "https://s.org/?k=secret",
            "https://s.org/api", "https://s.org/#fragment", "")) {
            assertThrows(IllegalArgumentException::class.java) { AudioServer.parse(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { MusicFallback(listOf(primary, primary)) }
        assertTrue(primary.accepts("https://yt-comp5.example.org/media".toHttpUrl()))
        for (url in listOf("https://yt.example.org.bad.com", "https://yt-comp4.example.org:8443",
            "https://cdn.example.org", "https://127.0.0.1", "http://yt.example.org", "https://host@yt.example.org")) {
            assertFalse(primary.accepts(url.toHttpUrl()))
        }
        val seen = mutableListOf<String>()
        val client = primary.mediaClient(OkHttpClient()).newBuilder().addInterceptor {
            seen.add(it.request().url.host)
            val target = if (seen.size == 1) "https://yt-comp5.example.org/a" else "https://evil.example.com/a"
            response(it.request(), 302).header("Location", target).build()
        }.build()
        assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(primary.base).build()).execute().close()
        }
        assertEquals(listOf("yt.example.org", "yt-comp5.example.org"), seen)
    }

    @Test
    fun boundedRangesSurviveRedirectAndRejectWrongOffsetLengthOrSize() {
        var returned = "bytes 262144-524287/3150798"
        val client = primary.mediaClient(OkHttpClient(), 3150798L).newBuilder().addInterceptor {
            val request = it.request()
            assertEquals("bytes=262144-524287", request.header("Range"))
            if (request.url.host == primary.base.host)
                response(request, 307).header("Location", "https://yt-comp5.example.org/audio").build()
            else audio(request, returned)
        }.build()
        val request = Request.Builder().url(primary.base).header("Range", "bytes=262144-524287").build()
        client.newCall(request).execute().use { assertEquals(206, it.code) }
        for (invalid in listOf("bytes 0-262143/3150798", "bytes 262144-524286/3150798", "bytes 262144-524287/3150799")) {
            returned = invalid
            assertThrows(IOException::class.java) { client.newCall(request).execute().close() }
        }
    }

    @Test
    fun missingNewPipeStreamsCanUseBackupWithoutTreatingOtherErrorsAsAvailability() {
        val constructor = StreamInfo.StreamExtractException::class.java.getDeclaredConstructor(String::class.java)
        constructor.isAccessible = true
        val missing = constructor.newInstance("Could not get any stream. See error variable to get further details.")
        assertTrue(MusicFallback.eligible(missing))
        assertFalse(MusicFallback.eligible(constructor.newInstance("Unexpected metadata")))
        missing.initCause(AgeRestrictedContentException("restricted"))
        assertFalse(MusicFallback.eligible(missing))
    }

    @Test
    fun rejectedRangeRenewsOnceAndContinuesAtTheSameByte() {
        val seen = mutableListOf<String>()
        var updates = 0
        val client = primary.mediaClient(OkHttpClient(), 3120057L) {
            updates++
            primary.base.resolve("/new")
        }.newBuilder().addInterceptor {
            val q = it.request()
            val range = requireNotNull(q.header("Range")).removePrefix("bytes=")
            seen += q.url.encodedPath + ":" + range
            assertNull(q.header("Cookie"))
            assertNull(q.header("Authorization"))
            when (q.url.encodedPath) {
                "/old" -> response(q, 302).header("Location", "/old-audio").build()
                "/new" -> response(q, 302).header("Location", "/new-audio").build()
                "/new-audio" -> audio(q, "bytes $range/3120057")
                else -> response(q, 403).build()
            }
        }.build()
        for (range in listOf("1048576-1310719", "1310720-1572863")) {
            val q = Request.Builder().url(primary.base.resolve("/old")!!).header("Range", "bytes=$range")
                .header("Cookie", "private").header("Authorization", "private").build()
            client.newCall(q).execute().use { assertEquals(206, it.code) }
        }
        assertEquals(1, updates)
        assertEquals(listOf("/old:1048576-1310719", "/old-audio:1048576-1310719",
            "/new:1048576-1310719", "/new-audio:1048576-1310719",
            "/new:1310720-1572863", "/new-audio:1310720-1572863"), seen)
    }

    @Test
    fun noRenewalLoopOrFormatSwitchOnDenial() {
        for ((status, start) in listOf(401 to 1048576, 429 to 1048576, 403 to 0, 403 to 1051810)) {
            var calls = 0
            var updates = 0
            val client = primary.mediaClient(OkHttpClient(), 3120057L) {
                updates++
                primary.base.resolve("/new")
            }.newBuilder().addInterceptor {
                calls++
                response(it.request(), status).build()
            }.build()
            val q = Request.Builder().url(primary.base).header("Range", "bytes=$start-${start + 262143}").build()
            client.newCall(q).execute().use { assertEquals(status, it.code) }
            val expected = if (status == 403 && start > 0) 1 else 0
            assertEquals(expected, updates)
            assertEquals(1 + expected, calls)
        }
        assertNull(primary.format(id, JSONObject(body.replace("140", "251")), "140"))
        assertNull(primary.format("different", JSONObject(body), "140"))
    }

    @Test
    fun verifiesByteRangeAndContainer() {
        val request = Request.Builder().url(primary.base).build()
        assertEquals(3613554L, MusicFallback.probeSize(audio(request)))
        for (range in listOf("bytes 0-4094/10000", "bytes 262144-4095/4096", "bytes 0-4095/2048")) {
            assertNull(MusicFallback.probeSize(audio(request, range)))
        }
        assertNull(MusicFallback.probeSize(audio(request).newBuilder().code(200).build()))
        assertNull(MusicFallback.probeSize(audio(request).newBuilder().header("Content-Type", "text/html").build()))
        assertNull(MusicFallback.probeSize(audio(request).newBuilder().body(ByteArray(4096).toResponseBody()).build()))
        assertNull(MusicFallback.probeSize(audio(request).newBuilder().body("0000ftyp".toResponseBody()).build()))
    }

    @Test
    fun sameIdAfterFailureNoCredentialsAndLastGoodServerFirst() {
        val calls = mutableListOf<String>()
        val config = MusicFallback(listOf(primary, secondary))
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            calls.add(request.url.host)
            assertEquals("GET", request.method)
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
            assertNull(request.header("Proxy-Authorization"))
            when (request.url) {
                primary.api(id) -> response(request, 502).build()
                secondary.api(id) -> metadata(request)
                else -> {
                    assertEquals("https://inv.example.net/videoplayback", request.url.toString())
                    assertEquals("bytes=0-4095", request.header("Range"))
                    audio(request)
                }
            }
        }.build()
        val resolved = requireNotNull(config.resolve(id, client))
        assertTrue(resolved.videos.isEmpty())
        assertNull(resolved.audio?.mpd)
        assertSame(secondary, resolved.remote?.server)
        assertEquals(3613554L, resolved.remote?.size)
        assertEquals(32_450L, resolved.positionAfterRefresh(null, 32_450L))
        assertEquals(listOf(primary.base.host, secondary.base.host, secondary.base.host), calls)
        calls.clear()
        assertNotNull(config.resolve(id, client))
        assertEquals(listOf(secondary.base.host, secondary.base.host), calls)
    }

    @Test
    fun noFanOutAfterDenialOrCancellation() {
        for (code in listOf(401, 403, 429)) {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor {
                calls++
                response(it.request(), code).build()
            }.build()
            val config = MusicFallback(listOf(primary, secondary))
            assertNull(config.resolve(id, client))
            assertEquals(1, calls)
        }
        var active = true
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor {
            calls++
            active = false
            metadata(it.request())
        }.build()
        val config = MusicFallback(listOf(primary, secondary))
        assertNull(config.resolve(id, client) { active })
        assertNull(config.resolve(id, client) { active })
        assertEquals(1, calls)
    }

    @Test
    fun smallerDownloadKeepsSameVideoAndCannotSwitchBackOrLoop() {
        val config = MusicFallback(listOf(primary))
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            paths += request.url.encodedPath
            if (request.url == primary.api(id)) metadata(request) else audio(request)
        }.build()
        val normal = requireNotNull(config.resolve(id, client)?.remote)
        assertEquals("140", normal.itag)
        assertNull(normal.lowerBitrate { false })
        val alt = requireNotNull(normal.lowerBitrate { true }?.remote)
        assertEquals("139", alt.itag)
        assertNull(alt.lowerBitrate { true })
        assertEquals(listOf("/api/v1/videos/$id", "/videoplayback", "/api/v1/videos/$id", "/low"), paths)
    }

    @Test
    fun downloadQueueCanWaitForServerWithoutIgnoringRetryAfter() {
        val config = MusicFallback(listOf(primary))
        val client = OkHttpClient.Builder().addInterceptor {
            response(it.request(), 429).header("Retry-After", "90").build()
        }.build()
        assertEquals(0L,config.retryIn())
        assertNull(config.resolve(id,client))
        assertTrue(config.retryIn() in 80000L..90000L)
        assertEquals(0L,config.retryIn(System.currentTimeMillis() + 91000))
        assertEquals(0L,MusicFallback(emptyList()).retryIn())
        val two = MusicFallback(listOf(primary,secondary))
        assertNull(two.resolve(id,client))
        assertEquals(0L,two.retryIn())
    }

    @Test
    fun expiryIsConservative() {
        val now = 1_800_000_000_000L
        fun ttl(seconds: Long) = MusicFallback.deadline(
            "https://yt.example.org/a?expire=${now / 1000 + seconds}".toHttpUrl(), now) - now
        assertEquals(300_000L, MusicFallback.deadline(primary.base, now) - now)
        assertEquals(10_800_000L, ttl(21600))
        assertEquals(60_000L, ttl(180))
        assertTrue(ttl(90) < 0)
    }
}
