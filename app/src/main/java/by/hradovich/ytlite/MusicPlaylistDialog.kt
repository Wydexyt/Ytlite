package by.hradovich.ytlite

import android.app.AlertDialog
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast

/** Выбранные трек и аккаунт не меняются при автопереходе или смене профиля. */
internal class MusicPlaylistDialog private constructor(
    private val act: MainActivity,
    private val account: String,
    private val song: QItem?,
) {
    companion object {
        fun show(act: MainActivity, song: QItem? = null) {
            val account = Auth.active?.id
            val error = when {
                account == null || !Auth.loggedIn -> R.string.sign_in_needed
                song == null && !Net.online() -> R.string.no_connection
                song != null && !MusicPlayback.videoId.matches(song.id) -> R.string.try_again
                else -> null
            }
            if (error != null) {
                Toast.makeText(act, error, Toast.LENGTH_SHORT).show()
                return
            }
            val dialog = MusicPlaylistDialog(act, requireNotNull(account), song)
            if (song == null) dialog.create() else dialog.choose(song.id)
        }
    }

    private fun active() = !act.isFinishing && !act.isDestroyed && Auth.active?.id == account && Auth.loggedIn
    private val copies = PlaylistCopyStore.forAccount(account)

    private fun choose(id: String) {
        val loading = AlertDialog.Builder(act).setTitle(R.string.save_to_playlist)
            .setMessage(R.string.loading)
            .setNeutralButton(R.string.new_playlist) { _, _ -> create() }
            .setNegativeButton(R.string.cancel, null).show()
        Net.io.execute {
            val online = Net.online()
            val result = runCatching { if (online) MusicPlaylists.choices(InnerTube.playlistsFor(id, account)) else emptyList() }
                .onFailure { ErrorLog.log("Выбор плейлиста", it) }
            val remote = result.getOrDefault(emptyList())
            val local = copies.copies(remote.mapTo(hashSetOf()) { "VL" + it.first })
                .map { copy -> Triple(copy.id, copy.title, copy.songs.any { it.queueId == id }) }
            val options = remote + local
            act.runOnUiThread {
                if (!loading.isShowing) return@runOnUiThread
                loading.dismiss()
                if (!active()) return@runOnUiThread
                val picker = AlertDialog.Builder(act).setTitle(R.string.save_to_playlist)
                    .setNeutralButton(R.string.new_playlist) { _, _ -> create() }
                    .setNegativeButton(R.string.cancel, null)
                when {
                    options.isEmpty() && !online -> picker.setMessage(R.string.no_connection)
                    options.isEmpty() && result.isFailure -> picker.setMessage(R.string.try_again)
                    options.isEmpty() -> picker.setMessage(R.string.music_create_first)
                    else -> {
                        val labels = options.mapIndexed { i, (_, title, saved) ->
                            val name = if (i < remote.size) title else act.getString(R.string.copy_target, title)
                            if (saved) "✓  $name" else name
                        }
                        picker.setItems(labels.toTypedArray()) { _, index ->
                            val (playlistId, title, saved) = options[index]
                            if (saved && index < remote.size && PlaylistCopyStore.supports(playlistId))
                                save(title, playlistId, onlyHere = true)
                            else if (saved) Toast.makeText(act, R.string.music_already_saved, Toast.LENGTH_SHORT).show()
                            else if (index >= remote.size) offerCopy(playlistId, title)
                            else save(title, playlistId)
                        }
                    }
                }
                picker.show()
            }
        }
    }

    private fun create() {
        if (!active()) return
        if (!Net.online()) {
            Toast.makeText(act, R.string.no_connection, Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(act).apply {
            setHint(R.string.playlist_name)
            setSingleLine()
        }
        val pad = (20 * act.resources.displayMetrics.density).toInt()
        val dialog = AlertDialog.Builder(act).setTitle(R.string.new_playlist)
            .setMessage(R.string.music_private_playlist)
            .setView(FrameLayout(act).apply { setPadding(pad, pad / 2, pad, 0); addView(input) })
            .setPositiveButton(R.string.create, null)
            .setNegativeButton(R.string.cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val title = input.text.toString().trim()
            if (title.isEmpty()) {
                input.error = act.getString(R.string.playlist_name)
                return@setOnClickListener
            }
            dialog.dismiss()
            save(title)
        }
    }

    private fun offerCopy(id: String, title: String) {
        if (!active()) return
        AlertDialog.Builder(act).setTitle(title).setMessage(R.string.copy_offer)
            .setPositiveButton(R.string.copy_keep) { _, _ -> save(title, id, onlyHere = true) }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun save(title: String, playlistId: String? = null, onlyHere: Boolean = false) {
        if (!active()) return
        val playlists = MusicPlaylists { endpoint, body -> Music.post(endpoint, body, accountId = account) }
        Net.io.execute {
            val result = runCatching {
                if (playlistId == null) playlists.create(title, song?.id)
                else {
                    if (!onlyHere) playlists.add(playlistId, requireNotNull(song).id)
                    playlistId
                }
            }.onFailure { ErrorLog.log("Сохранение в плейлист", it) }
            val id = result.getOrNull()
            val copied = id != null && PlaylistCopyStore.supports(id) && runCatching {
                copies.remember(id, title, song)
            }.onFailure { ErrorLog.log("Копия плейлиста", it) }.isSuccess
            act.runOnUiThread {
                if (!active()) return@runOnUiThread
                if (result.isFailure && playlistId != null && PlaylistCopyStore.supports(playlistId)) {
                    offerCopy(playlistId, title)
                    return@runOnUiThread
                }
                if (id != null) act.onPlaylistChanged(id)
                val msg = when {
                    result.isFailure -> act.getString(if (Net.online()) R.string.try_again else R.string.no_connection)
                    !copied -> act.getString(if (onlyHere) R.string.try_again else R.string.copy_failed)
                    onlyHere -> act.getString(R.string.copy_saved_local, title)
                    song == null -> act.getString(R.string.music_created, title)
                    else -> act.getString(R.string.copy_saved, title)
                }
                Toast.makeText(act, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
