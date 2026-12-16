package by.hradovich.ytlite

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MusicItem(
    val type: Type,
    val id: String,          // videoId (трек), browseId (альбом, плейлист, исполнитель) или playlistId (микс)
    val title: String,
    val subtitle: String,
    val thumb: String?,
    val playlistId: String? = null,
    val liked: Boolean = false, // трек уже в «Понравившейся музыке» (если YouTube Music это сообщил)
    val videoType: String = "",
    // У серой строки бывает исходный videoId. Не считаем её доступной при автоматическом импорте.
    val unavailableId: String = "",
    // У повторов одной песни в пользовательском плейлисте разные playlistSetVideoId.
    val playlistEntryId: String = "",
    val copyOnly: Boolean = false,
) {
    enum class Type { SONG, ALBUM, PLAYLIST, ARTIST, MIX }

    val playable get() = type == Type.SONG && id.isNotBlank()
    val queueId: String? get() = when {
        playable -> id
        type == Type.SONG && MusicPlayback.videoId.matches(unavailableId) -> unavailableId
        else -> null
    }
    val isVideo get() = videoType.isNotBlank() && videoType != "MUSIC_VIDEO_TYPE_ATV"
    val artist get() = subtitle.split(" • ").dropWhile {
        it.lowercase() in setOf("song", "track", "песня", "композиция", "трек", "video", "видео", "клип")
    }.firstOrNull()?.takeUnless { SpotifyMatch.parseDuration(it) != null }.orEmpty()
    fun toQueue(cover: String? = null, defaultArtist: String = "") =
        QItem(requireNotNull(queueId), title, artist.ifBlank { defaultArtist }, thumb ?: cover, music = true)
}

/** Токены личного и публичного каталогов нельзя передавать друг другу. */
data class MusicCursor(val local: String?, val guest: String?, val region: String, val album: Boolean)

class MusicSection(
    val title: String,
    val items: List<MusicItem>,
    val list: Boolean,
    val moreId: String? = null,        // «Все» у полки: полный список (у исполнителя — все его треки)
    val continuation: String? = null,  // продолжение длинного списка
)

class MusicPage(
    val title: String,
    val subtitle: String,
    val cover: String?,
    val sections: List<MusicSection>,
    val tracks: List<QItem>,
    val channelId: String? = null, // исполнитель: на кого подписываться
    val subscribed: Boolean = false,
    val allTracksId: String? = null, // исполнитель: плейлист со всеми треками
    val savePlaylistId: String? = null, // альбом/плейлист: что сохранять в библиотеку
    val saved: Boolean = false,
    val continuation: MusicCursor? = null,
    val hasCopy: Boolean = false,
)

/** Что лайкнуто в этой сессии (и что YouTube Music пометил лайкнутым) — для кнопок в строках и в плеере. */
object Likes {
    private val state = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun liked(id: String, default: Boolean = false) = state[id] ?: default

    fun seen(id: String, liked: Boolean) {
        if (state.put(id, liked) != liked) listeners.forEach { it() }
    }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
}

/** Запросы к YouTube Music (клиент WEB_REMIX) от имени активного аккаунта. */
object Music {
    private const val BASE = "https://music.youtube.com/youtubei/v1/"
    private const val ORIGIN = "https://music.youtube.com"
    private const val FALLBACK_VERSION = "1.20251110.01.00"

    @Volatile
    private var version: String? = null

    /** Заранее, при запуске: версия клиента (скачивается страница music.youtube.com). */
    fun warmUp() {
        runCatching { clientVersion() }
    }

    private fun clientVersion(): String = version
        ?: (runCatching { YoutubeParsingHelper.getYoutubeMusicClientVersion() }.getOrNull() ?: FALLBACK_VERSION)
            .also { version = it }

    fun post(endpoint: String, body: JSONObject, query: String = "", accountId: String? = null): JSONObject =
        request(endpoint, body, query, accountId)

    internal fun player(id: String, timestamp: Int?, route: MusicRoute, accountId: String): JSONObject {
        require(id.matches(Regex("[A-Za-z0-9_-]{11}")))
        val context = JSONObject().put("signatureTimestamp", timestamp)
        val body = JSONObject().put("videoId", id)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", context))
        val response = request("player", body, accountId = accountId, playerRoute = route)
        return MusicPlayerResponse.checked(id, response)
    }

    private fun request(endpoint: String, body: JSONObject, query: String = "",
                        accountId: String? = null, region: String? = null, language: String = Lang.hl,
                        playerRoute: MusicRoute? = null): JSONObject {
        require(region == null || (accountId == null && region.isNotEmpty() && endpoint in setOf("search", "browse")))
        if (playerRoute != null) require(endpoint == "player" && region == null && !accountId.isNullOrBlank() &&
            playerRoute.playbackAccountId == accountId)
        val ver = clientVersion()
        body.put(
            "context", JSONObject().put(
                "client", JSONObject()
                    .put("clientName", "WEB_REMIX")
                    .put("clientVersion", ver)
                    .put("hl", language)
                    .put("gl", region ?: Lang.gl)
            )
        )
        val rb = Request.Builder()
            .url("$BASE$endpoint?prettyPrint=false$query")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", Net.UA)
            .header("X-Youtube-Client-Name", "67")
            .header("X-Youtube-Client-Version", ver)
            .header("Referer", "$ORIGIN/")
        // При длительном переносе пользователь мог сменить аккаунт между запросами.
        val (requestAccount, headers) = if (region != null) null to emptyMap() else synchronized(Auth) {
            val id = Auth.active?.id
            if (accountId != null && (id != accountId || !Auth.loggedIn)) throw IOException()
            id to Auth.headers(ORIGIN)
        }
        headers.forEach { (k, v) -> rb.header(k, v) }
        val proxy = if (region != null) MusicProxy.route else null
        val call = if (playerRoute != null) {
            if (playerRoute !== MusicProxy.route || headers["Authorization"].isNullOrBlank()) throw IOException()
            playerRoute.playerCall(rb.build())
        } else (proxy?.client ?: Net.http).newCall(rb.build())
        if (region != null) call.timeout().timeout(6, TimeUnit.SECONDS)
        call.execute().use { r ->
            if (playerRoute != null) {
                if (playerRoute !== MusicProxy.route || Auth.active?.id != accountId) throw IOException()
                if (r.code == 401 || r.code == 403 || r.isRedirect) throw MusicVerificationRequired()
            }
            if (region == null) synchronized(Auth) {
                if (Auth.active?.id == requestAccount) Auth.merge(r.headers("Set-Cookie"))
            }
            if (!r.isSuccessful) throw IOException(Lang.str(R.string.err_http, r.code))
            return JSONObject(r.body?.string().orEmpty())
        }
    }

    /** «Радио» по треку: похожие треки, как микс в YouTube Music. Первый элемент — сам трек, его пропускаем. */
    fun radio(videoId: String): List<QItem> = watchPlaylist(videoId, "RDAMVM$videoId").filter { it.id != videoId }

    /** Очередь проигрывания из /next: плейлист или радио. */
    fun watchPlaylist(videoId: String?, playlistId: String): List<QItem> {
        val body = JSONObject().put("playlistId", playlistId).put("isAudioOnly", true)
            .put("enablePersistentPlaylistPanel", true).put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
        if (videoId != null) body.put("videoId", videoId)
        val out = LinkedHashMap<String, QItem>()
        walk(post("next", body)) { o ->
            o.optJSONObject("playlistPanelVideoRenderer")?.let { panelItem(it) }?.let { out.putIfAbsent(it.id, it) }
        }
        return out.values.toList()
    }

    private fun panelItem(r: JSONObject): QItem? {
        val id = r.optString("videoId").ifEmpty { return null }
        val by = r.optJSONObject("shortBylineText").text().ifEmpty { r.optJSONObject("longBylineText").text().substringBefore(" • ") }
        return QItem(id, r.optJSONObject("title").text(), by, thumb(r.optJSONObject("thumbnail")), music = true)
    }

    // ---------- главная, поиск, библиотека, страницы ----------

    private val guests = Executors.newFixedThreadPool(2)

    /** Дополнительная выдача не должна блокировать рабочие потоки Net.io или ломать обычную. */
    private fun <T : Any> catalogs(region: String, local: () -> T?, guest: (String) -> T): Pair<T?, T?> {
        if (region.isEmpty()) return local() to null
        val future = guests.submit<T> { guest(region) }
        val first = runCatching { local() }
        val extra = runCatching { future.get(if (first.getOrNull() == null) 7L else 3L, TimeUnit.SECONDS) }
        if (extra.isFailure) future.cancel(true)
        if (first.getOrNull() == null && extra.isFailure) throw first.exceptionOrNull() ?: IOException(extra.exceptionOrNull())
        return first.getOrNull() to extra.getOrNull()
    }

    fun home(): List<MusicSection> {
        fun load(region: String?) = sections(request("browse", JSONObject().put("browseId", "FEmusic_home"),
            region = region), trackLikes = region == null)
        val (local, extra) = catalogs(Prefs.musicRegion, { load(null) }, ::load)
        return MusicCatalog.merge(local.orEmpty(), extra.orEmpty())
    }

    private fun searchBody(q: String, songsOnly: Boolean): JSONObject {
        val body = JSONObject().put("query", q)
        // Фильтр «Композиции» возвращает альбом и длительность вместо числа прослушиваний.
        if (songsOnly) body.put("params", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
        return body
    }

    internal fun searchLocal(q: String, songsOnly: Boolean = false) =
        sections(post("search", searchBody(q, songsOnly)))

    internal fun searchGuest(q: String, region: String, songsOnly: Boolean = false,
                             language: String = if (songsOnly) "en" else Lang.hl) =
        sections(request("search", searchBody(q, songsOnly), region = region, language = language), trackLikes = false)

    internal fun recordingsForPlayback(q: String): List<MusicItem> {
        val (local, extra) = catalogs(Prefs.musicRegion,
            { searchLocal(q, songsOnly = true) }, { searchGuest(q, it, songsOnly = true) })
        return (local.orEmpty() + extra.orEmpty()).flatMap { it.items }
    }

    fun search(q: String, versions: Boolean = false): List<MusicSection> {
        val result = runCatching {
            val (local, extra) = catalogs(Prefs.musicRegion, { searchLocal(q) }, { searchGuest(q, it) })
            MusicCatalog.merge(local.orEmpty(), extra.orEmpty())
        }
        val music = result.getOrDefault(emptyList())
        if (!versions && music.any { s -> s.items.any { it.playable } }) return music
        val other = runCatching { youtubeTracks(q) }.getOrNull()
        if (other.isNullOrEmpty()) return result.getOrThrow()
        return MusicCatalog.merge(music, listOf(MusicSection(Lang.str(R.string.music_youtube_tracks), other, true)))
    }

    fun youtubeTracks(q: String): List<MusicItem> = InnerTube.searchGuest(q).items.asSequence()
        .filterNot { it.isChannel || it.isPlaylist || it.live || it.id.isBlank() }
        .distinctBy { it.id }.take(20)
        .map { MusicItem(MusicItem.Type.SONG, it.id, it.title,
            listOf(it.channel, it.duration).filter(String::isNotBlank).joinToString(" • "), it.thumb) }
        .toList()

    internal fun recordings(region: String, active: (() -> Boolean)? = null) = MusicRecordings(
        search = { if (active?.invoke() == false) emptyList()
            else searchGuest(it, region, language = "en").flatMap { s -> s.items } },
        playlist = playlist@{ id ->
            if (active?.invoke() == false) return@playlist emptyList()
            val response = request("browse", JSONObject().put("browseId", id), region = region, language = "en")
            val list = find(response, "musicPlaylistShelfRenderer")
                ?.let { shelf("musicPlaylistShelfRenderer", it, trackLikes = false) }
            val tracks = list?.items.orEmpty().toMutableList()
            // Поиск и импорт ограничены двумя страницами. У исполнителя читаем и продолжения.
            var token = list?.continuation
            val seen = mutableSetOf<String>()
            while (token != null && seen.add(token) && seen.size <= (if (active == null) 1 else 30)) {
                if (active?.invoke() == false) break
                val current = token
                val (items, next) = runCatching { moreItems(current, region, language = "en") }.getOrNull() ?: break
                tracks += items
                token = next
            }
            tracks
        },
    )

    internal fun libraryItems(browseId: String, accountId: String? = null): List<MusicItem> {
        val owner = accountId ?: Auth.active?.id
        fun fetch() = sections(post("browse", JSONObject().put("browseId", browseId), accountId = owner))
            .flatMap { it.items }
        if (browseId != "FEmusic_liked_playlists" || owner == null) return fetch()
        val copies = PlaylistCopyStore.forAccount(owner)
        val result = runCatching { if (Net.online()) fetch() else emptyList() }
        val items = copies.library(result.getOrDefault(emptyList()))
        if (items.isEmpty()) result.getOrThrow()
        return items
    }

    /** Библиотека: понравившиеся треки, плейлисты, альбомы, исполнители. */
    fun library(): List<MusicSection> {
        val owner = Auth.active?.id ?: return emptyList()
        val out = ArrayList<MusicSection>()
        fun part(browseId: String, title: String, filter: (MusicItem) -> Boolean = { true }) {
            runCatching {
                val items = libraryItems(browseId, owner).filter(filter)
                if (items.isNotEmpty()) out += MusicSection(title, items, list = false)
            }.onFailure { ErrorLog.log("Музыка: $browseId", it) }
        }
        part("FEmusic_liked_playlists", Lang.str(R.string.music_playlists)) { it.type != MusicItem.Type.SONG }
        if (!Net.online()) return out
        part("FEmusic_liked_albums", Lang.str(R.string.music_albums))
        part("FEmusic_library_corpus_track_artists", Lang.str(R.string.music_artists))
        return out
    }

    /** Альбом, плейлист или исполнитель. */
    fun page(browseId: String, accountId: String? = null, type: MusicItem.Type? = null,
             active: () -> Boolean = { true }): MusicPage {
        val owner = accountId ?: Auth.active?.id
        if (owner != null && type == MusicItem.Type.PLAYLIST && browseId.startsWith("VLPL")) {
            val id = browseId.drop(2)
            val copies = PlaylistCopyStore.forAccount(owner)
            if (copies.tracks(id)) {
                return copies.load(id, {
                    if (!Net.online()) throw IOException("Offline")
                    fetchPage(browseId, owner, type)
                }) {
                    if (!active()) throw IOException("Playlist closed")
                    more(it, owner)
                }
            }
        }
        return fetchPage(browseId, accountId, type)
    }

    private fun fetchPage(browseId: String, accountId: String?, type: MusicItem.Type?): MusicPage {
        fun load(region: String?) = request("browse", JSONObject().put("browseId", browseId),
            accountId = if (region == null) accountId else null, region = region)
        val region = if (publicPage(browseId)) Prefs.musicRegion else ""
        val (local, extra) = catalogs(region, { load(null) }, ::load)
        val j = local ?: JSONObject()
        val localHeader = HEADERS.firstNotNullOfOrNull { find(j, it) }
        val guestHeader = HEADERS.firstNotNullOfOrNull { find(extra, it) }
        val h = localHeader ?: guestHeader
        val title = h?.optJSONObject("title").text()
        val strap = h?.optJSONObject("straplineTextOne").text()
        val sub = listOf(strap, h?.optJSONObject("subtitle").text(), h?.optJSONObject("secondSubtitle").text())
            .filter { !it.isNullOrBlank() }.joinToString(" · ")
        val cover = thumb(h?.optJSONObject("thumbnail") ?: h?.optJSONObject("foregroundThumbnail"), 544)
        val sub0 = find(j, "subscribeButtonRenderer")
        // Гостевая шапка содержит ID альбома, но ничего не говорит о состоянии библиотеки.
        val save = saveInfo(j, localHeader, browseId) ?: guestHeader?.let {
            find(it, "watchEndpoint")?.optString("playlistId")?.takeIf { id -> id.startsWith("OLAK") }?.let { id -> id to false }
        }
        val primary = if (type == MusicItem.Type.PLAYLIST && browseId.startsWith("VLPL")) playlistSections(j) else sections(j)
        val guest = extra?.let { sections(it, trackLikes = false) }.orEmpty()
        val album = type == MusicItem.Type.ALBUM || browseId.startsWith("MPRE") || browseId.startsWith("VLOLAK")
        val secs = MusicCatalog.merge(primary, guest, album)
        // у треков альбома нет своих обложек и исполнителя — берём из шапки
        val tracks = secs.filter { it.list }.flatMap { it.items }.filter { it.queueId != null }
            .map { it.toQueue(cover, strap.orEmpty()) }
        fun songs(list: List<MusicSection>) = list.firstOrNull { it.list && it.items.any { i -> i.type == MusicItem.Type.SONG } }
        val firstSongs = songs(secs)
        val continuation = nextCursor(songs(primary)?.continuation, songs(guest)?.continuation, region, album)
        return MusicPage(
            title, sub, cover, secs, tracks,
            channelId = sub0?.optString("channelId")?.ifEmpty { null }, subscribed = sub0?.optBoolean("subscribed") == true,
            allTracksId = (firstSongs?.moreId ?: songs(guest)?.moreId)?.takeIf { it != browseId },
            savePlaylistId = save?.first,
            saved = save?.second == true,
            continuation = continuation,
        )
    }

    /** Рекомендации под плейлистом, включая пустой список, не входят в его состав. */
    internal fun playlistSections(j: JSONObject): List<MusicSection> {
        find(j, "musicPlaylistShelfRenderer")?.let {
            return listOfNotNull(shelf("musicPlaylistShelfRenderer", it, trackLikes = true))
        }
        val list = find(j, "musicShelfRenderer")
        if (list != null && find(list, "playlistItemData") != null)
            return listOfNotNull(shelf("musicShelfRenderer", list, trackLikes = true))
        return sections(j).filter { it.list && it.items.any { song -> song.playlistEntryId.isNotBlank() } }
    }

    // Системные страницы («Мне нравится», история, медиатека и т. п.) остаются в аккаунте.
    internal fun publicPage(id: String) = listOf("MPRE", "UC", "VLOLAK", "VLRDCLAK", "VLART")
        .any { id.startsWith(it) }

    /** Что сохранять в библиотеку и сохранено ли уже: кнопка-лайк в шапке альбома или плейлиста. */
    private fun saveInfo(j: JSONObject, h: JSONObject?, browseId: String): Pair<String, Boolean>? {
        if (browseId == "VLLM" || browseId.startsWith("UC")) return null
        // кнопка-переключатель с likeEndpoint — та, что в YouTube Music «Сохранить в библиотеку»
        var found: Pair<String, Boolean>? = null
        walk(h ?: j) { o ->
            if (found != null) return@walk
            val t = o.optJSONObject("toggleButtonRenderer") ?: return@walk
            val pl = find(t, "likeEndpoint")?.optJSONObject("target")?.optString("playlistId")?.ifEmpty { null } ?: return@walk
            found = pl to t.optBoolean("isToggled")
        }
        found?.let { return it }
        val pl = find(h, "watchEndpoint")?.optString("playlistId")?.ifEmpty { null }
            ?: browseId.takeIf { it.startsWith("VL") }?.removePrefix("VL") ?: return null
        return pl to false
    }

    fun savePlaylist(playlistId: String, save: Boolean) {
        post(if (save) "like/like" else "like/removelike", JSONObject().put("target", JSONObject().put("playlistId", playlistId)))
    }

    private fun nextCursor(local: String?, guest: String?, region: String, album: Boolean): MusicCursor? =
        if (local == null && guest == null) null else MusicCursor(local, guest, region, album)

    fun more(cursor: MusicCursor, accountId: String? = null): Pair<List<MusicItem>, MusicCursor?> {
        val (local, guest) = catalogs(if (cursor.guest == null) "" else cursor.region,
            { cursor.local?.let { moreItems(it, null, accountId = accountId) } },
            { moreItems(requireNotNull(cursor.guest), it) })
        val primary = local?.first.orEmpty()
        val extra = guest?.first.orEmpty()
        val items = if (extra.isEmpty()) primary else MusicCatalog.merge(
            listOf(MusicSection("", primary, true)), listOf(MusicSection("", extra, true)), album = cursor.album
        ).flatMap { it.items }
        val next = nextCursor(if (local == null) cursor.local else local.second,
            if (guest == null) cursor.guest else guest.second, cursor.region, cursor.album)
        return items to next.takeUnless { it == cursor }
    }

    private fun moreItems(token: String, region: String?, language: String = Lang.hl,
                          accountId: String? = null): Pair<List<MusicItem>, String?> {
        // старый формат продолжений — в параметрах ссылки, новый — в теле запроса
        val j = if (token.startsWith("ctoken:")) {
            val t = java.net.URLEncoder.encode(token.removePrefix("ctoken:"), "UTF-8")
            request("browse", JSONObject(), "&ctoken=$t&continuation=$t&type=next", accountId = accountId, region = region, language = language)
        } else request("browse", JSONObject().put("continuation", token), accountId = accountId, region = region, language = language)
        val items = ArrayList<MusicItem>()
        walk(j) { o -> o.optJSONObject("musicResponsiveListItemRenderer")
            ?.let { responsive(it, trackLikes = region == null) }?.let { items += it } }
        return items to nextToken(j)
    }

    /** Официальная полка исполнителя. Сохраняем серые строки даже без ID для ручной проверки. */
    internal fun artistSongs(browseId: String, active: () -> Boolean): List<MusicItem> {
        val p = page(browseId)
        val out = p.sections.firstOrNull { it.list && it.items.any { song -> song.type == MusicItem.Type.SONG } }
            ?.items.orEmpty().toMutableList()
        var token = p.continuation
        val seen = mutableSetOf<MusicCursor>()
        while (token != null && seen.add(token) && seen.size <= 30 && active()) {
            val current = token
            val (items, next) = runCatching { more(current) }.getOrNull() ?: break
            out += items
            token = next
        }
        return out
    }

    private fun nextToken(n: JSONObject): String? {
        find(n, "continuationCommand")?.optString("token")?.ifEmpty { null }?.let { return it }
        find(n, "nextContinuationData")?.optString("continuation")?.ifEmpty { null }?.let { return "ctoken:$it" }
        return null
    }

    /** Лайк через YouTube Music — так трек попадает в «Понравившуюся музыку». */
    fun rate(videoId: String, status: String) {
        Likes.seen(videoId, status == "LIKE")
        val ep = when (status) {
            "LIKE" -> "like/like"
            "DISLIKE" -> "like/dislike"
            else -> "like/removelike"
        }
        post(ep, JSONObject().put("target", JSONObject().put("videoId", videoId)))
    }

    /** Оценка трека (LIKE / DISLIKE / INDIFFERENT) и ссылка на текст песни. */
    class TrackInfo(val likeStatus: String, val lyricsId: String?)

    fun trackInfo(videoId: String): TrackInfo {
        val next = post("next", JSONObject().put("videoId", videoId).put("isAudioOnly", true))
        var id: String? = null
        walk(next) { o ->
            o.optJSONObject("browseEndpoint")?.optString("browseId")?.takeIf { it.startsWith("MPLYt") }?.let { if (id == null) id = it }
        }
        val like = find(next, "likeButtonRenderer")?.optString("likeStatus")?.ifEmpty { null } ?: "INDIFFERENT"
        return TrackInfo(like, id)
    }

    /** Текст песни, если YouTube Music его отдаёт. */
    fun lyrics(videoId: String, lyricsId: String? = null): String? {
        val id = lyricsId ?: trackInfo(videoId).lyricsId
        val b = post("browse", JSONObject().put("browseId", id ?: return null))
        return find(b, "musicDescriptionShelfRenderer")?.let {
            val text = it.optJSONObject("description").text()
            val src = it.optJSONObject("footer").text()
            if (text.isBlank()) null else if (src.isBlank()) text else "$text\n\n$src"
        }
    }

    private val HEADERS = listOf(
        "musicResponsiveHeaderRenderer", "musicDetailHeaderRenderer", "musicImmersiveHeaderRenderer",
        "musicVisualHeaderRenderer", "musicEditablePlaylistDetailHeaderRenderer",
    )

    private val SHELVES = setOf(
        "musicCarouselShelfRenderer", "musicImmersiveCarouselShelfRenderer", "musicShelfRenderer",
        "musicPlaylistShelfRenderer", "gridRenderer", "musicCardShelfRenderer",
    )

    /** Полки страницы: карусели (карточки) и списки (треки). */
    fun sections(root: JSONObject, trackLikes: Boolean = true): List<MusicSection> {
        val out = ArrayList<MusicSection>()
        // В новой выдаче каждая строка может лежать в отдельном itemSectionRenderer.
        val rows = ArrayList<MusicItem>()
        fun flushRows() {
            if (rows.isEmpty()) return
            out += MusicSection("", rows.toList(), list = true)
            rows.clear()
        }
        fun visit(n: Any?) {
            when (n) {
                is JSONObject -> {
                    for (k in SHELVES) {
                        val r = n.optJSONObject(k) ?: continue
                        flushRows()
                        shelf(k, r, trackLikes)?.let { out += it }
                        if (k == "musicCardShelfRenderer") visit(r.optJSONArray("contents"))
                        return
                    }
                    n.optJSONObject("musicResponsiveListItemRenderer")?.let {
                        responsive(it, trackLikes)?.let(rows::add)
                        return
                    }
                    val keys = n.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "responseContext" && k != "frameworkUpdates" && k !in HEADERS) visit(n.opt(k))
                    }
                }
                is JSONArray -> for (i in 0 until n.length()) visit(n.opt(i))
            }
        }
        visit(root)
        flushRows()
        return out
    }

    private fun shelf(kind: String, r: JSONObject, trackLikes: Boolean): MusicSection? {
        if (kind == "musicCardShelfRenderer") {
            // «Лучший результат» в поиске
            val nav = r.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optJSONObject("navigationEndpoint")
                ?: r.optJSONObject("onTap") ?: return null
            val item = fromNav(nav, r.optJSONObject("title").text(), r.optJSONObject("subtitle").text(), thumb(r.optJSONObject("thumbnail"))) ?: return null
            return MusicSection(Lang.str(R.string.music_top_result), listOf(item), list = true)
        }
        val header = r.optJSONObject("header")
        val title = (r.optJSONObject("title") ?: header?.let { find(it, "title") }).text()
        val arr = r.optJSONArray("contents") ?: r.optJSONArray("items") ?: return null
        val items = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            o.optJSONObject("musicTwoRowItemRenderer")?.let { twoRow(it) }
                ?: o.optJSONObject("musicResponsiveListItemRenderer")?.let { responsive(it, trackLikes) }
        }
        if (items.isEmpty()) return null
        val list = kind == "musicShelfRenderer" || kind == "musicPlaylistShelfRenderer" ||
            (kind == "musicCarouselShelfRenderer" && items.all { it.type == MusicItem.Type.SONG } &&
                arr.optJSONObject(0)?.has("musicResponsiveListItemRenderer") == true)
        // «Все»: ссылка в заголовке полки или кнопка под ней
        val more = (r.optJSONObject("title") ?: header)?.let { find(it, "browseEndpoint") }?.optString("browseId")?.ifEmpty { null }
            ?: r.optJSONObject("bottomEndpoint")?.let { find(it, "browseEndpoint") ?: it.optJSONObject("browseEndpoint") }
                ?.optString("browseId")?.ifEmpty { null }
        val cont = if (list) nextToken(JSONObject().put("c", r.optJSONArray("continuations") ?: JSONArray()).put("a", arr.optJSONObject(arr.length() - 1) ?: JSONObject())) else null
        return MusicSection(title, items, list, more, cont)
    }

    private fun twoRow(r: JSONObject): MusicItem? {
        val nav = r.optJSONObject("navigationEndpoint") ?: return null
        return fromNav(nav, r.optJSONObject("title").text(), r.optJSONObject("subtitle").text(), thumb(r.optJSONObject("thumbnailRenderer")))
    }

    private fun responsive(r: JSONObject, trackLikes: Boolean = true): MusicItem? {
        val cols = r.optJSONArray("flexColumns") ?: JSONArray()
        fun col(i: Int) = cols.optJSONObject(i)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text").text()
        val title = col(0)
        val sub = (1 until cols.length()).map { col(it) }
            .filter { it.isNotBlank() && !playCount.matches(it) }.joinToString(" • ")
        val th = thumb(r.optJSONObject("thumbnail"), 120)
        val unavailable = r.optString("musicItemRendererDisplayPolicy") == "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT" ||
            !r.optBoolean("isPlayable", true)
        val watch = find(r.optJSONObject("overlay"), "watchEndpoint")
            ?: find(cols.optJSONObject(0), "watchEndpoint")
            ?: r.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")
        val entry = r.optJSONObject("playlistItemData")
        val source = entry?.optString("videoId")?.ifEmpty { null }
            ?: watch?.optString("videoId")?.ifEmpty { null }
        val vid = if (unavailable) "" else source
        val duration = r.optJSONArray("fixedColumns")?.optJSONObject(0)
            ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")?.optJSONObject("text").text()
        val subtitle = if (duration.contains(':') && !sub.endsWith(duration)) {
            listOf(sub, duration).filter(String::isNotBlank).joinToString(" • ")
        } else sub
        if (vid != null && (!unavailable || title.isNotBlank() || MusicPlayback.videoId.matches(source.orEmpty()))) {
            val liked = !unavailable && trackLikes && find(r.optJSONObject("menu"), "likeButtonRenderer")?.optString("likeStatus") == "LIKE"
            if (liked) Likes.seen(vid, true)
            return MusicItem(MusicItem.Type.SONG, vid, title.ifBlank { source.orEmpty() }, subtitle, th, liked = liked,
                videoType = videoType(watch), unavailableId = if (unavailable) source.orEmpty() else "",
                playlistEntryId = entry?.optString("playlistSetVideoId").orEmpty())
        }
        if (unavailable) return null
        val item = r.optJSONObject("navigationEndpoint")?.let { fromNav(it, title, sub, th) }
        if (item != null) return item
        // У некоторых скрытых записей в альбоме остаются только номер и название.
        return if (title.isNotBlank() && (r.has("playlistItemData") || r.has("index")))
            MusicItem(MusicItem.Type.SONG, "", title, subtitle, th) else null
    }

    private val playCount = Regex("""[0-9].*\s(?:plays?|views?|прослушивани[йея]|просмотр(?:а|ов)?)""", RegexOption.IGNORE_CASE)

    private fun videoType(watch: JSONObject?) = find(watch, "watchEndpointMusicConfig")?.optString("musicVideoType").orEmpty()

    private fun fromNav(nav: JSONObject, title: String, sub: String, th: String?): MusicItem? {
        nav.optJSONObject("watchEndpoint")?.let { w ->
            val v = w.optString("videoId").ifEmpty { null }
            val pl = w.optString("playlistId").ifEmpty { null }
            return if (v != null) MusicItem(MusicItem.Type.SONG, v, title, sub, th, pl, videoType = videoType(w))
            else pl?.let { MusicItem(MusicItem.Type.MIX, it, title, sub, th, it) }
        }
        nav.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId")?.ifEmpty { null }?.let {
            return MusicItem(MusicItem.Type.MIX, it, title, sub, th, it)
        }
        val b = nav.optJSONObject("browseEndpoint") ?: return null
        val id = b.optString("browseId").ifEmpty { return null }
        val pageType = find(b, "browseEndpointContextMusicConfig")?.optString("pageType").orEmpty()
        val type = when {
            pageType.endsWith("ARTIST") || pageType.endsWith("USER_CHANNEL") || id.startsWith("UC") -> MusicItem.Type.ARTIST
            pageType.endsWith("ALBUM") || id.startsWith("MPRE") -> MusicItem.Type.ALBUM
            pageType.endsWith("PLAYLIST") || id.startsWith("VL") -> MusicItem.Type.PLAYLIST
            else -> return null // подкасты, настроения и прочее — пока не поддерживаем
        }
        return MusicItem(type, id, title, sub, th)
    }

    // ---------- разбор ----------

    fun walk(n: Any?, f: (JSONObject) -> Unit) {
        when (n) {
            is JSONObject -> {
                f(n)
                val keys = n.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k != "responseContext" && k != "frameworkUpdates") walk(n.opt(k), f)
                }
            }
            is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i), f)
        }
    }

    fun find(n: Any?, key: String): JSONObject? = when (n) {
        is JSONObject -> n.optJSONObject(key) ?: n.keys().asSequence().firstNotNullOfOrNull { find(n.opt(it), key) }
        is JSONArray -> (0 until n.length()).firstNotNullOfOrNull { find(n.opt(it), key) }
        else -> null
    }

    /** Обложка нужного размера: у YouTube Music размер задаётся в ссылке (=wN-hN), лишнего не качаем. */
    fun thumb(n: JSONObject?, target: Int = 226): String? = pick(n, target)?.let { sized(it, target) }

    fun sized(url: String, px: Int): String {
        if (!url.contains("googleusercontent.com") && !url.contains("ggpht.com")) return url
        // обложки: «=w120-h120-l90-rj», фото исполнителей и каналов: «=s120-c-k-…»
        val wh = Regex("=w\\d+-h\\d+[^/]*$")
        if (wh.containsMatchIn(url)) return url.replace(wh, "=w$px-h$px-l90-rj")
        val sq = Regex("=s\\d+([^/]*)$")
        return if (sq.containsMatchIn(url)) url.replace(sq) { "=s$px" + it.groupValues[1] } else url
    }

    /** Встроенные плейлисты YouTube Music: вместо цветных обложек — своя монохромная иконка. */
    fun systemIcon(id: String): Int = when (id.removePrefix("VL")) {
        "LM" -> R.drawable.ic_like
        "SE" -> R.drawable.ic_podcast
        else -> 0
    }

    private fun pick(n: JSONObject?, target: Int): String? {
        val a = n?.let { findArray(it, "thumbnails") } ?: return null
        var best: JSONObject? = null
        for (i in 0 until a.length()) {
            val t = a.optJSONObject(i) ?: continue
            if (best == null || abs(t.optInt("width") - target) < abs(best.optInt("width") - target)) best = t
        }
        val u = best?.optString("url")?.takeIf { it.isNotEmpty() } ?: return null
        return if (u.startsWith("//")) "https:$u" else u
    }

    private fun findArray(n: Any?, key: String): JSONArray? = when (n) {
        is JSONObject -> n.optJSONArray(key) ?: n.keys().asSequence().firstNotNullOfOrNull { findArray(n.opt(it), key) }
        is JSONArray -> (0 until n.length()).firstNotNullOfOrNull { findArray(n.opt(it), key) }
        else -> null
    }

    fun JSONObject?.text(): String {
        if (this == null) return ""
        optString("simpleText").takeIf { it.isNotEmpty() }?.let { return it }
        val runs = optJSONArray("runs") ?: return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }
}
