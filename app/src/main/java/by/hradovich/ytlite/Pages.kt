package by.hradovich.ytlite

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load

/** Страница поверх лент внутри главного окна (канал, статистика). Мини-плеер и вкладки остаются видны. */
interface AppPage {
    val view: View
    /** Обработать «назад» внутри страницы; false — закрыть страницу. */
    fun onBack(): Boolean = false
    fun onResume() {}
}

/** Страница канала: шапка с подпиской и видео с догрузкой. */
class ChannelPage(private val act: MainActivity, parent: ViewGroup, private val id: String) : AppPage {
    override val view: View = LayoutInflater.from(act).inflate(R.layout.page_channel, parent, false)
    private val list: RecyclerView = view.findViewById(R.id.list)
    private val progress: ProgressBar = view.findViewById(R.id.progress)
    private val message: TextView = view.findViewById(R.id.message)
    private val header = HeaderAdapter()
    private val videos = VideoAdapter { v -> act.openVideo(v.id, v.title) }
    private var info: ChannelInfo? = null
    private var continuation: String? = null
    private var loading = false
    private var streamsSelected = false
    private var streamsPage: Page? = null
    private var generation = 0

    init {
        view.findViewById<View>(R.id.back).setOnClickListener { act.closePage(this) }
        val lm = LinearLayoutManager(act)
        list.layoutManager = lm
        list.adapter = ConcatAdapter(header, videos)
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && lm.findLastVisibleItemPosition() >= rv.adapter!!.itemCount - 5) loadMore()
            }
        })
        videos.showSkeleton()
        progress.visibility = View.GONE
        Net.io.execute {
            val r = runCatching { InnerTube.channel(id) }
            act.runOnUiThread {
                progress.visibility = View.GONE
                r.onSuccess {
                    info = it
                    view.findViewById<TextView>(R.id.topTitle).text = it.title
                    header.notifyItemInserted(0)
                    showPage(it.videos)
                }.onFailure {
                    ErrorLog.log("Канал $id", it)
                    videos.submit(emptyList())
                    message.text = act.errorText(R.string.channel_error, it)
                    message.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onResume() = videos.refreshProgress()

    private fun showPage(page: Page) {
        videos.submit(page.items)
        continuation = page.continuation
        message.setText(R.string.empty)
        message.visibility = if (page.items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun selectStreams(selected: Boolean) {
        val channel = info ?: return
        val params = channel.streamsParams ?: return
        if (streamsSelected == selected && (loading || !selected || streamsPage != null)) return
        streamsSelected = selected
        val g = ++generation
        loading = false
        continuation = null
        list.scrollToPosition(0)
        header.notifyItemChanged(0)
        val page = if (selected) streamsPage else channel.videos
        if (page != null) {
            showPage(page)
            return
        }

        message.visibility = View.GONE
        videos.showSkeleton()
        loading = true
        Net.io.execute {
            val r = runCatching { InnerTube.channelStreams(id, params) }
            act.runOnUiThread {
                if (g != generation) return@runOnUiThread
                loading = false
                r.onSuccess {
                    streamsPage = it
                    showPage(it)
                }.onFailure {
                    ErrorLog.log("Трансляции канала $id", it)
                    videos.submit(emptyList())
                    message.text = act.errorText(R.string.channel_error, it)
                    message.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun loadMore() {
        if (loading) return
        val token = continuation ?: return
        val g = generation
        loading = true
        Net.io.execute {
            val r = runCatching { InnerTube.more("browse", token, forChannel = true) }
            act.runOnUiThread {
                if (g != generation) return@runOnUiThread
                loading = false
                r.onSuccess {
                    videos.append(it.items)
                    continuation = it.continuation
                }.onFailure { continuation = null }
            }
        }
    }

    private inner class HeaderAdapter : RecyclerView.Adapter<HeaderAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val banner: ImageView = v.findViewById(R.id.chBanner)
            val avatar: ImageView = v.findViewById(R.id.chAvatar)
            val title: TextView = v.findViewById(R.id.chTitle)
            val meta: TextView = v.findViewById(R.id.chMeta)
            val subscribe: TextView = v.findViewById(R.id.chSubscribe)
            val videoTab: TextView = v.findViewById(R.id.chVideoTab)
            val streamsTab: TextView = v.findViewById(R.id.chStreamsTab)
        }

        override fun getItemCount() = if (info == null) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel_header, parent, false))

        override fun onBindViewHolder(h: VH, position: Int) {
            val i = info ?: return
            h.title.text = i.title
            h.meta.text = i.meta
            h.avatar.loadAvatar(i.avatar)
            if (i.banner != null) {
                h.banner.visibility = View.VISIBLE
                h.banner.load(i.banner) { crossfade(false) }
            }
            h.subscribe.bindSubscribe(i.id, i.subscribed)
            h.streamsTab.visibility = if (i.streamsParams != null) View.VISIBLE else View.GONE
            listOf(h.videoTab, h.streamsTab).forEachIndexed { index, tab ->
                val streams = index == 1
                val selected = streamsSelected == streams
                tab.setBackgroundResource(if (selected) R.drawable.chip_selected else R.drawable.chip)
                tab.setTextColor(act.getColor(if (selected) R.color.bg else R.color.text))
                tab.isSelected = selected
                tab.setOnClickListener { selectStreams(streams) }
            }
        }
    }
}

/** Экран «Статистика»: время просмотра, фон, сэкономленный трафик, SponsorBlock, каналы. */
class StatsPage(private val act: MainActivity, parent: ViewGroup) : AppPage {
    override val view: View = LayoutInflater.from(act).inflate(R.layout.page_stats, parent, false)
    private val body: android.widget.LinearLayout = view.findViewById(R.id.statsBody)
    private val chips = listOf<TextView>(view.findViewById(R.id.pWeek), view.findViewById(R.id.pMonth), view.findViewById(R.id.pAll))
    private val periods = listOf<Int?>(7, 30, null)
    private var selected = 0
    private val density = act.resources.displayMetrics.density

    init {
        view.findViewById<View>(R.id.back).setOnClickListener { act.closePage(this) }
        chips.forEachIndexed { i, c -> c.setOnClickListener { select(i) } }
        select(0)
    }

    private fun dp(v: Int) = (v * density).toInt()

    private fun select(i: Int) {
        selected = i
        chips.forEachIndexed { k, c ->
            c.setBackgroundResource(if (k == i) R.drawable.chip_selected else R.drawable.chip)
            c.setTextColor(if (k == i) 0xFF0F0F0F.toInt() else act.getColor(R.color.text))
        }
        render(Stats.summary(periods[i]))
    }

    private fun duration(ms: Long): String {
        val min = ms / 60_000
        return if (min >= 60) act.getString(R.string.dur_hm, min / 60, min % 60) else act.getString(R.string.dur_m, min)
    }

    private fun render(s: Stats.Summary) {
        body.removeAllViews()
        card(act.getString(R.string.stat_watch), duration(s.watch))
        body.addView(BarChart(act, s.perDay).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)).apply { topMargin = dp(4) }
        })
        card(act.getString(R.string.stat_bg), duration(s.bg))
        card(
            act.getString(R.string.stat_saved), "≈ " + android.text.format.Formatter.formatShortFileSize(act, s.saved),
            act.getString(R.string.stat_saved_hint)
        )
        card(act.getString(R.string.stat_sb), act.getString(R.string.stat_sb_value, s.skips, duration(s.skipMs)))
        card(act.getString(R.string.stat_videos), s.videos.toString())
        if (s.topChannels.isNotEmpty()) {
            label(act.getString(R.string.stat_top_channels))
            s.topChannels.forEach { (name, ms) -> row(name, duration(ms)) }
        }
    }

    private fun label(text: String) = body.addView(TextView(act).apply {
        this.text = text
        setTextColor(act.getColor(R.color.sub))
        textSize = 13f
        setPadding(0, dp(18), 0, dp(6))
    })

    private fun card(title: String, value: String, hint: String? = null) {
        label(title)
        body.addView(TextView(act).apply {
            text = value
            setTextColor(act.getColor(R.color.text))
            textSize = 24f
            paint.isFakeBoldText = true
        })
        if (hint != null) body.addView(TextView(act).apply {
            text = hint
            setTextColor(act.getColor(R.color.sub))
            textSize = 11f
        })
    }

    private fun row(left: String, right: String) {
        val r = android.widget.LinearLayout(act).apply { setPadding(0, dp(4), 0, dp(4)) }
        r.addView(TextView(act).apply {
            text = left
            setTextColor(act.getColor(R.color.text))
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(TextView(act).apply {
            text = right
            setTextColor(act.getColor(R.color.sub))
            textSize = 15f
        })
        body.addView(r)
    }
}

/** Простой столбчатый график времени просмотра по дням. */
@android.annotation.SuppressLint("ViewConstructor")
class BarChart(ctx: android.content.Context, private val data: List<Pair<java.util.Date, Long>>) : View(ctx) {
    private val bar = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE8304A.toInt() }
    private val empty = android.graphics.Paint().apply { color = 0xFF272727.toInt() }

    override fun onDraw(c: android.graphics.Canvas) {
        if (data.isEmpty()) return
        val max = data.maxOf { it.second }.coerceAtLeast(1)
        val w = width.toFloat() / data.size
        val gap = (w * 0.25f).coerceAtMost(6f)
        data.forEachIndexed { i, (_, v) ->
            val h = if (v > 0) (height * v / max.toFloat()).coerceAtLeast(4f) else 3f
            c.drawRect(i * w + gap / 2, height - h, (i + 1) * w - gap / 2, height.toFloat(), if (v > 0) bar else empty)
        }
    }
}
