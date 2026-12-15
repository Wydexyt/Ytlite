package by.hradovich.ytlite

import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Отдельный пул соединений. Авторизация прокси используется только при установке туннеля. */
internal class MusicRoute(address: String, login: String, password: String) {
    val address: String
    val client: OkHttpClient

    init {
        val raw = address.removePrefix("http://").removeSuffix("/")
        require(Regex("""(?:\[[0-9a-fA-F:.]+]|[^\s:/@?#%\\]+):[0-9]{1,5}""").matches(raw))
        val url = requireNotNull("http://$raw".toHttpUrlOrNull())
        require(login.isNotBlank() || (login.isEmpty() && password.isEmpty()))
        require(':' !in login && (login + password).none { it.isISOControl() })
        val host = if (':' in url.host) "[${url.host}]" else url.host
        this.address = "$host:${url.port}"
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(url.host, url.port))
        val auth = login.takeIf { it.isNotEmpty() }?.let { Credentials.basic(it, password, Charsets.UTF_8) }
        client = OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                if (!chain.request().isHttps) throw IOException("HTTPS required")
                chain.proceed(chain.request())
            }
            .proxyAuthenticator { _, response ->
                val request = response.request
                if (auth == null || request.method != "CONNECT" || request.header("Proxy-Authorization") != null ||
                    response.challenges().none { it.scheme.equals("Basic", ignoreCase = true) }) null
                else request.newBuilder().header("Proxy-Authorization", auth).build()
            }
            .build()
    }

    fun check() {
        val call = client.newCall(Request.Builder().url("https://music.youtube.com/").build())
        call.timeout().timeout(15, TimeUnit.SECONDS)
        call.execute().use { if (!it.isSuccessful) throw IOException("HTTP ${it.code}") }
    }
}

internal object MusicProxy {
    @Volatile var route: MusicRoute? = null
    private val current = ThreadLocal<OkHttpClient>()
    fun extractorClient(): OkHttpClient? = current.get()

    // NewPipe вызывает Downloader синхронно. Не меняем глобальный клиент при параллельной загрузке видео.
    fun <T> withClient(route: MusicRoute?, block: () -> T): T {
        val previous = current.get()
        if (route == null) current.remove() else current.set(route.client)
        return try {
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}
