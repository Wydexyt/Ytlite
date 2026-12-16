package by.hradovich.ytlite

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Вся навигация в загрузках работает по сохранённому списку, включая запуск из середины. */
class DownloadsPage(private val act: MainActivity, parent: ViewGroup, private val key: String?) : AppPage {
    override val view = LayoutInflater.from(act).inflate(R.layout.page_channel, parent, false) as LinearLayout
    private val title = view.findViewById<TextView>(R.id.topTitle)
    private val status = TextView(act)
    private val cacheButton = TextView(act)
    private val action = view.findViewById<TextView>(R.id.musicYouTube)
    private val message = view.findViewById<TextView>(R.id.message)
    private val progress = view.findViewById<View>(R.id.progress)
    private val adapter = MusicSectionsAdapter(act, ::open, ::menu)
    private val owner = OfflineMusic.owner
    private var generation = 0
    private var tracks = emptyList<QItem>()
    private val listener: () -> Unit = { refresh() }

    init {
        view.findViewById<View>(R.id.back).setOnClickListener { act.closePage(this) }
        title.setText(R.string.offline_title)
        view.findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(act)
            adapter = this@DownloadsPage.adapter
        }
        val pad = (act.resources.displayMetrics.density * 16).toInt()
        status.setPadding(pad, pad / 2, pad, pad / 2)
        status.setTextColor(act.getColor(R.color.sub))
        status.visibility = View.GONE
        view.addView(status, 1)
        if (key == null) {
            cacheButton.setPadding(pad, pad / 2, pad, pad / 2)
            cacheButton.minimumHeight = pad * 3
            cacheButton.gravity = android.view.Gravity.CENTER_VERTICAL
            cacheButton.setTextColor(act.getColor(R.color.link))
            cacheButton.setOnClickListener { configureCache() }
            view.addView(cacheButton, 2)
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                OfflineMusic.listen(listener)
                refresh()
            }
            override fun onViewDetachedFromWindow(v: View) {
                generation++
                OfflineMusic.unlisten(listener)
            }
        })
    }

    private fun refresh() {
        val token = ++generation
        if (owner != OfflineMusic.owner) return
        val store = OfflineMusic.store(owner)
        Net.io.execute {
            val state = store.snapshot()
            val cache = OfflineMusic.cache(owner)
            val cached = if (key == null) cache.bytes() else 0L
            act.runOnUiThread {
                if (token != generation || owner != OfflineMusic.owner || !view.isAttachedToWindow) return@runOnUiThread
                cacheButton.text = act.getString(R.string.audio_cache_size, Formatter.formatShortFileSize(act, cached),
                    limitLabel(cache.limit))
                render(state)
            }
        }
    }

    private fun limitLabel(limit: Long) = if (limit == 0L) act.getString(R.string.audio_cache_off)
        else Formatter.formatShortFileSize(act, limit)

    private fun configureCache() {
        val cache = OfflineMusic.cache(owner)
        val limits = listOf(0L, 512L, 1024L, 2048L, 5120L).map { it * 1024 * 1024 }
        android.app.AlertDialog.Builder(act).setTitle(R.string.audio_cache_title)
            .setSingleChoiceItems(limits.map(::limitLabel).toTypedArray(), limits.indexOf(cache.limit)) { dialog, index ->
                dialog.dismiss()
                OfflineMusic.configureCache(owner, limits[index])
            }
            .setNeutralButton(R.string.audio_cache_clear) { _, _ ->
                android.app.AlertDialog.Builder(act).setMessage(R.string.audio_cache_confirm)
                    .setPositiveButton(R.string.audio_cache_clear) { _, _ -> OfflineMusic.configureCache(owner, cache.limit, true) }
                    .setNegativeButton(R.string.cancel, null).show()
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun render(state: OfflineSnapshot) {
        progress.visibility = View.GONE
        val current = state.sets.find { it.original.key == key }
        title.text = current?.original?.title ?: act.getString(R.string.offline_title)
        tracks = if (key == null) state.songs else current?.tracks.orEmpty()
        val sections = buildList {
            if (key == null) {
                val lists = state.sets.filter { it.original.playlist || it.tracks.isEmpty() }.map {
                    val set = it.original
                    MusicItem(MusicItem.Type.PLAYLIST, set.key, set.title,
                        act.getString(R.string.offline_count, it.tracks.size, set.total), it.tracks.firstOrNull()?.thumb)
                }
                if (lists.isNotEmpty()) add(MusicSection(act.getString(R.string.offline_lists), lists, true))
            }
            if (tracks.isNotEmpty()) add(MusicSection(act.getString(R.string.offline_songs),
                tracks.map { MusicItem(MusicItem.Type.SONG, it.id, it.title, it.channel, it.thumb) }, true))
        }
        adapter.submit(sections)
        message.setText(if (key == null) R.string.offline_empty else R.string.offline_missing)
        message.visibility = if (sections.isEmpty() && !OfflineMusic.busy) View.VISIBLE else View.GONE
        status.text = when {
            OfflineMusic.busy -> OfflineMusic.progress
            current != null -> act.getString(R.string.offline_count, tracks.size, current.original.total)
            else -> listOfNotNull(OfflineMusic.summary, act.getString(R.string.offline_used, Formatter.formatFileSize(act, state.bytes)))
                .joinToString("\n")
        }
        status.visibility = if (state.sets.isNotEmpty() || OfflineMusic.busy || OfflineMusic.summary != null) View.VISIBLE else View.GONE
        action.visibility = View.VISIBLE
        when {
            OfflineMusic.busy -> {
                action.setText(R.string.offline_stop)
                action.setOnClickListener { OfflineMusic.cancel() }
            }
            current != null && current.tracks.size < current.original.rows.size -> {
                action.setText(R.string.offline_retry)
                action.setOnClickListener { OfflineMusic.enqueue(act, current.original) }
            }
            tracks.isNotEmpty() -> {
                action.setText(R.string.play_all)
                action.setOnClickListener { play(0) }
            }
            else -> action.visibility = View.GONE
        }
    }

    private fun open(item: MusicItem, rows: List<MusicItem>) {
        if (item.type == MusicItem.Type.PLAYLIST) act.openDownloads(item.id)
        else play(rows.indexOf(item))
    }

    private fun play(index: Int) {
        if (index !in tracks.indices || owner != OfflineMusic.owner) return
        Queue.history.clear()
        Queue.history.addAll(tracks.subList(maxOf(0, index - 99), index))
        MusicNav.playTracks(act, tracks, index)
    }

    private fun menu(anchor: View, item: MusicItem) {
        if (item.type != MusicItem.Type.SONG) return remove(item)
        android.widget.PopupMenu(act, anchor).apply {
            menu.add(R.string.save_to_playlist).setOnMenuItemClickListener {
                MusicPlaylistDialog.show(act, item.toQueue())
                true
            }
            menu.add(R.string.offline_delete).setOnMenuItemClickListener {
                remove(item)
                true
            }
            show()
        }
    }

    private fun remove(item: MusicItem) {
        val key = if (item.type == MusicItem.Type.SONG) "song:" + item.id else item.id
        MusicNav.confirmRemoval(act, key, item.title)
    }
}
