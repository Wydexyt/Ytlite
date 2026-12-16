package by.hradovich.ytlite

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Состав плейлиста аккаунта. Аудио хранится отдельно, только по команде «Скачать». */
internal data class PlaylistCopy(val id: String, val title: String, val songs: List<MusicItem>) {
    fun card() = MusicItem(MusicItem.Type.PLAYLIST, "VL$id", title, "", songs.firstOrNull()?.thumb, copyOnly = true)

    fun page(remote: MusicPage? = null): MusicPage {
        val sections = remote?.sections.orEmpty().toMutableList()
        val at = sections.indexOfFirst { s -> s.list && s.items.any { it.type == MusicItem.Type.SONG } }
        if (at >= 0) sections[at] = MusicSection(sections[at].title, songs, true)
        else if (songs.isNotEmpty()) sections.add(0, MusicSection("", songs, true))
        val cover = remote?.cover ?: songs.firstOrNull()?.thumb
        return MusicPage(title, remote?.subtitle.orEmpty(), cover, sections,
            songs.filter { it.queueId != null }.map { it.toQueue(cover) },
            savePlaylistId = remote?.savePlaylistId, saved = remote?.saved == true, hasCopy = true)
    }

    /** Сначала сопоставляем конкретные позиции, затем вхождения одного videoId.
     * Порядок сервера приоритетен. Пропущенные строки возвращаем рядом с прежними соседями. */
    fun merge(rows: List<MusicItem>): List<MusicItem> {
        val matches = IntArray(rows.size) { -1 }
        val used = BooleanArray(songs.size)
        val entries = HashMap<String, Int>()
        songs.forEachIndexed { i, item -> if (item.playlistEntryId.isNotBlank()) entries[item.playlistEntryId] = i }
        rows.forEachIndexed { i, row ->
            val old = entries.remove(row.playlistEntryId) ?: return@forEachIndexed
            if (row.queueId == null || songs[old].queueId == row.queueId) {
                matches[i] = old
                used[old] = true
            }
        }
        val byId = HashMap<String, ArrayDeque<Int>>()
        songs.forEachIndexed { i, song ->
            if (!used[i]) song.queueId?.let { byId.getOrPut(it) { ArrayDeque() }.addLast(i) }
        }
        rows.forEachIndexed { i, row ->
            if (matches[i] >= 0) return@forEachIndexed
            val old = byId[row.queueId]?.removeFirstOrNull() ?: return@forEachIndexed
            matches[i] = old
            used[old] = true
        }
        val positions = IntArray(songs.size) { -1 }
        matches.forEachIndexed { index, old -> if (old >= 0) positions[old] = index }
        val before = HashMap<Int, MutableList<MusicItem>>()
        val lastKnown = positions.lastOrNull { it >= 0 }
        var anchor = lastKnown?.plus(1) ?: rows.size
        for (i in songs.indices.reversed()) {
            if (used[i]) anchor = positions[i]
            else before.getOrPut(anchor) { ArrayList() }.add(songs[i])
        }
        return buildList {
            rows.forEachIndexed { index, row ->
                before[index]?.let { addAll(it.asReversed()) }
                val prev = songs.getOrNull(matches[index])
                add(when {
                    prev == null -> row
                    row.queueId == null -> prev
                    row.title.isBlank() || row.title == row.queueId -> MusicItem(MusicItem.Type.SONG,
                        row.id, prev.title, prev.subtitle, prev.thumb, unavailableId = row.unavailableId,
                        playlistEntryId = row.playlistEntryId, videoType = prev.videoType)
                    else -> row
                })
            }
            before[rows.size]?.let { addAll(it.asReversed()) }
        }
    }
}

internal class PlaylistCopyStore(private val dir: File) {
    companion object {
        private val stores = ConcurrentHashMap<String, PlaylistCopyStore>()
        private val allowed = Regex("PL[A-Za-z0-9_-]{1,128}")
        fun supports(id: String) = allowed.matches(id)
        fun forAccount(account: String): PlaylistCopyStore {
            require(account.isNotBlank())
            return stores.getOrPut(account) {
                PlaylistCopyStore(File(App.instance.filesDir, "playlists/" + UUID.nameUUIDFromBytes(account.toByteArray())))
            }
        }
    }

    private val revisions = HashMap<String, Long>()
    private val library = HashSet<String>()
    private fun file(id: String): File {
        require(supports(id))
        return File(dir, "$id.json")
    }

    @Synchronized fun version(id: String) = revisions[id] ?: 0L
    @Synchronized fun tracks(id: String) = supports(id) && (id in library || file(id).isFile)

    @Synchronized fun library(items: List<MusicItem>): List<MusicItem> {
        val ids = items.mapTo(hashSetOf()) { it.id }
        library += items.filter { it.type == MusicItem.Type.PLAYLIST && it.id.startsWith("VLPL") }
            .map { it.id.drop(2) }.filter(::supports)
        return items + copies(ids).map { it.card() }
    }

    @Synchronized fun copies(exclude: Set<String> = emptySet()): List<PlaylistCopy> =
        dir.listFiles().orEmpty().filter { it.extension == "json" && supports(it.nameWithoutExtension) &&
            "VL" + it.nameWithoutExtension !in exclude }
            .sortedByDescending { it.lastModified() }.mapNotNull { read(it.nameWithoutExtension) }

    @Synchronized fun read(id: String): PlaylistCopy? {
        val target = file(id)
        if (!target.isFile) return null
        return runCatching {
            val json = JSONObject(target.readText())
            val rows = json.getJSONArray("songs")
            val songs = List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val video = row.getString("id")
                require(MusicPlayback.videoId.matches(video))
                MusicItem(MusicItem.Type.SONG, "", row.getString("title"), row.optString("subtitle"),
                    row.optString("thumb").takeIf { it.startsWith("https://") },
                    videoType = row.optString("type"), unavailableId = video,
                    playlistEntryId = row.optString("entry"), copyOnly = true)
            }
            PlaylistCopy(id, json.getString("title"), songs)
        }.getOrNull()
    }

    private fun write(copy: PlaylistCopy) {
        val target = file(copy.id)
        val rows = JSONArray()
        for (song in copy.songs) {
            val video = song.queueId?.takeIf { MusicPlayback.videoId.matches(it) } ?: continue
            rows.put(JSONObject().put("id", video).put("title", song.title).put("subtitle", song.subtitle)
                .put("entry", song.playlistEntryId).put("type", song.videoType)
                .put("thumb", song.thumb?.takeIf { it.startsWith("https://") }))
        }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Storage unavailable")
        val tmp = File.createTempFile("list-", ".tmp", dir)
        try {
            tmp.writeText(JSONObject().put("title", copy.title).put("songs", rows).toString())
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            revisions[copy.id] = version(copy.id) + 1
        } finally {
            tmp.delete()
        }
    }

    @Synchronized fun remember(id: String, title: String, song: QItem?) {
        val old = read(id)
        val rows = old?.songs.orEmpty()
        if (song != null) require(song.music && MusicPlayback.videoId.matches(song.id))
        val next = if (song != null && rows.none { it.queueId == song.id })
            rows + MusicItem(MusicItem.Type.SONG, "", song.title, song.channel, song.thumb,
                unavailableId = song.id, copyOnly = true) else rows
        write(PlaylistCopy(id, title, next))
    }

    @Synchronized fun discard(id: String, video: String? = null) {
        if (video == null) {
            val target = file(id)
            if (target.exists() && !target.delete()) throw IOException("Cannot delete playlist copy")
            library.remove(id)
            revisions[id] = version(id) + 1
        } else {
            val copy = read(id) ?: return
            write(copy.copy(songs = copy.songs.filterNot { it.queueId == video }))
        }
    }

    /** Сравниваем только полный список. Сбой продолжения не должен обрезать прежнюю копию. */
    fun load(id: String, first: () -> MusicPage, more: (MusicCursor) -> Pair<List<MusicItem>, MusicCursor?>): MusicPage {
        val start = version(id)
        val page = try { first() } catch (e: Exception) { return read(id)?.page() ?: throw e }
        val rows = page.sections.firstOrNull { it.list }?.items.orEmpty().filterTo(ArrayList()) { it.type == MusicItem.Type.SONG }
        val entries = rows.mapTo(hashSetOf()) { it.playlistEntryId }
        var cursor = page.continuation
        val seen = hashSetOf<MusicCursor>()
        try {
            while (cursor != null) {
                if (!seen.add(cursor) || seen.size > 100) throw IOException("Playlist continuation interrupted")
                val (items, next) = more(cursor)
                // Один и тот же videoId допустим несколько раз. Только ID позиции доказывает пересечение страниц.
                for (song in items) {
                    if (song.type != MusicItem.Type.SONG) continue
                    if (song.playlistEntryId.isBlank() || entries.add(song.playlistEntryId)) rows.add(song)
                }
                cursor = next
            }
        } catch (_: Exception) {
            val copy = read(id) ?: return page
            return copy.copy(songs = copy.merge(rows)).page(page)
        }
        if (page.title.isBlank() && rows.isEmpty()) return read(id)?.page() ?: page
        return try {
            sync(id, start, page, rows)
        } catch (e: IOException) {
            ErrorLog.log("Копия плейлиста", e)
            val copy = read(id)
            if (copy == null) page else copy.copy(songs = copy.merge(rows)).page(page)
        }
    }

    /** Запрос мог начаться до ручного удаления или добавления. Устаревший ответ не записываем. */
    @Synchronized fun sync(id: String, expected: Long, remote: MusicPage, rows: List<MusicItem>): MusicPage {
        val old = read(id)
        if (version(id) != expected) return old?.page() ?: remote
        val title = remote.title.ifBlank { old?.title ?: id }
        val copy = PlaylistCopy(id, title, old?.merge(rows) ?: rows)
        write(copy)
        return copy.page(remote)
    }
}
