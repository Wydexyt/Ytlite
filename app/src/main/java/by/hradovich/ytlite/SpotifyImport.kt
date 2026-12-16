package by.hradovich.ytlite

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Один перенос на приложение. Интерфейс и подписчики работают на главном потоке.
 * Сеть и база — на выделенном потоке, чтобы длинный список не мешал плееру. */
object SpotifyImport {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val db by lazy { SpotifyStore() }
    private val listeners = mutableSetOf<() -> Unit>()
    private var loaded = false
    @Volatile private var stop = false

    var rows: List<ImportRow> = emptyList()
        private set
    var step = ImportStep.IDLE
        private set
    var error: Int? = null
        private set
    var uncertain = false
        private set
    var onLibraryChanged: (() -> Unit)? = null

    fun listen(listener: () -> Unit) {
        listeners.add(listener)
        if (!loaded && step == ImportStep.IDLE) runJob(ImportStep.READING) { reload() }
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun changed() = listeners.toList().forEach { it() }

    private class ImportError(val messageId: Int) : Exception()

    private fun runJob(action: ImportStep, work: () -> Unit) {
        if (step != ImportStep.IDLE) return
        stop = false
        step = action
        error = null
        changed()
        worker.execute {
            val failure = try {
                work()
                null
            } catch (e: ImportError) {
                e.messageId
            } catch (_: android.database.SQLException) {
                R.string.import_storage_error
            } catch (_: Exception) {
                // Не записываем в журнал содержимое файла, запросы и названия треков.
                when (action) {
                    ImportStep.READING -> R.string.import_file_error
                    ImportStep.SAVING -> R.string.import_save_error
                    else -> R.string.import_search_error
                }
            }
            val pendingCreate = runCatching { db.uncertain() }.getOrDefault(true)
            main.post {
                uncertain = pendingCreate
                step = ImportStep.IDLE
                error = failure
                if (action == ImportStep.SAVING) onLibraryChanged?.invoke()
                changed()
            }
        }
    }

    fun pause() {
        if (step != ImportStep.SEARCHING && step != ImportStep.SAVING) return
        stop = true
        step = ImportStep.PAUSING
        changed()
    }

    private fun reload() {
        val snapshot = db.rows()
        main.post {
            rows = snapshot
            loaded = true
        }
    }

    fun clear() = runJob(ImportStep.READING) {
        db.clear()
        reload()
    }

    fun read(uri: Uri) = runJob(ImportStep.READING) {
        require(uri.scheme == "content")
        val resolver = App.instance.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()
        val bytes = requireNotNull(resolver.openInputStream(uri)).buffered().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > 8 * 1024 * 1024) throw ImportError(R.string.import_too_large)
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val entries = SpotifyFiles.parse(name, bytes.toString(Charsets.UTF_8))
        if (entries.isEmpty()) throw ImportError(R.string.import_file_error)
        if (entries.size > 10_000) throw ImportError(R.string.import_too_large)
        require(entries.none { it.title.length > 1024 || it.artist.length > 1024 ||
            it.album.length > 1024 || it.playlist.length > 1024 })
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(name.toByteArray())
        val batch = android.util.Base64.encodeToString(digest.digest(bytes), android.util.Base64.NO_WRAP)
        db.replace(batch, entries)
        reload()
    }

    fun query(entry: SpotifyEntry) = listOf(entry.title, entry.artist.replace(';', ' ')).joinToString(" ").trim()

    private fun find(entry: SpotifyEntry, query: String, region: String, recordings: MusicRecordings,
                     manual: Boolean = false): List<SpotifyCandidate> {
        val track = entry.kind == SpotifyKind.TRACK
        val edited = manual && query != SpotifyImport.query(entry)
        val matches = SpotifyMatch.searchWithGuestFallback(
            entry,
            primary = { Music.searchLocal(query, songsOnly = track).flatMap { it.items } },
            guest = if (region.isEmpty()) null else ({
                Music.searchGuest(query, region, songsOnly = track).flatMap { it.items }
            }),
            alwaysSearchGuest = manual,
            editedQuery = edited,
            includeUnavailable = !manual,
        )
        if (!track || edited || region.isEmpty() || matches.any { it.confident }) return matches
        val extra = runCatching { recordings.byArtist(entry.artist.substringBefore(';')) }.getOrNull()
        if (extra.isNullOrEmpty()) return matches
        return SpotifyMatch.rank(entry, matches.map { it.item } + extra, includeUnavailable = !manual)
    }

    fun candidates(row: ImportRow, query: String, done: (List<MusicItem>?) -> Unit) {
        Net.io.execute {
            val region = Prefs.musicRegion
            val items = runCatching {
                find(row.entry, query, region, Music.recordings(region), manual = true).map { it.item }
            }.getOrNull()
            main.post { if (rows.any { it === row }) done(items) }
        }
    }

    fun choose(row: ImportRow, item: MusicItem?) {
        if (row.state == MatchState.SAVED || rows.none { it === row }) return
        runJob(ImportStep.READING) {
            db.update(listOf(row.chosen(item)), manual = true)
            reload()
        }
    }

    private fun publish(updates: List<ImportRow>) {
        val byId = updates.associateBy { it.id }
        main.post {
            rows = rows.map { byId[it.id] ?: it }
            changed()
        }
    }

    fun search() {
        val snapshot = rows
        runJob(ImportStep.SEARCHING) {
            val pending = snapshot.filter { it.state == MatchState.PENDING }.ifEmpty {
                val retry = snapshot.filter { it.state == MatchState.MISSING || it.state == MatchState.REVIEW }
                    .map { it.copy(state = MatchState.PENDING, item = null) }
                if (retry.isNotEmpty()) {
                    db.update(retry)
                    publish(retry)
                }
                retry
            }
            var region = Prefs.musicRegion
            var recordings = Music.recordings(region)
            for (group in pending.groupBy { SpotifyData.source(it.entry) }.values) {
                if (stop) break
                val current = Prefs.musicRegion
                if (current != region) {
                    region = current
                    recordings = Music.recordings(region)
                }
                val entry = group.first().entry
                val matches = find(entry, query(entry), region, recordings)
                val results = group.map { it.matched(matches) }
                db.update(results)
                publish(results)
                Thread.sleep(350)
            }
        }
    }

    fun save(accountId: String) {
        val selected = rows.filter { it.state == MatchState.FOUND }
        if (selected.isEmpty()) return
        runJob(ImportStep.SAVING) {
            fun checkAccount() {
                if (Auth.active?.id != accountId || !Auth.loggedIn) throw ImportError(R.string.import_account_error)
            }
            checkAccount()
            val batch = db.startTransfer(accountId) ?: throw ImportError(R.string.import_account_error)
            val transfer = SpotifyTransfer({ endpoint, body ->
                checkAccount()
                Music.post(endpoint, body, accountId = accountId)
            }, { Music.page(it, accountId) })
            for (row in selected) {
                if (stop) break
                checkAccount()
                val duplicate = db.sent(batch, accountId, row)
                val playlistId = if (duplicate || row.entry.playlist.isBlank()) null else {
                    db.playlist(batch, accountId, row.playlistKey()).also {
                        if (it == null) db.creating(batch, accountId, row.playlistKey())
                    }
                }
                val created = if (duplicate) null else transfer.send(row, playlistId)
                db.saved(batch, accountId, row, created)
                val savedTo = created ?: playlistId
                if (savedTo != null && PlaylistCopyStore.supports(savedTo) && row.entry.kind == SpotifyKind.TRACK) {
                    runCatching {
                        PlaylistCopyStore.forAccount(accountId).remember(savedTo, row.entry.playlist, requireNotNull(row.item).toQueue())
                    }.onFailure { ErrorLog.log("Копия плейлиста", it) }
                }
                publish(listOf(row.copy(state = MatchState.SAVED)))
                if (row.entry.kind == SpotifyKind.TRACK && row.entry.playlist.isBlank()) {
                    main.post { if (Auth.active?.id == accountId) Likes.seen(requireNotNull(row.item).id, true) }
                }
                Thread.sleep(if (duplicate) 50L else 550L)
            }
        }
    }
}
