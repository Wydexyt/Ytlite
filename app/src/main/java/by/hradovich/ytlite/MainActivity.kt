package by.hradovich.ytlite

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import com.google.common.util.concurrent.ListenableFuture

/** Единственное окно приложения: ленты, поиск, страницы каналов, статистика и плеер-панель. */
@OptIn(UnstableApi::class)
class MainActivity : Activity() {

    private class TabDef(val title: Int, val browseId: String, val needsLogin: Boolean, val navId: Int)

    private val tabs = listOf(
        TabDef(R.string.tab_home, "FEwhat_to_watch", false, R.id.navHome),
        TabDef(R.string.tab_subs, "FEsubscriptions", true, R.id.navSubs),
    )

    private lateinit var pager: ViewPager2
    private lateinit var feeds: List<Feed>
    private lateinit var navItems: List<View>
    private lateinit var accountIcon: ImageView
    private var shownAccount: String? = null
    private var firstFeedLoaded = false

    // страницы поверх лент
    private lateinit var pagesBox: FrameLayout
    private val pages = ArrayList<AppPage>()

    // поиск
    private lateinit var header: View
    private lateinit var searchBar: View
    private lateinit var searchContainer: FrameLayout
    private lateinit var suggestions: RecyclerView
    private lateinit var query: EditText
    private lateinit var searchFeed: Feed
    private var searchQuery = ""
    private var suggestGen = 0
    private val suggestAdapter = SuggestionAdapter(
        onPick = { submitSearch(it) },
        onInsert = { query.setText("$it "); query.setSelection(query.text.length) },
        onRemove = { q ->
            AlertDialog.Builder(this)
                .setMessage(getString(R.string.history_remove, q))
                .setPositiveButton(R.string.remove) { _, _ ->
                    Prefs.removeHistory(q)
                    updateSuggestions()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        },
    )

    // плеер
    private lateinit var panel: View
    private lateinit var player: PlayerScreen
    private lateinit var music: MusicScreen
    private lateinit var musicTab: MusicTab
    private lateinit var libraryTab: LibraryTab
    private var started = false

    // мини-плеер
    private lateinit var mini: View
    private lateinit var miniProgress: ProgressBar
    private lateinit var miniTitle: TextView
    private lateinit var miniChannel: TextView
    private lateinit var miniThumb: ImageView
    private lateinit var miniPlay: ImageButton
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            updateMiniProgress()
            if (controller?.isPlaying == true) ui.postDelayed(this, 1000)
        }
    }
    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = updateVideoTrack()

        override fun onEvents(player: Player, events: Player.Events) = updateMini()
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Lang.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        // Заставка с иконкой — пока не загрузится первая лента (не дольше 2 с)
        val splash = installSplashScreen()
        val splashStart = System.currentTimeMillis()
        splash.setKeepOnScreenCondition { !firstFeedLoaded && System.currentTimeMillis() - splashStart < 2000 }

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Рисуем и в области выреза камеры — иначе в полноэкранном режиме видео смещено от центра
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        accountIcon = findViewById(R.id.account)
        // Тестовая версия видна сразу — пометка β в шапке
        if (Updates.isBeta) findViewById<TextView>(R.id.appTitle).text = getString(R.string.app_name_beta)
        header = findViewById(R.id.header)
        searchBar = findViewById(R.id.searchBar)
        searchContainer = findViewById(R.id.searchContainer)
        suggestions = findViewById(R.id.suggestions)
        query = findViewById(R.id.query)
        pagesBox = findViewById(R.id.pages)
        mini = findViewById(R.id.mini)
        miniProgress = findViewById(R.id.miniProgress)
        miniTitle = findViewById(R.id.miniTitle)
        miniChannel = findViewById(R.id.miniChannel)
        miniThumb = findViewById(R.id.miniThumb)
        miniPlay = findViewById(R.id.miniPlay)
        pager = findViewById(R.id.pager)
        panel = findViewById(R.id.playerPanel)
        player = PlayerScreen(this, panel)
        music = MusicScreen(this, findViewById(R.id.musicPlayer))
        musicTab = MusicTab(this, pager)
        libraryTab = LibraryTab(this, pager)

        // Вкладки: каждая — отдельная лента, живут все три (кэш и позиция сохраняются)
        feeds = tabs.map { t ->
            Feed(this, getString(t.title), pager, { openVideo(it.id, it.title) }, t.needsLogin, "browse") {
                InnerTube.browse(t.browseId)
            }
        }
        // После лент — «Музыка» и «Библиотека»
        val pageViews = feeds.map { it.root } + musicTab.root + libraryTab.root
        pager.offscreenPageLimit = pageViews.size
        pager.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = pageViews.size
            override fun getItemViewType(position: Int) = position
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = pageViews[viewType]
                (v.parent as? ViewGroup)?.removeView(v)
                v.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                return object : RecyclerView.ViewHolder(v) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
        }
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                navItems.forEachIndexed { i, v -> v.alpha = if (i == position) 1f else 0.55f }
                when (position) {
                    MUSIC_TAB -> if (!musicTab.loaded) musicTab.load()
                    LIBRARY_TAB -> if (!libraryTab.loaded) libraryTab.load()
                    else -> if (!feeds[position].loaded) feeds[position].load()
                }
                query.setHint(if (position == MUSIC_TAB) R.string.music_search_hint else R.string.search_hint)
            }
        })

        navItems = tabs.map { findViewById<View>(it.navId) } + findViewById<View>(R.id.navMusic) + findViewById<View>(R.id.navLibrary)
        navItems.forEachIndexed { i, v ->
            v.setOnClickListener {
                closeAllPages()
                if (searchContainer.visibility == View.VISIBLE) exitSearch()
                if (pager.currentItem == i) {
                    when (i) {
                        MUSIC_TAB -> musicTab.scrollTop()
                        LIBRARY_TAB -> libraryTab.scrollTop()
                        else -> feeds[i].scrollTop()
                    }
                } else pager.setCurrentItem(i, false)
            }
        }

        // Поиск
        searchFeed = Feed(this, getString(R.string.search), searchContainer, { openVideo(it.id, it.title) }, false, "search") {
            InnerTube.search(searchQuery)
        }
        searchContainer.addView(searchFeed.root, 0)
        suggestions.layoutManager = LinearLayoutManager(this)
        suggestions.adapter = suggestAdapter
        findViewById<View>(R.id.searchBtn).setOnClickListener { enterSearch() }
        findViewById<View>(R.id.searchBack).setOnClickListener { exitSearch() }
        findViewById<View>(R.id.searchClear).setOnClickListener {
            query.setText("")
            showSuggestions()
        }
        query.setOnClickListener { showSuggestions() }
        query.setOnFocusChangeListener { _, has -> if (has) showSuggestions() }
        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suggestions.visibility == View.VISIBLE) updateSuggestions()
            }
        })
        query.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                submitSearch(query.text.toString())
                true
            } else false
        }

        accountIcon.setOnClickListener { showAccountMenu() }
        findViewById<View>(R.id.bell).setOnClickListener {
            setBadge(0)
            openPage(NotificationsPage(this, pagesBox))
        }

        mini.setOnClickListener {
            if (PlaybackService.isMusic(controller?.currentMediaItem)) showMusicPlayer() else expandPlayer()
        }
        miniPlay.setOnClickListener { controller?.let { if (it.isPlaying) it.pause() else it.play() } }
        findViewById<View>(R.id.miniClose).setOnClickListener {
            PlaybackService.instance?.requests?.cancel()
            Queue.endSession()
            controller?.run { stop(); clearMediaItems() }
            mini.visibility = View.GONE
        }

        shownAccount = Auth.active?.id
        navItems.forEachIndexed { i, v -> v.alpha = if (i == 0) 1f else 0.55f }
        // Сначала Главная, сразу после неё — остальные вкладки (только списки, превью — по мере показа)
        feeds[0].onFirstLoad = {
            firstFeedLoaded = true
            feeds.drop(1).forEach { if (!it.loaded) it.load() }
        }
        feeds[0].load()
        Updates.check(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Видео из ссылки (ACTION_VIEW), «Поделиться» (ACTION_SEND) или уведомления плеера. */
    private fun handleIntent(i: Intent?) {
        i ?: return
        val link = when (i.action) {
            Intent.ACTION_VIEW -> Links.parse(i.data)
            Intent.ACTION_SEND -> Links.parseText(i.getStringExtra(Intent.EXTRA_TEXT))
            else -> null
        }
        when {
            link != null -> openVideo(link.first, null, link.second)
            i.action == Intent.ACTION_VIEW || i.action == Intent.ACTION_SEND ->
                Toast.makeText(this, R.string.link_unsupported, Toast.LENGTH_SHORT).show()
            i.getBooleanExtra("offline_downloads", false) -> openDownloads()
            i.getBooleanExtra(EXTRA_EXPAND, false) ->
                if (PlaybackService.instance?.currentIsMusic == true) showMusicPlayer() else expandPlayer()
        }
        setIntent(Intent(this, MainActivity::class.java))
    }

    override fun onStart() {
        super.onStart()
        SpotifyImport.onLibraryChanged = ::onMusicLibraryChanged
        started = true
        val f = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        future = f
        f.addListener({
            val c = runCatching { f.get() }.getOrNull() ?: return@addListener
            controller = c
            c.addListener(playerListener)
            player.attach(c)
            music.attach(c)
            updateVideoTrack()
            updateMini()
        }, ContextCompat.getMainExecutor(this))
    }

    private var leftPipAt = 0L

    override fun onStop() {
        SpotifyImport.onLibraryChanged = null
        // окно «картинки в картинке» закрыли — как в YouTube, видео останавливается
        if (android.os.SystemClock.elapsedRealtime() - leftPipAt < 1500) controller?.pause()
        started = false
        updateVideoTrack() // окно скрыто — дальше только звук
        ui.removeCallbacks(tick)
        controller?.removeListener(playerListener)
        player.detach()
        music.detach()
        future?.let { MediaController.releaseFuture(it) }
        future = null
        controller = null
        super.onStop()
    }

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        feeds.forEach { it.refreshProgress() } // полоски «просмотрено»
        searchFeed.refreshProgress()
        pages.lastOrNull()?.onResume()
        updateAccountIcon()
        if (Auth.active?.id != shownAccount) accountChanged()
        checkNotifications()
        val acc = Auth.active
        if (acc != null && acc.name.isEmpty()) {
            Net.io.execute {
                val info = runCatching { InnerTube.accountInfo() }.getOrNull() ?: return@execute
                Auth.setInfo(acc, info.first, info.second)
                runOnUiThread { updateAccountIcon() }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        player.onConfigurationChanged()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            music.visible -> music.hide()
            player.expanded -> if (!player.onBack()) collapsePlayer()
            pages.isNotEmpty() -> if (!pages.last().onBack()) closePage(pages.last())
            searchContainer.visibility == View.VISIBLE ->
                if (suggestions.visibility == View.VISIBLE && searchFeed.loaded) hideSuggestions() else exitSearch()
            else -> super.onBackPressed()
        }
    }

    // ---------- плеер-панель ----------

    fun openVideo(id: String, title: String?, start: Long = 0) {
        if (music.visible) music.hide()
        player.open(id, title, start)
        expandPlayer()
    }

    /** Видео сразу с комментариями (уведомление об ответе). */
    fun openVideoComments(id: String, params: String?, commentId: String? = null) {
        if (music.visible) music.hide()
        player.openComments(id, params, commentId)
        expandPlayer()
    }

    /** Видео показывается только в развёрнутом плеере при открытом окне; иначе — только звук. */
    private fun updateVideoTrack() {
        val c = controller ?: return
        val video = started && player.expanded && !PlaybackService.audioOnly && !PlaybackService.isMusic(c.currentMediaItem)
        if (c.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_VIDEO) == !video) return
        c.trackSelectionParameters = c.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !video)
            .build()
    }

    fun onAudioOnlyChanged() = updateVideoTrack()

    fun expandPlayer() {
        if (player.expanded && panel.translationY == 0f) return
        hideKeyboard()
        // сначала снять обработчик конца сворачивания, иначе отмена анимации спрячет панель
        panel.animate().setListener(null)
        panel.animate().cancel()
        panel.visibility = View.VISIBLE
        if (!player.expanded) panel.translationY = (panel.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels).toFloat()
        player.setExpanded(true)
        updateVideoTrack()
        panel.animate().translationY(0f).alpha(1f).setDuration(260).setInterpolator(DecelerateInterpolator(2f))
            .setListener(null)
        updateMini()
    }

    fun collapsePlayer() {
        if (!player.expanded) return
        player.prepareCollapse()
        panel.animate().setListener(null)
        panel.animate().cancel()
        panel.animate().translationY(panel.height.toFloat()).setDuration(220).setInterpolator(DecelerateInterpolator(1.5f))
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    panel.animate().setListener(null)
                    panel.visibility = View.GONE
                    panel.alpha = 1f
                }
            })
        player.setExpanded(false)
        updateVideoTrack()
        updateMini()
    }

    /** Свайп вниз по видео: панель тянется за пальцем. */
    fun dragPlayer(dy: Float) {
        val d = dy.coerceAtLeast(0f)
        panel.translationY = d
        panel.alpha = 1f - (d / panel.height.coerceAtLeast(1)).coerceIn(0f, 0.5f)
        if (mini.visibility != View.VISIBLE && controller?.currentMediaItem != null) mini.visibility = View.VISIBLE
    }

    fun dragPlayerEnd(dy: Float) {
        if (dy > panel.height * 0.18f) collapsePlayer()
        else {
            panel.animate().translationY(0f).alpha(1f).setDuration(160).setListener(null)
            updateMini()
        }
    }

    // ---------- страницы: канал, статистика ----------

    fun openChannel(id: String) {
        if (player.expanded) collapsePlayer()
        openPage(ChannelPage(this, pagesBox, id))
    }

    fun openStats() = openPage(StatsPage(this, pagesBox))

    // ---------- музыка ----------

    fun openMusicPage(browseId: String, type: MusicItem.Type) {
        if (player.expanded) collapsePlayer()
        if (music.visible) music.hide()
        openPage(MusicPageView(this, pagesBox, browseId, type))
    }

    fun showMusicPlayer(q: QItem? = null) {
        if (player.expanded) collapsePlayer()
        hideKeyboard()
        music.show(q)
        updateMini()
    }

    fun onMusicHidden() = updateMini()

    fun onMusicLibraryChanged() {
        musicTab.libraryChanged()
        PlaybackService.instance?.refreshCarLibrary()
    }

    fun onPlaylistChanged(id: String) {
        onMusicLibraryChanged()
        if (libraryTab.loaded) libraryTab.reset()
        pages.filterIsInstance<MusicPageView>().forEach { it.playlistChanged(id) }
    }

    fun openSpotifyImport() = openPage(SpotifyPage(this, pagesBox))

    fun openDownloads(key: String? = null) {
        if (player.expanded) collapsePlayer()
        if (music.visible) music.hide()
        openPage(DownloadsPage(this, pagesBox, key))
    }

    fun openMusicVersions(text: String, youtubeOnly: Boolean = false) {
        if (music.visible) music.hide()
        openPage(MusicPageView(this, pagesBox, null, null, query = text, versions = true, youtubeOnly = youtubeOnly))
    }

    fun pickSpotifyFile() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Файловые менеджеры часто отдают CSV и JSON как обычный текст или бинарный файл.
            type = "*/*"
        }
        try {
            startActivityForResult(picker, SPOTIFY_FILE)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, R.string.import_file_error, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SPOTIFY_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        SpotifyImport.read(uri)
        if (pages.lastOrNull() !is SpotifyPage) openSpotifyImport()
    }

    fun openHistory() = openPage(HistoryPage(this, pagesBox))

    fun openPlaylist(id: String) {
        if (player.expanded) collapsePlayer()
        openPage(PlaylistPage(this, pagesBox, id))
    }

    private fun openPage(p: AppPage) {
        pages += p
        pagesBox.addView(p.view)
        p.view.translationX = resources.displayMetrics.widthPixels.toFloat()
        p.view.animate().translationX(0f).setDuration(220).setInterpolator(DecelerateInterpolator(2f))
    }

    fun closePage(p: AppPage) {
        pages.remove(p)
        p.view.animate().translationX(p.view.width.toFloat()).setDuration(200)
            .withEndAction { pagesBox.removeView(p.view) }
    }

    private fun closeAllPages() {
        pages.forEach { pagesBox.removeView(it.view) }
        pages.clear()
    }

    // ---------- поиск ----------

    private fun enterSearch() {
        closeAllPages()
        header.visibility = View.GONE
        searchBar.visibility = View.VISIBLE
        searchContainer.visibility = View.VISIBLE
        query.requestFocus()
        showSuggestions()
        getSystemService(InputMethodManager::class.java).showSoftInput(query, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun exitSearch() {
        hideKeyboard()
        searchBar.visibility = View.GONE
        header.visibility = View.VISIBLE
        searchContainer.visibility = View.GONE
        query.clearFocus()
    }

    private fun submitSearch(q: String) {
        val text = q.trim()
        if (text.isEmpty()) return
        query.setText(text)
        query.setSelection(text.length)
        Prefs.addHistory(text)
        // на вкладке «Музыка» ищем в YouTube Music
        if (pager.currentItem == MUSIC_TAB) {
            exitSearch()
            openPage(MusicPageView(this, pagesBox, null, null, query = text))
            return
        }
        searchQuery = text
        hideSuggestions()
        searchFeed.load()
    }

    private fun showSuggestions() {
        suggestions.visibility = View.VISIBLE
        updateSuggestions()
    }

    private fun hideSuggestions() {
        suggestions.visibility = View.GONE
        hideKeyboard()
        query.clearFocus()
    }

    private fun hideKeyboard() =
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)

    private fun updateSuggestions() {
        val q = query.text.toString().trim()
        val g = ++suggestGen
        val hist = Prefs.history.filter { q.isEmpty() || it.startsWith(q, ignoreCase = true) }
        suggestAdapter.set(hist.take(if (q.isEmpty()) 30 else 3).map { it to true })
        if (q.isEmpty()) return
        // небольшая задержка, чтобы не слать запрос на каждую букву
        ui.postDelayed({
            if (g != suggestGen) return@postDelayed
            Net.io.execute {
                val s = runCatching { InnerTube.suggestions(q) }.getOrDefault(emptyList())
                runOnUiThread {
                    if (g != suggestGen) return@runOnUiThread
                    val h = hist.take(3)
                    suggestAdapter.set(h.map { it to true } + s.filter { x -> h.none { it.equals(x, true) } }.map { it to false })
                }
            }
        }, 200)
    }

    // ---------- уведомления ----------

    private var notifCheckedAt = 0L
    private var notifFor: String? = null

    /** Счётчик непрочитанных — только при открытии приложения и не чаще раза в 5 минут (без фоновой работы). */
    private fun checkNotifications() {
        val acc = Auth.active
        findViewById<View>(R.id.bellBox).visibility = if (acc != null) View.VISIBLE else View.GONE
        if (acc == null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (notifFor == acc.id && now - notifCheckedAt < 5 * 60_000) return
        notifFor = acc.id
        notifCheckedAt = now
        Net.io.execute {
            val n = runCatching { InnerTube.unseenCount() }.onFailure { ErrorLog.log("Уведомления: счётчик", it) }.getOrNull() ?: return@execute
            runOnUiThread { if (Auth.active?.id == acc.id) setBadge(n) }
        }
    }

    private fun setBadge(n: Int) {
        val b = findViewById<TextView>(R.id.bellBadge)
        b.visibility = if (n > 0) View.VISIBLE else View.GONE
        b.text = if (n > 99) "99+" else n.toString()
    }

    // ---------- аккаунты и меню ----------

    private fun updateAccountIcon() {
        val acc = Auth.active
        if (acc?.avatar != null) accountIcon.loadAvatar(acc.avatar)
        else accountIcon.setImageResource(R.drawable.ic_account)
    }

    private fun accountChanged() {
        if (OfflineMusic.busy) OfflineMusic.cancel()
        if (pages.any { it is DownloadsPage || it is MusicPageView }) closeAllPages()
        shownAccount = Auth.active?.id
        PlaybackService.instance?.onMusicAccountChanged()
        setBadge(0)
        notifCheckedAt = 0
        checkNotifications()
        feeds.forEach { it.reset() }
        searchFeed.reset()
        musicTab.reset()
        if (libraryTab.loaded) libraryTab.reset()
        feeds.forEach { it.load() }
        if (searchQuery.isNotEmpty()) searchFeed.load()
    }

    private fun showAccountMenu() {
        val menu = PopupMenu(this, accountIcon)
        val accounts = Auth.accounts
        val active = Auth.active?.id
        accounts.forEachIndexed { i, a ->
            val title = (if (a.id == active) "✓ " else "    ") + a.name.ifEmpty { getString(R.string.account_n, i + 1) }
            menu.menu.add(0, i, i, title)
        }
        menu.menu.add(1, ADD, 100, R.string.add_account)
        if (active != null) menu.menu.add(1, LOGOUT, 101, R.string.logout)
        menu.menu.add(2, STATS, 102, R.string.stats)
        menu.menu.add(2, QUALITY_WIFI, 103, getString(R.string.quality_wifi, qualityName(Prefs.qualityWifi)))
        menu.menu.add(2, QUALITY_MOBILE, 104, getString(R.string.quality_mobile, qualityName(Prefs.qualityMobile)))
        menu.menu.add(2, SPONSOR, 105, R.string.sponsorblock_menu)
        menu.menu.add(2, SOUND, 105, R.string.sound_menu)
        menu.menu.add(2, PIP, 105, R.string.pip).apply { isCheckable = true; isChecked = Prefs.pip }
        menu.menu.add(2, LANGUAGE, 106, getString(R.string.language_menu, languageName(Prefs.language)))
        menu.menu.add(3, LOG, 107, R.string.error_log)
        menu.menu.add(3, CHANNEL, 108, getString(R.string.channel_menu, getString(if (Prefs.channel == "beta") R.string.channel_beta else R.string.channel_stable)))
        if (Updates.isBeta) menu.menu.add(3, ROLLBACK, 109, R.string.rollback_title)
        menu.menu.add(3, UPDATE, 110, getString(R.string.check_updates, BuildConfig.VERSION_NAME))
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                ADD -> startActivity(Intent(this, LoginActivity::class.java))
                LOGOUT -> AlertDialog.Builder(this)
                    .setMessage(getString(R.string.logout_confirm, Auth.active?.name.orEmpty()))
                    .setPositiveButton(R.string.logout) { _, _ ->
                        Auth.logout()
                        updateAccountIcon()
                        accountChanged()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                STATS -> openStats()
                QUALITY_WIFI -> chooseQuality(true)
                QUALITY_MOBILE -> chooseQuality(false)
                SPONSOR -> showSponsorSettings()
                SOUND -> showSound()
                PIP -> togglePip()
                LANGUAGE -> chooseLanguage()
                UPDATE -> Updates.check(this, force = true)
                CHANNEL -> chooseChannel()
                ROLLBACK -> Updates.rollback(this)
                LOG -> showErrorLog()
                else -> accounts.getOrNull(item.itemId)?.let {
                    if (it.id != active) {
                        Auth.switchTo(it.id)
                        updateAccountIcon()
                        accountChanged()
                    }
                }
            }
            true
        }
        menu.show()
    }

    // ---------- звук, картинка в картинке ----------

    private fun showSound() {
        val boosts = intArrayOf(0, 3, 6, 10)
        fun boostName(b: Int) = if (b == 0) getString(R.string.off) else "+$b dB"
        Options.show(
            this, getString(R.string.sound), listOf(
                Options.Toggle(getString(R.string.normalize), Prefs.normalize, getString(R.string.normalize_hint)) { Prefs.normalize = it },
                Options.Action(getString(R.string.boost_is, boostName(Prefs.boostDb))) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.boost)
                        .setSingleChoiceItems(boosts.map { boostName(it) }.toTypedArray(), boosts.indexOf(Prefs.boostDb)) { d, i ->
                            d.dismiss()
                            Prefs.boostDb = boosts[i]
                            if (boosts[i] > 0) Toast.makeText(this, R.string.battery_more, Toast.LENGTH_LONG).show()
                        }
                        .show()
                },
            )
        )
    }

    private fun togglePip() {
        if (Prefs.pip) {
            Prefs.pip = false
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.pip)
            .setMessage(R.string.pip_warning)
            .setPositiveButton(R.string.enable) { _, _ -> Prefs.pip = true }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Выход на рабочий стол с развёрнутым видео — продолжить в маленьком окне. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val c = controller ?: return
        if (!Prefs.pip || !player.expanded || !c.isPlaying || PlaybackService.audioOnly ||
            PlaybackService.isMusic(c.currentMediaItem)
        ) return
        val vs = c.videoSize
        val ratio = if (vs.width > 0 && vs.height > 0) {
            // Android принимает соотношение от 1:2.39 до 2.39:1
            val r = vs.width.toFloat() / vs.height
            when {
                r > 2.39f -> android.util.Rational(239, 100)
                r < 1 / 2.39f -> android.util.Rational(100, 239)
                else -> android.util.Rational(vs.width, vs.height)
            }
        } else android.util.Rational(16, 9)
        runCatching {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(ratio).build())
        }.onFailure { ErrorLog.log("Картинка в картинке", it) }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        player.setPip(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) leftPipAt = android.os.SystemClock.elapsedRealtime()
        updateVideoTrack()
    }

    private fun chooseChannel() {
        val values = arrayOf("stable", "beta")
        AlertDialog.Builder(this)
            .setTitle(R.string.channel)
            .setSingleChoiceItems(
                arrayOf(getString(R.string.channel_stable_long), getString(R.string.channel_beta_long)),
                values.indexOf(Prefs.channel)
            ) { d, i ->
                d.dismiss()
                Prefs.channel = values[i]
                if (values[i] == "beta") Updates.check(this, force = true)
                else if (Updates.isBeta) Updates.switchToStable(this) // стоит бета — обновиться до новой стабильной или откатиться
            }
            .show()
    }

    private fun languageName(l: String) = getString(
        when (l) {
            "ru" -> R.string.lang_ru
            "en" -> R.string.lang_en
            else -> R.string.lang_system
        }
    )

    private fun chooseLanguage() {
        val values = arrayOf("system", "ru", "en")
        AlertDialog.Builder(this)
            .setTitle(R.string.language)
            .setSingleChoiceItems(values.map { languageName(it) }.toTypedArray(), values.indexOf(Prefs.language)) { d, i ->
                d.dismiss()
                if (values[i] != Prefs.language) {
                    Prefs.language = values[i]
                    Lang.changed(this)
                    recreate()
                }
            }
            .show()
    }

    /** Настройки SponsorBlock: общий переключатель и категории. */
    private fun showSponsorSettings() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val main = android.widget.Switch(this).apply {
            text = getString(R.string.sb_auto)
            textSize = 16f
            isChecked = Prefs.sponsorBlock
            setPadding(0, pad / 2, 0, pad / 2)
        }
        box.addView(main)
        box.addView(TextView(this).apply {
            text = getString(R.string.sb_what)
            setTextColor(getColor(R.color.sub))
            textSize = 13f
            setPadding(0, pad / 2, 0, pad / 4)
        })
        val selected = Prefs.sponsorCategories.toMutableSet()
        val checks = SponsorBlock.CATEGORIES.map { (key, label) ->
            android.widget.CheckBox(this).apply {
                text = getString(label)
                isChecked = key in selected
                isEnabled = main.isChecked
                setOnCheckedChangeListener { _, c -> if (c) selected += key else selected -= key }
                box.addView(this)
            }
        }
        main.setOnCheckedChangeListener { _, c -> checks.forEach { it.isEnabled = c } }
        box.addView(TextView(this).apply {
            text = getString(R.string.sb_credit)
            setTextColor(getColor(R.color.sub))
            textSize = 11f
            setPadding(0, pad / 2, 0, pad / 2)
        })
        AlertDialog.Builder(this)
            .setTitle("SponsorBlock")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save) { _, _ ->
                Prefs.sponsorBlock = main.isChecked
                Prefs.sponsorCategories = selected
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showErrorLog() {
        val text = ErrorLog.read()
        val pad = (16 * resources.displayMetrics.density).toInt()
        val body = TextView(this).apply {
            this.text = text.ifEmpty { getString(R.string.no_errors) }
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.error_log)
            .setView(android.widget.ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.copy_all) { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("YT Lite errors", ErrorLog.export()))
                Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.clear) { _, _ -> ErrorLog.clear() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun chooseQuality(wifi: Boolean) {
        val values = intArrayOf(2160, 1440, 1080, 720, 480, 360, 240, 144, 0)
        val names = values.map { qualityName(it) }.toTypedArray()
        val cur = if (wifi) Prefs.qualityWifi else Prefs.qualityMobile
        AlertDialog.Builder(this)
            .setTitle(if (wifi) R.string.quality_wifi_title else R.string.quality_mobile_title)
            .setSingleChoiceItems(names, values.indexOf(cur)) { d, i ->
                if (wifi) Prefs.qualityWifi = values[i] else Prefs.qualityMobile = values[i]
                d.dismiss()
            }
            .show()
    }

    private fun qualityName(q: Int) = if (q == 0) getString(R.string.quality_max) else "${q}p"

    // ---------- мини-плеер ----------

    private fun updateMini() {
        val c = controller
        val item = c?.currentMediaItem
        if (c == null || item == null || c.playbackState == Player.STATE_IDLE || (player.expanded && panel.translationY == 0f) || music.visible) {
            if (!(player.expanded && panel.translationY > 0f)) mini.visibility = View.GONE
            ui.removeCallbacks(tick)
            return
        }
        mini.visibility = View.VISIBLE
        val md = c.mediaMetadata
        miniTitle.text = md.title ?: item.mediaMetadata.title
        miniChannel.text = md.artist ?: ""
        if (miniThumb.tag != item.mediaId) {
            miniThumb.tag = item.mediaId
            // у музыки — квадратная обложка
            val art = if (PlaybackService.isMusic(item)) (md.artworkUri ?: item.mediaMetadata.artworkUri)?.toString() else null
            miniThumb.load(art ?: "https://i.ytimg.com/vi/${item.mediaId}/mqdefault.jpg") { crossfade(false) }
            miniThumb.scaleType = if (art != null) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        }
        miniPlay.setImageResource(if (c.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        updateMiniProgress()
        ui.removeCallbacks(tick)
        if (c.isPlaying) ui.postDelayed(tick, 1000)
    }

    private fun updateMiniProgress() {
        val c = controller ?: return
        val d = c.duration
        miniProgress.progress = if (d > 0) (c.currentPosition * 1000 / d).toInt() else 0
    }

    companion object {
        private const val SPOTIFY_FILE = 701
        const val EXTRA_EXPAND = "expand"
        private const val MUSIC_TAB = 2
        private const val LIBRARY_TAB = 3
        private const val ADD = Menu.FIRST + 1000
        private const val LOGOUT = Menu.FIRST + 1001
        private const val QUALITY_WIFI = Menu.FIRST + 1002
        private const val QUALITY_MOBILE = Menu.FIRST + 1003
        private const val SPONSOR = Menu.FIRST + 1004
        private const val UPDATE = Menu.FIRST + 1005
        private const val LOG = Menu.FIRST + 1006
        private const val STATS = Menu.FIRST + 1007
        private const val LANGUAGE = Menu.FIRST + 1008
        private const val CHANNEL = Menu.FIRST + 1009
        private const val ROLLBACK = Menu.FIRST + 1010
        private const val SOUND = Menu.FIRST + 1011
        private const val PIP = Menu.FIRST + 1012
    }
}

/** Открыть канал из любого места интерфейса. */
fun Context.openChannel(id: String) {
    (this as? MainActivity)?.openChannel(id)
}
