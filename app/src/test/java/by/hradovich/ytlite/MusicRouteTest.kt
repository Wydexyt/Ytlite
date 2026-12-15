package by.hradovich.ytlite

import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class MusicRouteTest {
    @Test
    fun signedPlaybackRequiresTheSelectedAccountAndExactDestination() {
        val guest = MusicRoute("proxy.example:8080", "", "")
        val route = MusicRoute("proxy.example:8080", "", "", "account-a")
        assertNull(guest.accountFor("account-a"))
        assertNull(route.accountFor(null))
        assertNull(route.accountFor("account-b"))
        assertEquals("account-a", route.accountFor("account-a"))
        val request = Request.Builder().url(MusicRoute.PLAYER_URL)
            .post("{}".toRequestBody()).header("Cookie", "test=local").build()
        assertEquals(request, route.playerCall(request).request())
        assertThrows(IllegalArgumentException::class.java) { guest.playerCall(request) }
        assertThrows(IllegalArgumentException::class.java) { route.playerCall(request.newBuilder().get().build()) }
        for (url in listOf(
            "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            "https://music.youtube.com.example/youtubei/v1/player?prettyPrint=false",
            "http://music.youtube.com/youtubei/v1/player?prettyPrint=false",
            "https://cdn.example/videoplayback",
        )) {
            assertThrows(IllegalArgumentException::class.java) { route.playerCall(request.newBuilder().url(url).build()) }
        }
    }

    @Test
    fun usesExplicitHttpProxyWithOrWithoutScheme() {
        for (address in listOf("proxy.example:8080", "http://proxy.example:8080")) {
            val route = MusicRoute(address, "", "")
            val proxy = requireNotNull(route.client.proxy)
            val endpoint = proxy.address() as InetSocketAddress
            assertEquals("proxy.example:8080", route.address)
            assertEquals(Proxy.Type.HTTP, proxy.type())
            assertEquals("proxy.example", endpoint.hostString)
            assertEquals(8080, endpoint.port)
        }
    }

    @Test
    fun rejectsInvalidAddressesAndCredentials() {
        val addresses = listOf(
            "https://proxy.example:8080", "socks://proxy.example:8080", "socks5://proxy.example:8080",
            "http://name:password@proxy.example:8080", "http://proxy.example:8080/path",
            "proxy.example", "http://proxy.example", "proxy.example:0", "proxy.example:-1",
            "proxy.example:65536", "proxy.example:port", "proxy .example:8080", "proxy.example:80 80",
        )
        for (address in addresses) {
            assertThrows(address, IllegalArgumentException::class.java) { MusicRoute(address, "", "") }
        }
        assertThrows(IllegalArgumentException::class.java) { MusicRoute("proxy.example:8080", "", "password") }
        assertThrows(IllegalArgumentException::class.java) { MusicRoute("proxy.example:8080", "user:name", "password") }
    }

    @Test
    fun answersBasicConnectChallengeOnlyOnce() {
        val client = MusicRoute("proxy.example:8080", "user", "password").client
        val connect = Request.Builder().url("https://music.example/").method("CONNECT", null).build()
        val challenge = Response.Builder()
            .request(connect)
            .protocol(Protocol.HTTP_1_1)
            .code(407)
            .message("Proxy Authentication Required")
            .header("Proxy-Authenticate", "Basic realm=\"proxy\"")
            .build()

        val authenticated = requireNotNull(client.proxyAuthenticator.authenticate(null, challenge))
        assertEquals(Credentials.basic("user", "password"), authenticated.header("Proxy-Authorization"))
        assertNull(authenticated.header("Authorization"))
        val repeatedChallenge = challenge.newBuilder().request(authenticated).build()
        assertNull(client.proxyAuthenticator.authenticate(null, repeatedChallenge))
        val getChallenge = challenge.newBuilder().request(connect.newBuilder().get().build()).build()
        assertNull(client.proxyAuthenticator.authenticate(null, getChallenge))
        val anonymous = MusicRoute("proxy.example:8080", "", "").client
        assertNull(anonymous.proxyAuthenticator.authenticate(null, challenge))
    }

    @Test
    fun extractorClientIsThreadLocalAndRestoredAfterFailure() {
        val outer = MusicRoute("proxy.example:8080", "", "")
        val inner = MusicRoute("proxy.example:8081", "", "")
        assertNull(MusicProxy.extractorClient())
        MusicProxy.withClient(outer) {
            assertSame(outer.client, MusicProxy.extractorClient())
            val otherThread = FutureTask<OkHttpClient?> { MusicProxy.extractorClient() }
            Thread(otherThread).apply { isDaemon = true }.start()
            assertNull(otherThread.get(5, TimeUnit.SECONDS))
            MusicProxy.withClient(null) { assertNull(MusicProxy.extractorClient()) }
            assertSame(outer.client, MusicProxy.extractorClient())

            val failure = IllegalStateException("test")
            val thrown = assertThrows(IllegalStateException::class.java) {
                MusicProxy.withClient(inner) {
                    assertSame(inner.client, MusicProxy.extractorClient())
                    throw failure
                }
            }
            assertSame(failure, thrown)
            assertSame(outer.client, MusicProxy.extractorClient())
        }
        assertNull(MusicProxy.extractorClient())
    }
}
