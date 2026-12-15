package by.hradovich.ytlite

import android.app.AlertDialog
import android.content.DialogInterface
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator

class SpotifyPage(private val act: MainActivity, parent: ViewGroup) : AppPage {
    override val view: View = LayoutInflater.from(act).inflate(R.layout.page_spotify, parent, false)
    private val list: RecyclerView = view.findViewById(R.id.spotifyList)
    private val results = ResultsAdapter()
    private val listener = ::render
    private var header: HeaderHolder? = null
    private var filter = Filter.ALL
    private var firstRowId: Long? = null
    private var dialog: AlertDialog? = null

    private enum class Filter(val label: Int) {
        ALL(R.string.spotify_filter_all),
        FOUND(R.string.spotify_filter_found),
        REVIEW(R.string.spotify_filter_review),
        MISSING(R.string.spotify_filter_missing);

        fun matches(state: MatchState): Boolean = when (this) {
            ALL -> true
            FOUND -> state == MatchState.FOUND || state == MatchState.SAVED
            REVIEW -> state == MatchState.REVIEW
            MISSING -> state == MatchState.MISSING
        }
    }

    init {
        view.findViewById<View>(R.id.back).setOnClickListener { act.closePage(this) }
        list.layoutManager = LinearLayoutManager(act)
        list.adapter = ConcatAdapter(HeaderAdapter(), results)
        (list.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                SpotifyImport.listen(listener)
                render()
            }

            override fun onViewDetachedFromWindow(v: View) {
                SpotifyImport.unlisten(listener)
                dialog?.dismiss()
            }
        })
    }

    private fun render() {
        val rows = SpotifyImport.rows
        val first = rows.firstOrNull()?.id
        if (firstRowId != first) {
            firstRowId = first
            filter = Filter.ALL
        }
        val visible = if (filter == Filter.ALL) rows else rows.filter { filter.matches(it.state) }
        results.submitList(visible)
        header?.bind(rows, visible.isEmpty())
    }

    private fun current(row: ImportRow) = SpotifyImport.rows.firstOrNull { it.id == row.id }

    private fun canEdit(row: ImportRow) = SpotifyImport.step == ImportStep.IDLE &&
        current(row)?.state?.let { it != MatchState.SAVED } == true

    private fun pickFile() {
        if (SpotifyImport.step != ImportStep.IDLE) return
        if (SpotifyImport.rows.isEmpty()) act.pickSpotifyFile()
        else showDialog(AlertDialog.Builder(act)
            .setTitle(R.string.spotify_replace)
            .setMessage(R.string.spotify_replace_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.spotify_pick) { _, _ ->
                if (SpotifyImport.step == ImportStep.IDLE) act.pickSpotifyFile()
            })
    }

    private fun clearImport() {
        showDialog(AlertDialog.Builder(act)
            .setMessage(R.string.spotify_clear_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.clear) { _, _ ->
                if (SpotifyImport.step == ImportStep.IDLE) SpotifyImport.clear()
            })
    }

    private fun confirmSave() {
        if (SpotifyImport.step != ImportStep.IDLE) return
        val account = Auth.active
        if (account == null || !Auth.loggedIn) {
            Toast.makeText(act, R.string.sign_in_needed, Toast.LENGTH_SHORT).show()
            return
        }
        val rows = SpotifyImport.rows
        val count = rows.count { it.state == MatchState.FOUND && it.item != null }
        if (count == 0) return
        val name = account.name.ifBlank { act.getString(R.string.spotify_save_current_account) }
        val message = buildString {
            append(act.getString(R.string.spotify_save_message, name, count))
            if (rows.any { it.state == MatchState.PENDING || it.state == MatchState.REVIEW }) {
                append("\n\n")
                append(act.getString(R.string.spotify_save_partial))
            }
            if (SpotifyImport.uncertain) {
                append("\n\n")
                append(act.getString(R.string.spotify_save_uncertain))
            }
        }
        showDialog(AlertDialog.Builder(act)
            .setTitle(R.string.spotify_save_account)
            .setMessage(message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.spotify_save_account) { _, _ -> SpotifyImport.save(account.id) })
    }

    private fun playable(row: ImportRow): MusicItem? = row.item?.takeIf {
        (row.state == MatchState.FOUND || row.state == MatchState.SAVED) && it.playable
    }

    private fun label(item: MusicItem) = listOf(item.title, item.subtitle).filter { it.isNotBlank() }.joinToString(" · ")

    private fun original(entry: SpotifyEntry) = listOf(entry.title, entry.artist, entry.album)
        .filter { it.isNotBlank() }.distinct().joinToString(" · ")

    private fun preview(item: MusicItem) = MusicNav.playTracks(act, listOf(item.toQueue()), 0)

    private fun choose(row: ImportRow, item: MusicItem?) {
        if (canEdit(row)) current(row)?.let { SpotifyImport.choose(it, item) }
    }

    private fun inspect(row: ImportRow) {
        val latest = current(row) ?: return
        val item = latest.item
        val builder = AlertDialog.Builder(act).setTitle(original(latest.entry))
        if (!canEdit(latest)) {
            builder.setMessage(item?.let(::label) ?: act.getString(latest.state.label()))
                .setNegativeButton(R.string.cancel, null)
            if (item?.playable == true) {
                builder.setPositiveButton(R.string.spotify_preview) { _, _ -> preview(item) }
            }
            showDialog(builder)
            return
        }

        val actions = buildList<Pair<Int, () -> Unit>> {
            if (latest.state == MatchState.REVIEW && item != null) {
                add(R.string.spotify_use_match to { confirmMatch(latest, item) })
            } else if (item?.playable == true) {
                add(R.string.spotify_preview to { preview(item) })
            } else if (item?.type == MusicItem.Type.SONG && latest.state == MatchState.MISSING) {
                add(R.string.music_retry_stream to {
                    MusicNav.retry(act, item) { found ->
                        if (view.isAttachedToWindow && canEdit(latest) && current(latest) === latest) {
                            confirmMatch(latest, found)
                        }
                    }
                })
            }
            add(R.string.spotify_find_manually to { editQuery(latest, SpotifyImport.query(latest.entry)) })
            if (latest.state != MatchState.SKIPPED) add(R.string.spotify_skip to { choose(latest, null) })
        }
        showDialog(builder
            .setItems(actions.map { act.getText(it.first) }.toTypedArray()) { _, position ->
                actions[position].second()
            }
            .setNegativeButton(R.string.cancel, null))
    }

    private fun editQuery(row: ImportRow, query: String, hint: Int? = null) {
        if (!canEdit(row)) return
        val input = EditText(act).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setHint(R.string.music_search_hint)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(query)
            setSelection(query.length)
        }
        val padding = (24 * act.resources.displayMetrics.density).toInt()
        val content = FrameLayout(act).apply {
            setPadding(padding, 0, padding, 0)
            addView(input, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val builder = AlertDialog.Builder(act)
            .setTitle(R.string.spotify_find_manually)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.search, null)
        hint?.let { builder.setMessage(it) }
        val searchDialog = showDialog(builder)
        fun submit() {
            val text = input.text.toString().trim()
            if (text.isNotEmpty() && canEdit(row)) {
                searchDialog.dismiss()
                findCandidates(row, text)
            }
        }
        searchDialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submit() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                submit()
                true
            } else false
        }
        input.requestFocus()
        searchDialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    private fun findCandidates(row: ImportRow, query: String) {
        val loading = showDialog(AlertDialog.Builder(act)
            .setMessage(R.string.spotify_searching)
            .setNegativeButton(R.string.cancel, null))
        SpotifyImport.candidates(row, query) { matches ->
            if (!loading.isShowing || !view.isAttachedToWindow) return@candidates
            loading.dismiss()
            if (!canEdit(row)) return@candidates
            when {
                matches == null -> editQuery(row, query, R.string.spotify_search_failed)
                matches.isEmpty() -> editQuery(row, query, R.string.spotify_no_candidates)
                else -> showCandidates(row, query, matches)
            }
        }
    }

    private fun showCandidates(row: ImportRow, query: String, matches: List<MusicItem>) {
        showDialog(AlertDialog.Builder(act)
            .setTitle(original(row.entry))
            .setItems(matches.map(::label).toTypedArray()) { _, position ->
                confirmMatch(row, matches[position]) { showCandidates(row, query, matches) }
            }
            .setNegativeButton(R.string.back) { _, _ -> editQuery(row, query) })
    }

    private fun confirmMatch(row: ImportRow, item: MusicItem, back: () -> Unit = { inspect(row) }) {
        val builder = AlertDialog.Builder(act)
            .setTitle(original(row.entry))
            .setMessage(act.getString(R.string.spotify_row_match, label(item)))
            .setNegativeButton(R.string.back) { _, _ -> back() }
            .setPositiveButton(R.string.spotify_use_match) { _, _ -> choose(row, item) }
        if (item.type == MusicItem.Type.SONG) builder.setNeutralButton(R.string.spotify_preview, null)
        val confirmation = showDialog(builder)
        if (item.type == MusicItem.Type.SONG) {
            confirmation.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener { preview(item) }
        }
    }

    private fun showDialog(builder: AlertDialog.Builder): AlertDialog {
        dialog?.dismiss()
        return builder.show().also { shown ->
            dialog = shown
            shown.setOnDismissListener { if (dialog === shown) dialog = null }
        }
    }

    private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val fileHint = view.findViewById<View>(R.id.spotifyFileHint)
        private val pick = view.findViewById<Button>(R.id.spotifyPick)
        private val clear = view.findViewById<Button>(R.id.spotifyClear)
        private val actions = view.findViewById<View>(R.id.spotifyActions)
        private val searchHint = view.findViewById<View>(R.id.spotifyPrivacyHint)
        private val search = view.findViewById<Button>(R.id.spotifySearch)
        private val play = view.findViewById<Button>(R.id.spotifyPlay)
        private val save = view.findViewById<Button>(R.id.spotifySave)
        private val progress = view.findViewById<TextView>(R.id.spotifyProgress)
        private val error = view.findViewById<TextView>(R.id.spotifyError)
        private val filters = view.findViewById<View>(R.id.spotifyFilters)
        private val filterEmpty = view.findViewById<View>(R.id.spotifyFilterEmpty)
        private val chips = mapOf(
            Filter.ALL to view.findViewById<TextView>(R.id.spotifyAll),
            Filter.FOUND to view.findViewById<TextView>(R.id.spotifyFound),
            Filter.REVIEW to view.findViewById<TextView>(R.id.spotifyReview),
            Filter.MISSING to view.findViewById<TextView>(R.id.spotifyMissing),
        )

        init {
            pick.setOnClickListener { pickFile() }
            clear.setOnClickListener { clearImport() }
            search.setOnClickListener {
                when (SpotifyImport.step) {
                    ImportStep.IDLE -> SpotifyImport.search()
                    ImportStep.SEARCHING, ImportStep.SAVING -> SpotifyImport.pause()
                    else -> Unit
                }
            }
            play.setOnClickListener {
                val songs = SpotifyImport.rows.mapNotNull(::playable).distinctBy { it.id }.map { it.toQueue() }
                MusicNav.playTracks(act, songs, 0)
            }
            save.setOnClickListener { confirmSave() }
            chips.forEach { (type, chip) ->
                chip.isFocusable = true
                chip.setOnClickListener {
                    filter = type
                    render()
                }
            }
        }

        fun bind(rows: List<ImportRow>, noResults: Boolean) {
            val step = SpotifyImport.step
            val idle = step == ImportStep.IDLE
            val canPause = step == ImportStep.SEARCHING || step == ImportStep.SAVING
            val hasRows = rows.isNotEmpty()
            val counts = rows.groupingBy { it.state }.eachCount()
            val pending = counts[MatchState.PENDING] ?: 0
            val found = counts[MatchState.FOUND] ?: 0
            val saved = counts[MatchState.SAVED] ?: 0

            fileHint.isVisible = !hasRows
            pick.setText(if (hasRows) R.string.spotify_replace else R.string.spotify_pick)
            pick.isEnabled = idle
            clear.isVisible = hasRows
            clear.isEnabled = idle
            actions.isVisible = hasRows
            searchHint.isVisible = pending > 0 && idle
            val retry = pending == 0 && rows.any { it.state == MatchState.MISSING || it.state == MatchState.REVIEW }
            search.isEnabled = canPause || (idle && (pending > 0 || retry))
            search.setText(when {
                canPause -> R.string.spotify_pause
                step == ImportStep.PAUSING -> R.string.spotify_pausing
                retry -> R.string.music_retry_unmatched
                pending in 1 until rows.size -> R.string.spotify_continue
                else -> R.string.spotify_start
            })
            play.isEnabled = rows.any { playable(it) != null }
            save.isEnabled = idle && found > 0

            val activity = when (step) {
                ImportStep.IDLE -> null
                ImportStep.READING -> R.string.spotify_reading
                ImportStep.SEARCHING -> R.string.spotify_searching
                ImportStep.SAVING -> R.string.spotify_saving
                ImportStep.PAUSING -> R.string.spotify_pausing
            }
            val totals = act.getString(R.string.spotify_counts, pending, saved, counts[MatchState.SKIPPED] ?: 0)
            progress.text = listOfNotNull(activity?.let(act::getString), totals.takeIf { hasRows }).joinToString("\n")
            progress.isVisible = progress.text.isNotEmpty()
            error.text = SpotifyImport.error?.let(act::getString).orEmpty()
            error.isVisible = error.text.isNotEmpty()
            filters.isVisible = hasRows
            filterEmpty.isVisible = hasRows && noResults
            chips.forEach { (type, chip) ->
                val count = when (type) {
                    Filter.ALL -> rows.size
                    Filter.FOUND -> found + saved
                    Filter.REVIEW -> counts[MatchState.REVIEW] ?: 0
                    Filter.MISSING -> counts[MatchState.MISSING] ?: 0
                }
                val selected = filter == type
                chip.text = act.getString(type.label, count)
                if (chip.isSelected != selected) {
                    chip.isSelected = selected
                    chip.setBackgroundResource(if (selected) R.drawable.chip_selected else R.drawable.chip)
                    chip.setTextColor(act.getColor(if (selected) R.color.bg else R.color.text))
                }
            }
        }
    }

    private inner class HeaderAdapter : RecyclerView.Adapter<HeaderHolder>() {
        override fun getItemCount() = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = HeaderHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.header_spotify, parent, false),
        )

        override fun onBindViewHolder(holder: HeaderHolder, position: Int) {
            header = holder
            val rows = SpotifyImport.rows
            holder.bind(rows, rows.none { filter.matches(it.state) })
        }

        override fun onViewRecycled(holder: HeaderHolder) {
            if (header === holder) header = null
        }
    }

    private inner class ResultHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val source = view.findViewById<TextView>(R.id.spotifyOriginal)
        private val match = view.findViewById<TextView>(R.id.spotifyMatch)
        private val state = view.findViewById<TextView>(R.id.spotifyState)

        fun bind(row: ImportRow) {
            val entry = row.entry
            val kind = when (entry.kind) {
                SpotifyKind.TRACK -> R.string.spotify_kind_track
                SpotifyKind.ALBUM -> R.string.spotify_kind_album
                SpotifyKind.ARTIST -> R.string.spotify_kind_artist
            }
            source.text = original(entry)
            match.text = row.item?.let { act.getString(R.string.spotify_row_match, label(it)) }.orEmpty()
            match.isVisible = row.item != null
            val status = if (row.state == MatchState.MISSING && row.item != null) R.string.spotify_unavailable
                else row.state.label()
            state.text = listOf(act.getString(status), act.getString(kind), entry.playlist)
                .filter { it.isNotBlank() }.joinToString(" · ")
            state.setTextColor(act.getColor(if (row.state == MatchState.REVIEW) R.color.link else R.color.sub))
            itemView.setOnClickListener { inspect(row) }
        }
    }

    private inner class ResultsAdapter : ListAdapter<ImportRow, ResultHolder>(object : DiffUtil.ItemCallback<ImportRow>() {
        override fun areItemsTheSame(old: ImportRow, new: ImportRow) = old.id == new.id
        override fun areContentsTheSame(old: ImportRow, new: ImportRow) = old == new
    }) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ResultHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.item_spotify, parent, false),
        )

        override fun onBindViewHolder(holder: ResultHolder, position: Int) = holder.bind(getItem(position))
    }

    private fun MatchState.label(): Int = when (this) {
        MatchState.PENDING -> R.string.spotify_state_pending
        MatchState.FOUND -> R.string.spotify_state_found
        MatchState.REVIEW -> R.string.spotify_state_review
        MatchState.MISSING -> R.string.spotify_state_missing
        MatchState.SKIPPED -> R.string.spotify_state_skipped
        MatchState.SAVED -> R.string.spotify_state_saved
    }
}
