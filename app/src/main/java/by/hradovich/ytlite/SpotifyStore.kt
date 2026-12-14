package by.hradovich.ytlite

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction

/** Текущий импорт и ручные совпадения. Все обращения с одного рабочего потока. */
internal class SpotifyStore : SQLiteOpenHelper(App.instance, "spotify.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE tracks(id INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT, playlist TEXT, state TEXT, item TEXT, listIndex INTEGER)")
        db.execSQL("CREATE TABLE choices(source TEXT PRIMARY KEY, item TEXT)")
        db.execSQL("CREATE TABLE progress(key TEXT PRIMARY KEY, value TEXT)")
        db.execSQL("CREATE TABLE sent(batch TEXT, account TEXT, target TEXT, PRIMARY KEY(batch, account, target))")
        db.execSQL("CREATE TABLE playlists(batch TEXT, account TEXT, name TEXT, remote TEXT, PRIMARY KEY(batch, account, name))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Перепроверяем старый автоподбор. Не трогаем выбор пользователя и отправленные записи.
            db.execSQL("""UPDATE tracks SET state='PENDING', item=NULL
                WHERE state IN ('PENDING','FOUND','REVIEW','MISSING')
                AND NOT EXISTS (SELECT 1 FROM choices WHERE choices.source=tracks.source)""")
        }
    }

    fun rows(): List<ImportRow> = readableDatabase.rawQuery(
        "SELECT id,source,playlist,state,item,listIndex FROM tracks ORDER BY id", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val entry = SpotifyData.entry(cursor.getString(1), cursor.getString(2), cursor.getInt(5))
                add(ImportRow(cursor.getLong(0), entry, MatchState.valueOf(cursor.getString(3)),
                    cursor.getString(4)?.let(SpotifyData::decode)))
            }
        }
    }

    fun replace(batch: String, entries: List<SpotifyEntry>) {
        writableDatabase.transaction {
            delete("tracks", null, null)
            delete("progress", null, null)
            execSQL("INSERT INTO progress VALUES ('batch',?)", arrayOf(batch))
            compileStatement("INSERT INTO tracks(source,playlist,listIndex,state) VALUES (?,?,?, 'PENDING')").use { insert ->
                entries.forEach {
                    insert.bindString(1, SpotifyData.source(it))
                    insert.bindString(2, it.playlist)
                    insert.bindLong(3, it.playlistIndex.toLong())
                    insert.executeInsert()
                }
            }
            execSQL("""UPDATE tracks SET state='FOUND',
                item=(SELECT item FROM choices WHERE choices.source=tracks.source)
                WHERE source IN (SELECT source FROM choices)""")
        }
    }

    fun clear() {
        writableDatabase.transaction {
            for (table in listOf("tracks", "choices", "progress", "sent", "playlists")) delete(table, null, null)
        }
    }

    fun update(rows: List<ImportRow>, manual: Boolean = false) {
        writableDatabase.transaction {
            for (row in rows) {
                val data = row.item?.let(SpotifyData::encode)
                execSQL("UPDATE tracks SET state=?,item=? WHERE id=?", arrayOf(row.state.name, data, row.id))
                if (manual) {
                    val source = SpotifyData.source(row.entry)
                    if (data != null) {
                        execSQL("INSERT OR REPLACE INTO choices VALUES (?,?)", arrayOf(source, data))
                        execSQL("UPDATE tracks SET state='FOUND',item=? WHERE source=? AND state NOT IN ('SAVED','SKIPPED')",
                            arrayOf(data, source))
                    }
                }
            }
        }
    }

    private fun get(sql: String, vararg args: String): String? =
        readableDatabase.rawQuery(sql, args).use { if (it.moveToFirst()) it.getString(0) else null }

    fun startTransfer(account: String): String? {
        val batch = get("SELECT value FROM progress WHERE key='batch'") ?: return null
        writableDatabase.execSQL("INSERT OR IGNORE INTO progress VALUES ('account',?)", arrayOf(account))
        return batch.takeIf { get("SELECT value FROM progress WHERE key='account'") == account }
    }

    fun playlist(batch: String, account: String, name: String) =
        get("SELECT remote FROM playlists WHERE batch=? AND account=? AND name=?", batch, account, name)?.ifEmpty { null }

    // Пустой remote означает, что запрос на создание отправлен, но подтверждения ещё нет.
    fun creating(batch: String, account: String, key: String) {
        writableDatabase.execSQL("INSERT OR IGNORE INTO playlists VALUES (?,?,?,'')", arrayOf(batch, account, key))
    }

    fun uncertain() = get("""SELECT 1 FROM playlists WHERE remote=''
        AND batch=(SELECT value FROM progress WHERE key='batch') LIMIT 1""") != null

    fun sent(batch: String, account: String, row: ImportRow) =
        get("SELECT 1 FROM sent WHERE batch=? AND account=? AND target=?", batch, account, row.destinationKey()) != null

    fun saved(batch: String, account: String, row: ImportRow, newPlaylistId: String?) {
        writableDatabase.transaction {
            if (newPlaylistId != null) execSQL("INSERT OR REPLACE INTO playlists VALUES (?,?,?,?)",
                arrayOf(batch, account, row.playlistKey(), newPlaylistId))
            execSQL("INSERT OR IGNORE INTO sent VALUES (?,?,?)", arrayOf(batch, account, row.destinationKey()))
            execSQL("UPDATE tracks SET state='SAVED' WHERE id=?", arrayOf(row.id))
        }
    }
}
