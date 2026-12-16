package by.hradovich.ytlite

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Снимок списка. В файл не попадают ссылки на медиапотоки, заголовки и токены продолжений. */
internal data class OfflineSet(val key: String, val title: String, val rows: List<QItem>, val unavailable: Int = 0) {
    val playlist get() = key.startsWith("list:")
    val total get() = rows.size + unavailable

    companion object {
        fun song(item: QItem) = OfflineSet("song:" + item.id, item.title, listOf(item))

        fun playlist(id: String, page: MusicPage, active: () -> Boolean,
                     more: (MusicCursor) -> Pair<List<MusicItem>, MusicCursor?>): OfflineSet {
            var rows = page.sections.filter { it.list }.flatMap { it.items }.filter { it.type == MusicItem.Type.SONG }
            var cursor = page.continuation
            val visited = hashSetOf<MusicCursor>()
            while (cursor != null) {
                if (!active() || !visited.add(cursor)) throw IOException("Interrupted playlist")
                val (items, next) = more(cursor)
                rows = MusicCatalog.appendTracks(rows, items, playlist = !cursor.album && cursor.region.isEmpty())
                cursor = next
            }
            val songs = rows.filter { MusicPlayback.videoId.matches(it.queueId.orEmpty()) }
                .map { it.toQueue(page.cover, page.subtitle.substringBefore(" · ")) }
            return OfflineSet("list:$id", page.title, songs, rows.size - songs.size)
        }
    }
}

internal data class SavedSet(val original: OfflineSet, val tracks: List<QItem>)
internal data class OfflineSnapshot(val sets: List<SavedSet>, val songs: List<QItem>, val bytes: Long)

/** Один файл на videoId в приватном каталоге аккаунта. Запись и удаление сериализованы сервисом. */
internal class OfflineStore(private val dir: File) {
    private fun manifest(key: String) = File(dir, UUID.nameUUIDFromBytes(key.toByteArray()).toString() + ".json")
    private fun path(id: String, extension: String): File {
        require(MusicPlayback.videoId.matches(id))
        return File(dir, "$id.$extension")
    }

    fun audio(id: String): File? = if (MusicPlayback.videoId.matches(id))
        path(id, "audio").takeIf { it.isFile && it.length() > 0 } else null

    fun art(id: String): String? = if (MusicPlayback.videoId.matches(id))
        path(id, "jpg").takeIf { it.isFile }?.toURI()?.toASCIIString() else null

    private fun write(target: File, block: (File) -> Unit) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Storage unavailable")
        val temp = File.createTempFile("pending-", ".part", dir)
        try {
            block(temp)
            if (temp.length() == 0L) throw IOException("Empty file")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun saveTrack(id: String, writeAudio: (File) -> Unit) = write(path(id, "audio"), writeAudio)
    fun adopt(id: String, cached: File) {
        val target = path(id, "audio")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Storage unavailable")
        try {
            Files.move(cached.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            saveTrack(id) { cached.copyTo(it, overwrite = true) }
            cached.delete()
        }
    }
    fun saveArt(id: String, writeImage: (File) -> Unit) = write(path(id, "jpg"), writeImage)

    fun save(set: OfflineSet) {
        val rows = JSONArray()
        for (q in set.rows) {
            require(q.music && MusicPlayback.videoId.matches(q.id))
            rows.put(JSONObject().put("id", q.id).put("title", q.title).put("artist", q.channel))
        }
        val json = JSONObject().put("key", set.key).put("title", set.title)
            .put("unavailable", set.unavailable).put("rows", rows)
        write(manifest(set.key)) { it.writeText(json.toString()) }
    }

    private fun read(file: File): OfflineSet {
        val data = JSONObject(file.readText())
        val array = data.getJSONArray("rows")
        val songs = List(array.length()) { i ->
            val row = array.getJSONObject(i)
            val id = row.getString("id")
            require(MusicPlayback.videoId.matches(id))
            QItem(id, row.getString("title"), row.getString("artist"), null, music = true)
        }
        return OfflineSet(data.getString("key"), data.getString("title"), songs, data.optInt("unavailable"))
    }

    fun snapshot(): OfflineSnapshot {
        val files = dir.listFiles().orEmpty()
        val byName = files.associateBy { it.name }
        val songs = linkedMapOf<String, QItem>()
        var bytes = 0L
        val sets = files.filter { it.extension == "json" }.sortedByDescending { it.lastModified() }.mapNotNull { file ->
            val set = runCatching { read(file) }.getOrNull() ?: return@mapNotNull null
            val tracks = set.rows.mapNotNull track@{ row ->
                val audio = byName[row.id + ".audio"] ?: return@track null
                val cover = byName[row.id + ".jpg"]
                val q = row.copy(thumb = cover?.toURI()?.toASCIIString(), offline = true)
                if (songs.putIfAbsent(row.id, q) == null) bytes += audio.length() + (cover?.length() ?: 0L)
                q
            }
            SavedSet(set, tracks)
        }
        return OfflineSnapshot(sets, songs.values.toList(), bytes)
    }

    /** Удаление плейлиста сохраняет файлы, используемые другими плейлистами и отдельными загрузками. */
    fun remove(key: String) {
        val file = manifest(key)
        if (file.exists() && !file.delete()) throw IOException("Cannot remove list")
        if (key.startsWith("song:")) deleteTrack(key.removePrefix("song:"))
        clean()
    }

    private fun deleteTrack(id: String) {
        for (ext in listOf("audio", "jpg")) {
            val file = path(id, ext)
            if (file.exists() && !file.delete()) throw IOException("Cannot remove track")
        }
    }

    fun clean() {
        val files = dir.listFiles() ?: return
        val keep = files.filter { it.extension == "json" }.flatMap { read(it).rows }.mapTo(hashSetOf()) { it.id }
        for (file in files) {
            if (file.extension == "part") file.delete()
            if (file.extension in setOf("audio", "jpg") && file.nameWithoutExtension !in keep &&
                MusicPlayback.videoId.matches(file.nameWithoutExtension)) file.delete()
        }
    }
}
