package by.hradovich.ytlite

import android.net.Uri
import android.util.LruCache
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import java.util.concurrent.ConcurrentHashMap

/** Каталог одной сессии аккаунта. Извне можно открыть только выданные браузеру идентификаторы. */
internal class CarLibrary {
    private val account = Auth.active?.id?.takeIf { Auth.loggedIn }
    private val region = Prefs.musicRegion
    private val folders = ConcurrentHashMap<String, MusicItem>()
    private val lists = LruCache<String, CarPlaylist>(12)
    private val nodes = LruCache<String, MediaItem>(2048)
    private val offsets = LruCache<String, Pair<String, Int>>(256)
    private val positions = LruCache<String, Pair<CarPlaylist, Int>>(2048)

    fun current() = account == Auth.active?.id?.takeIf { Auth.loggedIn } && region == Prefs.musicRegion

    val root = node(ROOT, "YT Lite", icon = R.drawable.ic_music)
    val tabs = buildList {
        if (account != null) {
            add(node(PLAYLISTS, Lang.str(R.string.music_playlists), icon = R.drawable.ic_queue))
            add(node(LIKED, Lang.str(R.string.music_liked), icon = R.drawable.ic_like))
            add(node(ALBUMS, Lang.str(R.string.music_albums), icon = R.drawable.ic_library))
        }
        add(node(HOME, Lang.str(R.string.music_home), icon = R.drawable.ic_home))
    }

    private fun node(id: String, title: String, subtitle: String = "", thumb: String? = null,
                     icon: Int = 0, playable: Boolean = false): MediaItem {
        val artwork = thumb?.let { CarArtworkProvider.uri(it) }
            ?: icon.takeIf { it != 0 }?.let { Uri.parse("android.resource://${BuildConfig.APPLICATION_ID}/$it") }
        val metadata = MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtworkUri(artwork)
            .setIsPlayable(playable).setIsBrowsable(!playable)
            .setMediaType(if (playable) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
        if (playable) metadata.setArtist(subtitle)
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
            .also { nodes.put(id, it) }
    }

    fun item(id: String): MediaItem? = when (id) {
        ROOT -> root
        else -> tabs.firstOrNull { it.mediaId == id } ?: nodes.get(id)
    }
    fun select(id: String) = positions.get(id)?.let { (list, index) -> list.select(index) }

    /** Сетевые вызовы выполняются только для открытой папки, без получения ссылок на аудио. */
    fun children(id: String): List<MediaItem>? {
        if (id == ROOT) return tabs
        if (account == null && id in setOf(PLAYLISTS, LIKED, ALBUMS)) return null
        if (id == PLAYLISTS || id == ALBUMS) {
            val kind = if (id == PLAYLISTS) MusicItem.Type.PLAYLIST else MusicItem.Type.ALBUM
            val browse = if (id == PLAYLISTS) "FEmusic_liked_playlists" else "FEmusic_liked_albums"
            return Music.libraryItems(browse, account).filter { it.type == kind }.distinctBy { it.id }.map {
                val key = "${PREFIX}folder/${it.id}"
                folders[key] = it
                node(key, it.title, it.subtitle, it.thumb, Music.systemIcon(it.id))
            }
        }
        val (key, offset) = offsets.get(id) ?: (id to 0)
        val list = lists.get(key) ?: run {
            if (offset != 0) return null
            val folder = folders[key]
            val page = when (key) {
                LIKED -> Music.page("VLLM", account, MusicItem.Type.PLAYLIST)
                HOME -> {
                    val songs = Music.home().flatMap { it.items }.filter { it.queueId != null }.distinctBy { it.queueId }
                    MusicPage("", "", null, listOf(MusicSection("", songs, true)), songs.map { it.toQueue() })
                }
                else -> folder?.let { Music.page(it.id, account, it.type) } ?: return null
            }
            CarPlaylist(page, folder?.type != MusicItem.Type.ALBUM) { Music.more(it, account) }
                .also { lists.put(key, it) }
        }
        val (songs, more) = list.page(offset)
        return buildList {
            fun song(index: Int, title: String, artist: String, thumb: String?) {
                val mediaId = "$PREFIX${list.id}/$index"
                positions.put(mediaId, list to index)
                add(node(mediaId, title, artist, thumb, playable = true))
            }
            if (offset == 0 && songs.size > 1) {
                val playAll = "$PREFIX${list.id}/all"
                positions.put(playAll, list to 0)
                add(node(playAll, Lang.str(R.string.play_all), icon = R.drawable.ic_play, playable = true))
            }
            songs.forEachIndexed { index, q -> song(offset + index, q.title, q.channel, q.thumb) }
            if (more) {
                val nextId = "$key/${offset + songs.size}"
                offsets.put(nextId, key to offset + songs.size)
                add(node(nextId, Lang.str(R.string.more), icon = R.drawable.ic_queue))
            }
        }
    }

    companion object {
        const val PREFIX = "auto/"
        const val ROOT = "auto/root"
        private const val PLAYLISTS = "auto/playlists"
        private const val ALBUMS = "auto/albums"
        private const val LIKED = "auto/liked"
        private const val HOME = "auto/home"
    }
}
