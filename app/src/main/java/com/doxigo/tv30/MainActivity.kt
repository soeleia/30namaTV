package com.doxigo.tv30

import android.content.Context
import android.content.Intent
import android.annotation.SuppressLint
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.leanback.app.BrowseSupportFragment
import androidx.leanback.app.RowsSupportFragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.BaseGridView
import androidx.leanback.widget.DiffCallback
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.OnItemViewSelectedListener
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.PresenterSelector
import androidx.leanback.widget.SinglePresenterSelector
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import coil3.imageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.size.Scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONTokener

class MainActivity : TvActivity() {
    private var rail: Rail? = null
    private var intro: Intro? = null
    private var introAt = 0L
    private val home get() = supportFragmentManager.findFragmentById(R.id.browse_host) as? HomeFragment

    /**
     * How long home drawn from the last run waits before it arrives. It is ready a few hundred ms
     * in, and the motion logo dissolving that soon only flashes, so it plays its first [INTRO_HOLD]
     * ms. The whole arrival waits, not just the logo, so the rows still rise as it dissolves.
     * Home fetched fresh never waits.
     */
    val introLeft get() = if (intro == null) 0L else introAt + INTRO_HOLD - SystemClock.elapsedRealtime()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The launcher's icon over a task it did not start itself: one [restart] made (after sign-in,
        // a language change), a Play Next entry's, the installer's Open. Their root intent is not
        // the launcher's, so Android starts this second home on top of the task instead of bringing
        // it forward, and Back from it showed the old player. It steps aside, and what was there
        // shows. Either launcher's category: a TV's, or a phone launcher's on a sideloaded box.
        if (!isTaskRoot && intent.action == Intent.ACTION_MAIN &&
            (intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER) || intent.hasCategory(Intent.CATEGORY_LAUNCHER))) {
            finish()
            return
        }
        // Like the official app: without a session every launch opens on the QR login, which
        // offers to carry on as a guest.
        if (savedInstanceState == null && !Api.loggedIn && !intent.getBooleanExtra(EXTRA_GUEST, false)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.rail_screen)
        if (savedInstanceState == null) supportFragmentManager.beginTransaction().replace(R.id.browse_host, HomeFragment()).commit()
        rail = Rail(this, Rail.Section.HOME) { home?.mainFragment?.view }
        // From the launcher's Play Next row (WatchNext): straight into the player, on the row's
        // episode if it names one, or a followed series' page, with home loading behind it for
        // Back. The intro would only play unseen under them.
        val play = if (savedInstanceState == null) intent.getIntExtra(WatchNext.EXTRA_PLAY, 0) else 0
        val details = if (savedInstanceState == null) intent.getStringExtra(WatchNext.EXTRA_DETAILS) else null
        // This activity is exported: an extra that is not JSON (another app's, a damaged row's) opens nothing rather than crashing the launch.
        fun json(text: String?) = text?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (play != 0) startActivity(PlayerActivity.intent(this, play, intent.getBooleanExtra(WatchNext.EXTRA_FREE, false),
            intent.getStringExtra(WatchNext.EXTRA_FILE), json(intent.getStringExtra(WatchNext.EXTRA_TITLE))))
        else json(details)?.let(::openDetails)
        if (play != 0 || details != null) Intro.shown = true
        // The first home of the process opens on the intro, which plays while home loads.
        if (!Intro.shown) {
            Intro.shown = true
            if (!HomeOptions(this).instant) {
                intro = Intro(this)
                introAt = SystemClock.elapsedRealtime()
            }
        }
    }

    /**
     * Home coming to the front (back from the player, out of standby) looks for a new release, at
     * most every six hours (AppUpdates.checkDue): a process the TV keeps for days still finds it the
     * same day. Five seconds on: a launch's first seconds belong to home's own requests.
     */
    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            delay(5_000)
            AppUpdates.check()
        }
    }

    /** Another page's rail asked for one of home's rows. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_JUMP)) jumpTo(intent.getIntExtra(EXTRA_JUMP, HomeFragment.TOP))
    }

    fun jumpTo(row: Int) {
        home?.jumpTo(row)
    }

    /** Home has something to focus, its rows or the note in their place: the rail can take the remote, and the intro leaves. */
    fun homeReady() {
        rail?.ready()
        intro?.leave()
    }

    override fun onSettled() {
        home?.settled()
    }

    override fun onDestroy() {
        intro?.dispose()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) home?.pressed = true
        return (supportFragmentManager.backStackEntryCount == 0 &&
            (home?.noticeBack(event) == true || rail?.openOnBack(event) == true || home?.upToHero(event) == true)) ||
            super.dispatchKeyEvent(event)
    }

    companion object {
        const val EXTRA_GUEST = "guest"
        private const val EXTRA_JUMP = "jump"
        private const val INTRO_HOLD = 1_500L

        /** A fresh task on home, with [then] (a page to come back to, say) on top of it. */
        fun restart(activity: android.app.Activity, guest: Boolean = false, then: Intent? = null) {
            val home = Intent(activity, MainActivity::class.java)
                .putExtra(EXTRA_GUEST, guest)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            activity.startActivities(listOfNotNull(home, then).toTypedArray())
        }

        /** Back to the home already running underneath, at [row]. */
        fun jump(context: android.content.Context, row: Int): Intent =
            Intent(context, MainActivity::class.java).putExtra(EXTRA_JUMP, row)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}

class HomeFragment : BrowseSupportFragment() {
    private val rows = ArrayObjectAdapter(CardRowPresenter())
    private val rowsByKey = mutableMapOf<Int, ListRow>()
    private val options by lazy { HomeOptions(requireContext()) }
    private var firstRow = TOP
    private var savingData = Settings.saveData
    private val posters = PosterPresenter(108, 162)
    private val tiles = SinglePresenterSelector(TilePresenter(208, 117))
    private val lists = SinglePresenterSelector(ListsPresenter())
    /** A title row: posters, ended by a poster-sized "see all" card where the row has a catalogue. */
    private val titles = object : PresenterSelector() {
        private val seeAll = SeeAllPresenter(108, 162)
        override fun getPresenter(item: Any?): Presenter = if ((item as Card).icon != null) seeAll else posters
        override fun getPresenters(): Array<Presenter> = arrayOf(posters, seeAll)
    }
    /** 30nama's promoted titles over the rows. It owns the billboard; the rows reach it through [PromoHero.follow]. */
    private var hero: PromoHero? = null
    /**
     * Its titles, kept for a hero still to come: home's answer can beat home's own view (one kept from
     * the last run, or a quick server while the TV is busy opening the page). The rows waited for the
     * view and the titles were lost, so home opened on the first poster under no hero.
     */
    private var promoted = emptyList<JSONObject>()
    /** A downloaded release, in the top end corner above the hero (UpdateNotice). */
    private var notice: UpdateNotice? = null
    private var loaded = false
    /** The remote has been pressed on home: until then it rests where home put it, which [keepFirstRow] keeps. */
    var pressed = false
    /** The rows came in while the rail had another section up, home's view gone: they rise when it is back. */
    private var riseOnView = false
    /** Why home failed, when it failed before its view was made (a warm start answers that fast): the note shows once it is. */
    private var noteOnView: String? = null
    /** The rows' stand-in while home is fetched with nothing kept to draw ([showSkeleton]), and whether it is wanted, home's view made or not. */
    private var bones: View? = null
    private var awaiting = false
    /** The TMDB key the trending row was fetched with: one saved in Settings since brings the row in on return. */
    private var trendingKey: String? = null
    /** The card focus rests on while a held D-pad races past, and its row: the billboard catches up on release. */
    private var waiting: Pair<Card, ArrayObjectAdapter?>? = null
    /** Where in which row the remote last rested, which says the way it is heading (see [follow]). */
    private var restRow: ArrayObjectAdapter? = null
    private var restAt = -1
    /** The covers either side of it on their way into the image cache, by URL, and the wait before they start. */
    private var nearby = emptyMap<String, Disposable>()
    private var nearing: Job? = null
    /** The rows grid: its selection is the row the remote is on. */
    private val rowsGrid get() = (mainFragment as? RowsSupportFragment)?.verticalGridView
    /** The row [fadePast] last faded the others for, and the grid whose children follow it. */
    private var focusedRow = -1
    private var grid: VerticalGridView? = null
    /** When home last fetched everything, set back if home itself failed ([fetched]), and the wait for the next time (see [keepFresh]). */
    private var loadedAt = 0L
    private var freshness: Job? = null
    /** Library.changes as the My List row was fetched: it is fetched again only after a toggle. */
    private var watchlistAt = Library.changes
    private val session = Api.sessionId

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        firstRow = options.firstRow
        // The activity's rail carries the brand, search and the sections, so Leanback's own
        // title bar and section list stay off.
        headersState = HEADERS_DISABLED
        adapter = rows
        onItemViewClickedListener = OnItemViewClickedListener { _, item, _, _ -> (item as? Card)?.onClick?.invoke() }
        onItemViewSelectedListener = OnItemViewSelectedListener { _, item, _, row ->
            (item as? Card)?.let { feature(it, (row as? ListRow)?.adapter as? ArrayObjectAdapter) }
            fadePast()
        }
        load()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Library.revision.collectLatest { revision ->
                    if (Api.loggedIn && Api.sessionId == session && revision != watchlistAt && (!loaded || !stale)) {
                        loadWatchlist()
                    }
                }
            }
        }
    }

    /** The billboard follows focus, but not through a held D-pad: rewriting it per card would make the row stutter. */
    private fun feature(card: Card, row: ArrayObjectAdapter?) {
        nearing?.cancel()
        if (Motion.fast) waiting = card to row else follow(card, row)
    }

    /** The D-pad was let go (see TvActivity.onSettled). */
    fun settled() {
        waiting?.let { (card, row) -> follow(card, row) }
        waiting = null
    }

    /**
     * The billboard takes [card]. Once the remote has rested on it as long as the billboard waits,
     * the covers either side start downloading too: two ahead the way it is heading, one behind.
     * A cover the CDN no longer holds comes from 30nama's origin in Iran, seconds away, and every
     * press used to wait for its own; now the next one is usually here already. Billboard's
     * request shape (1280x720, centre-crop) makes it a memory hit. Covers the remote has left
     * behind are dropped; the focused one never is, since the billboard's load may be riding on
     * it (App's DeDupe). Their TMDB logos (Logos) start at once and finish even once the remote
     * has moved on, as a lookup cut off at the next press used to leave the billboard asking afresh.
     * None of it with Settings.saveData.
     */
    // ponytail: neighbours in the row only; the rows above and below wait for their own rest.
    private fun follow(card: Card, row: ArrayObjectAdapter?) {
        hero?.follow(card)
        // By sameness, not identity: a card a refresh left unchanged is not bound again, so its
        // view still hands over the Card of the load before, which the row no longer holds.
        val at = row?.let { (0 until it.size()).indexOfFirst { i -> (it.get(i) as? Card)?.let { c -> c === card || SAME_CARD.areItemsTheSame(c, card) } == true } } ?: -1
        val step = if (row === restRow && at < restAt) -1 else 1
        restRow = row
        restAt = at
        if (row == null || at < 0 || Settings.saveData) return
        val nearCards = listOf(at + step, at + 2 * step, at - step).mapNotNull { i -> if (i in 0 until row.size()) row.get(i) as? Card else null }
        val near = nearCards.mapNotNull { it.backdrop }
        context?.let { context -> nearCards.mapNotNull { it.source }.forEach { lifecycleScope.launch { Logos.prefetch(context, it) } } }
        nearing = lifecycleScope.launch {
            delay(REST)
            val context = context ?: return@launch
            val keep = near + listOfNotNull(card.backdrop)
            nearby.forEach { (url, load) -> if (url !in keep) load.dispose() }
            nearby = near.associateWith { url ->
                nearby[url] ?: context.imageLoader.enqueue(ImageRequest.Builder(context).data(url).size(1280, 720).scale(Scale.FILL).build())
            }
        }
    }

    /**
     * Rows that scroll above the focused one fade out on their way up instead of being cut off
     * at the billboard's foot, and come back as the remote returns to them. Rows recycle, so
     * each one takes the right alpha again as it is attached.
     *
     * The row is the grid's own selection, never BrowseSupportFragment.selectedPosition: Leanback
     * posts that one, so read here it is still the row just left, and on the way up it faded out
     * the row the remote had just landed on (and on Up again the hero came back over no rows).
     */
    private fun fadePast() {
        val rowsGrid = rowsGrid ?: return
        if (rowsGrid === grid && rowsGrid.selectedPosition == focusedRow) return
        focusedRow = rowsGrid.selectedPosition
        if (rowsGrid !== grid) {
            grid = rowsGrid
            // The row below the screen is attached too, so its posters are on their way before Down shows it.
            rowsGrid.prefetchAttachedRows()
            rowsGrid.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(view: View) {
                    view.animate().cancel()
                    view.alpha = if (rowsGrid.getChildAdapterPosition(view) < rowsGrid.selectedPosition) 0f else 1f
                }

                override fun onChildViewDetachedFromWindow(view: View) = Unit
            })
        }
        for (i in 0 until rowsGrid.childCount) {
            // Selection can land mid-layout (focus restored while rows attach and detach), when the
            // grid's child list has a gap; a row skipped here takes its alpha as it attaches.
            val row = rowsGrid.getChildAt(i) ?: continue
            val past = rowsGrid.getChildAdapterPosition(row) < focusedRow
            val alpha = if (past) 0f else 1f
            row.animate().cancel()
            if (row.alpha == alpha) continue
            row.animate().alpha(alpha).setStartDelay(0).setInterpolator(Motion.easeOut)
                .setDuration(if (past) Motion.EXIT else Motion.ENTER).withLayer().start()
        }
    }

    /** Brings the row at [key] under the billboard and puts the remote on it; [TOP] is the hero, else the first row. */
    fun jumpTo(key: Int) {
        if (key == TOP && hero?.focus() == true) {
            setSelectedPosition(0, false)
            return
        }
        val row = rowsByKey[key] ?: rowsByKey.minByOrNull { rank(it.key) }?.value ?: return
        openRows()
        setSelectedPosition(rows.indexOf(row), true)
        mainFragment?.view?.requestFocus()
    }

    private fun openRows() {
        val root = view ?: return
        root.findViewById<ViewGroup>(androidx.leanback.R.id.browse_container_dock)?.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        root.findViewById<View>(androidx.leanback.R.id.browse_frame)?.isFocusable = true
    }

    /**
     * Up from the first row: only the hero is above it, or with no hero the update notice. A key
     * hook, because Leanback answers Up from the first row with its own empty title view and the
     * press goes nowhere.
     */
    fun upToHero(event: KeyEvent): Boolean =
        event.keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN && rowsGrid?.selectedPosition == 0 &&
            mainFragment?.view?.hasFocus() == true && (hero?.focus() == true || notice?.focus() == true)

    /** Back on the update notice puts it away rather than opening the rail. */
    fun noticeBack(event: KeyEvent) = notice?.back(event) == true

    /** The rows sit on the billboard: its art and text behind, the rows' dock below it. */
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val browse = super.onCreateView(inflater, container, savedInstanceState)!!
        val root = inflater.inflate(R.layout.billboard, container, false) as FrameLayout
        root.addView(browse)
        browse.findViewById<ViewGroup>(androidx.leanback.R.id.browse_container_dock)?.let { dock ->
            (dock.layoutParams as ViewGroup.MarginLayoutParams).topMargin = resources.getDimensionPixelSize(R.dimen.billboard_height)
            // Leanback returns browse_dummy. Its child browse_frame can take focus even
            // while its dock blocks descendants, which would hide the featured title.
            if (!loaded) {
                dock.alpha = 0f
                dock.translationY = Motion.travel(16 * resources.displayMetrics.density)
                dock.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                browse.findViewById<View>(androidx.leanback.R.id.browse_frame).isFocusable = false
            }
        }
        val scope = viewLifecycleOwner.lifecycleScope
        hero = PromoHero(root, scope, Billboard(root, scope), browse).apply {
            onUp = { notice?.focus() }
            onDown = {
                if (rowsByKey.isNotEmpty()) {
                    openRows()
                    browse.requestFocus()
                }
            }
            if (!hints(root.context).getBoolean(HELD_OK, false)) onRows = {
                root.removeCallbacks(hint)
                root.postDelayed(hint, REST)
            }
            show(promoted)
        }
        // Back to the hero's button, or to the rows with no hero.
        notice = UpdateNotice(root, requireActivity(), viewLifecycleOwner) { jumpTo(TOP) }.apply { arrived = loaded }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (riseOnView) view.post { rise() }
        if (awaiting) showSkeleton()
        noteOnView?.let { why -> view.post { showNote(why) } }
        noteOnView = null
    }

    override fun onDestroyView() {
        view?.removeCallbacks(hint)
        hero = null
        notice = null
        bones = null
        super.onDestroyView()
    }

    /**
     * Held OK is the only way to take a title off Continue Watching, and nothing said so. The first
     * time the remote rests on one of that row's posters the app's notice says it, once on this TV,
     * and never to a remote racing along the row: it waits out the rest the billboard's art waits.
     */
    private val hint = Runnable {
        val row = rowsByKey[CONTINUE] ?: return@Runnable
        val context = context ?: return@Runnable
        if (Motion.fast || rowsGrid?.let { it.hasFocus() && it.selectedPosition == rows.indexOf(row) } != true) return@Runnable
        context.toast(getString(R.string.continue_hint))
        hints(context).edit().putBoolean(HELD_OK, true).apply()
        hero?.onRows = {}
    }

    private fun hints(context: Context) = context.getSharedPreferences("home", Context.MODE_PRIVATE)

    /**
     * The rows' place while home is fetched with nothing kept to draw meanwhile (a first launch, a
     * new account, Retry): a row of the grids' breathing bones (Pager.kt's Skeleton) where the first
     * row's posters stand under the billboard's room, in place of Leanback's stock spinner. One
     * row: the next one's posters would start under the 540dp screen's foot. Nothing the remote can
     * reach; it goes as the rows rise ([rise]) or the note takes their place.
     */
    private fun showSkeleton() {
        awaiting = true
        val root = view as? ViewGroup ?: return
        if (bones != null) return
        val bone = Skeleton(VISIBLE_POSTERS, 108, 162)
        val gap = resources.getDimensionPixelSize(R.dimen.lb_browse_item_horizontal_spacing)
        val row = LinearLayout(root.context)
        repeat(bone.count) {
            row.addView(bone.presenter.onCreateViewHolder(row).view,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        }
        root.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = resources.getDimensionPixelSize(R.dimen.billboard_height) + resources.getDimensionPixelSize(R.dimen.rows_title_room)
            marginStart = resources.getDimensionPixelSize(R.dimen.content_start)
        })
        row.alpha = 0f
        row.animate().alpha(1f).setInterpolator(Motion.easeOut).setDuration(Motion.ENTER).start()
        bones = row
    }

    private fun hideSkeleton() {
        awaiting = false
        val row = bones ?: return
        bones = null
        row.animate().alpha(0f).setInterpolator(Motion.easeOut).setDuration(Motion.EXIT).withEndAction { (row.parent as? ViewGroup)?.removeView(row) }.start()
    }

    override fun onStart() {
        val onHero = hero?.active == true
        super.onStart()
        if (savingData != Settings.saveData) {
            savingData = Settings.saveData
            rowsGrid?.let { grid ->
                grid.prefetchAttachedRows()
                for (i in 0 until grid.childCount) {
                    grid.getChildAt(i)?.findViewById<BaseGridView>(androidx.leanback.R.id.row_content)?.prefetchAttachedRows()
                }
            }
            if (savingData) {
                nearing?.cancel()
                nearby.values.forEach { it.dispose() }
                nearby = emptyMap()
            }
        }
        if (firstRow != options.firstRow) {
            firstRow = options.firstRow
            rowsByKey.entries.sortedBy { rank(it.key) }.forEachIndexed { index, (_, row) ->
                val old = rows.indexOf(row)
                if (old != index) rows.move(old, index)
            }
            focusedRow = -1
            keepFirstRow()
        }
        // Leanback hands the rows the remote on every start; back from the title page or the player, it returns to the hero.
        if (onHero) hero?.focus()
        // The note in the rows' place asks again on its own, as the title page's does.
        if (view?.findViewById<View>(R.id.home_note) != null) return retry()
        if (!loaded) return
        if (Api.loggedIn && !stale) lifecycleScope.launch { loadContinueWatching() }
        if (!stale && Tmdb.key != trendingKey) lifecycleScope.launch { loadTrending() }
        keepFresh()
    }

    override fun onStop() {
        freshness?.cancel()
        super.onStop()
    }

    private val stale get() = SystemClock.elapsedRealtime() - loadedAt >= STALE

    /**
     * As the official home does, everything is fetched again once it is half an hour old: at once
     * if home comes back to the front that old, else once it has been in front that long. The
     * count only runs while home is started.
     */
    private fun keepFresh() {
        freshness?.cancel()
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        freshness = lifecycleScope.launch {
            while (true) {
                delay(loadedAt + STALE - SystemClock.elapsedRealtime())
                refresh()
            }
        }
    }

    /**
     * The hero, every row, the lists and the user (their days left) fetched again and swapped in
     * place: rows keep their slots and the cards still in them (see [setRow]), so focus and each
     * row's place hold. Whatever fails keeps what it had, quietly; home itself is asked for again
     * soon ([fetched]).
     */
    private fun refresh() {
        loadedAt = SystemClock.elapsedRealtime() // under way counts as fresh: no second one starts over it
        val context = context ?: return
        lifecycleScope.launch {
            trendingKey = Tmdb.key
            val trending = async { Trending.titles(context) }
            coroutineScope {
                if (Api.loggedIn) {
                    launch { loadUser() }
                    launch { runCatching { Library.load() } }
                    launch { if (loadContinueWatching()) lookForEpisodes() }
                    launch { loadWatchlist() }
                }
                launch { runCatching { fetchHome() }.onSuccess { keep(HomeCache.HOME, it); showHome(it) }.onFailure { fetched(it) } }
                launch { loadMenu() }
            }
            showLists()
            showTrending(trending.await())
        }
    }

    /**
     * Home's own fetch is over, with a home on screen. One that failed ([error]) left the old rows
     * there, so the next is due after [RETRY], not [STALE]; [keepFresh] had already set out on the
     * long wait, so it starts over. A cancelled one is no failure: its screen or its account is gone.
     */
    private fun fetched(error: Throwable?) {
        val early = if (error == null || error is CancellationException) 0L else STALE - RETRY
        loadedAt = SystemClock.elapsedRealtime() - early
        keepFresh()
    }

    /**
     * With home from the last run on disk (see [drawKept]) it is drawn at once and arrives as the
     * intro allows; the fetch below then lands on it as a refresh does, unchanged cards untouched.
     * Without one, home arrives when the catalogue answers, as it always did, or its rows' place
     * says why it didn't (see [showNote]).
     */
    private fun load() {
        lifecycleScope.launch {
            val arrival = if (!drawKept()) null else {
                // The fetch under way counts as fresh: a return to home meanwhile reloads only what moves (onStart).
                loadedAt = SystemClock.elapsedRealtime()
                launch {
                    delay((activity as? MainActivity)?.introLeft ?: 0)
                    arrive()
                }
            }
            if (arrival == null) showSkeleton()
            if (!Api.initialize()) {
                if (arrival == null) return@launch showNote(getString(R.string.no_internet))
                // Home from the last run stays up and says so quietly, once it is in; it fetches as
                // soon as a server answers again.
                arrival.join()
                context?.toast(getString(R.string.no_internet))
                do delay(RETRY) while (!Api.initialize())
            }
            // Account and menu requests must not hold ready catalogue rows behind the intro.
            val home = async { runCatching { fetchHome() } }
            launch { loadMenu() }
            if (Api.loggedIn) {
                launch { loadUser(); showLists() }
                launch { runCatching { Library.load() } }
                launch { if (loadContinueWatching()) lookForEpisodes() }
                launch { loadWatchlist() }
            }
            val answer = home.await().onSuccess { keep(HomeCache.HOME, it); showHome(it) }.onFailure {
                // Nothing from the last run is up to fall back on: the rows' place says why.
                if (arrival == null) return@launch showNote(requireContext().errorText(it))
                context?.toast(it)
            }
            showLists()
            if (arrival == null) arrive()
            fetched(answer.exceptionOrNull())
            // Trending's catalogue searches share the API dispatcher; start them after home.
            loadTrending()
        }
    }

    /**
     * Home's first appearance. Once the rows are laid out, the remote starts on the hero (or the
     * first poster, with nothing promoted). The rows and the hero's button rise in as the launch
     * intro (if any) starts to dissolve, so it all reads as one move.
     */
    private fun arrive() {
        (activity as? MainActivity)?.homeReady()
        rise()
    }

    /** The rows and the hero's button rising in, and the remote on the hero; put off while home's view is gone. */
    private fun rise() {
        riseOnView = view == null
        if (riseOnView) return
        setSelectedPosition(0, false)
        val dock = view?.findViewById<ViewGroup>(androidx.leanback.R.id.browse_container_dock)
        val root = view
        root?.post {
            // Leanback can request focus again during a later layout. Keep the rows closed
            // until Down or an explicit rail jump when home starts on a featured title.
            if (view === root && hero?.focus() != true) {
                openRows()
                mainFragment?.view?.requestFocus()
            }
        }
        dock?.animate()?.alpha(1f)?.translationY(0f)?.setStartDelay(0)?.setInterpolator(Motion.emph)?.setDuration(Motion.PAGE)?.start()
        hero?.arrive(0)
        loaded = true
        notice?.arrived = true
        hideSkeleton()
    }

    /** Where this account's home is kept, in this language; null when it is no one's (HomeCache.key). */
    private fun keptKey() = HomeCache.key(Api.loggedIn, Api.accountId, Api.language)

    /** A fresh answer home is drawn from, kept for the next launch. Written in order, off the main thread. */
    private fun keep(part: String, json: Any) {
        if (session != Api.sessionId) return
        val dir = context?.filesDir?.resolve(KEPT) ?: return
        val key = keptKey() ?: return
        Api.scope.launch(keeping) {
            if (session == Api.sessionId) HomeCache.write(dir, key, part, json.toString())
        }
    }

    /**
     * Home as the last run left it for this account and language, drawn whole: rows, hero and
     * billboard, their art from the image cache. False when there is none, or no catalogue in it.
     */
    private suspend fun drawKept(): Boolean {
        val key = keptKey() ?: return false
        val dir = requireContext().filesDir.resolve(KEPT)
        // Read and parsed off the main thread: home alone is ~300 KB of JSON. A file cut short or garbled is a miss.
        val (home, menu, watching, watchlist) = withContext(Dispatchers.IO) {
            listOf(HomeCache.HOME, HomeCache.MENU, HomeCache.WATCHING, HomeCache.WATCHLIST).map { part ->
                HomeCache.read(dir, key, part)?.let { runCatching { JSONTokener(it).nextValue() }.getOrNull() }
            }
        }
        if (session != Api.sessionId) return false
        showHome(home as? JSONObject ?: return false)
        (menu as? JSONObject)?.let(::showMenu)
        if (Api.loggedIn) {
            (watching as? JSONArray)?.let { showContinueWatching(it) }
            (watchlist as? JSONObject)?.let { showWatchlist(it) }
        }
        showLists()
        return true
    }

    private class Catalogue(val key: Int, val section: String, @StringRes val name: Int)

    /** home_stream, refused when it holds nothing to show (no promoted title, no row): kept or drawn, it would only empty home. */
    private suspend fun fetchHome() = Api.home().also { home ->
        fun populated(section: String): Boolean {
            val posts = home.optJSONObject(section)?.optJSONArray("posts") ?: return false
            return (0 until posts.length()).any { posts.optJSONObject(it) != null }
        }
        check(populated("hero_header") || CATALOGUES.any { populated(it.section) }) {
            "home_stream came back empty"
        }
    }

    private suspend fun showHome(home: JSONObject) {
        val context = requireContext()
        promoted = home.optJSONObject("hero_header")?.optJSONArray("posts").objects()
        hero?.show(promoted)
        val preferred = firstRow
        // Publish all four rows in one main-thread turn, with the first screen's captions ready.
        val catalogues = withContext(Dispatchers.Default) {
            val cards = CATALOGUES.associateWith { row ->
                home.optJSONObject(row.section)?.optJSONArray("posts").objects().map { t -> t.toCard(context) { context.openDetails(t) } }
            }
            val first = cards.entries.firstOrNull { (row, posts) -> row.key == preferred && posts.isNotEmpty() }?.value
                ?: cards.values.firstOrNull { it.isNotEmpty() }
            first?.prepareCaptions(VISIBLE_POSTERS)
            cards
        }
        for ((row, posts) in catalogues) {
            val items = if (posts.isEmpty()) posts else posts + seeAll(posts) {
                startActivity(GridActivity.archive(context, row.section, getString(row.name)))
            }
            setRow(row.key, row.name, items)
        }
    }

    /** TMDB's week as 30nama titles. No TMDB token, no answer or no match: no row. */
    private suspend fun loadTrending() {
        trendingKey = Tmdb.key
        showTrending(Trending.titles(requireContext()))
    }

    private fun showTrending(titles: List<JSONObject>) {
        val context = context ?: return
        if (titles.isEmpty()) return
        setRow(TRENDING, R.string.trending_week, titles.map { t -> t.toCard(context) { context.openDetails(t) } })
    }

    /**
     * A late row landing first must not take the selection: the hero keeps the first row under it.
     * So does the remote not yet pressed, with no hero, where rise put it on the first row's first
     * poster: Continue Watching answering after the catalogue went in above it, home opened on
     * Movies with Continue Watching out of sight, and where that row was never laid out Up didn't
     * reach it either (the dismiss and episodes checks on CI's emulator). The grid counts a row just
     * added only once it has laid it out; until then the remote's row is still 0 to it, and selecting
     * 0 did nothing, the hero's case included.
     */
    private fun keepFirstRow() {
        if (hero?.active != true && pressed) return
        val grid = rowsGrid
        if (grid == null || !grid.hasPendingAdapterUpdates()) return setSelectedPosition(0, false)
        grid.addOnLayoutCompletedListener(object : BaseGridView.OnLayoutCompletedListener {
            override fun onLayoutCompleted(state: RecyclerView.State) {
                grid.removeOnLayoutCompletedListener(this)
                if (hero?.active == true || !pressed) setSelectedPosition(0, false)
            }
        })
    }

    /** The watchlist's latest additions. Guests get no row; a failed fetch keeps what is there. */
    private suspend fun loadWatchlist() {
        if (!Api.loggedIn || session != Api.sessionId) return
        val at = Library.changes
        val list = runCatching { Api.userList("watchlist", 1, "add_list") }.getOrNull() ?: return
        if (session != Api.sessionId || at != Library.changes) return
        keep(HomeCache.WATCHLIST, list)
        showWatchlist(list)
        watchlistAt = at
    }

    /** [list] as My List, the official mobile app's row, ending in the whole list. An empty list gets no row. */
    private suspend fun showWatchlist(list: JSONObject) {
        val context = context ?: return
        val revision = Library.changes
        val cards = withContext(Dispatchers.Default) {
            list.optJSONArray("posts").objects().map { t -> t.toCard(context) { context.openDetails(t) } }
                .apply { prepareCaptions(VISIBLE_POSTERS) }
        }
        if (session != Api.sessionId || revision != Library.changes) return
        val name = getString(R.string.my_watchlist)
        setRow(WATCHLIST, R.string.my_watchlist, if (cards.isEmpty()) cards else cards + seeAll(cards) {
            startActivity(GridActivity.list(context, "watchlist", name))
        })
    }

    /** The card ending a row of [posts] that opens all of it, its art four of their posters (SeeAll.kt). */
    private fun seeAll(posts: List<Card>, onClick: () -> Unit) =
        Card(getString(R.string.see_all), icon = R.drawable.ic_more, mosaic = posts.mapNotNull { it.image }.take(4), onClick = onClick)

    private suspend fun loadMenu() {
        runCatching { Api.menu() }.onSuccess { keep(HomeCache.MENU, it); showMenu(it) }
    }

    private fun showMenu(menu: JSONObject) {
        val context = requireContext()
        fun cards(key: String) = menu.optJSONArray(key).objects().map { it.toMenuCard(context) }
        setRow(CATEGORIES, R.string.categories, cards("categories"), tiles)
        val genres = menu.optJSONArray("genres") ?: JSONArray()
        val all = cards("genres")
        setRow(GENRES, R.string.genres, if (all.isEmpty()) all else all + seeAll(all) {
            startActivity(GridActivity.genres(context, genres))
        }, tiles)
    }

    private suspend fun loadUser() {
        val response = runCatching { Api.user() }.getOrNull() ?: return
        if (session != Api.sessionId) return
        // A refused session means it expired or was revoked elsewhere; a network error does not,
        // nor does 30nama failing in words of its own (Api.sessionEnded). Home would stay half
        // signed in over a forgotten session (its My List row's «بیشتر» opened a page whose rail
        // has no Lists), so it starts over, at the sign-in.
        if (response.optBoolean("success")) Api.user = response.optJSONObject("result")
        else if (Api.sessionEnded(response)) {
            val activity = activity ?: return
            forgetSession(activity)
            MainActivity.restart(activity)
        }
    }

    /** The continue row's last answer, as the server sent it; what shows leaves out [dismissed] titles. */
    private var watching = JSONArray()
    private var watchingRender = 0

    /** A failed fetch keeps what is there, and says so (false); one from the last run is replaced as soon as this answers, as progress moves. */
    private suspend fun loadContinueWatching(): Boolean {
        val result = runCatching { Api.continueWatching() }.getOrNull() ?: return false
        if (session != Api.sessionId) return false
        val context = context ?: return false
        val posts = (result as? JSONObject)?.optJSONArray("posts") ?: result as? JSONArray ?: return false
        // Gone from the server's list too: watched again later, a title may come back.
        dismissed.retainAll(posts.objects().map { it.titleId }.toSet())
        showContinueWatching(posts)
        mirror(context)
        return true
    }

    /**
     * The notify list's series as last fetched: with the row's, what NewEpisodes looks at, and the
     * launcher's news of them (WatchNext). Null until it is in, so the launcher's news stays as it is
     * meanwhile rather than going and coming back.
     */
    private var following: List<JSONObject>? = null

    /**
     * Whether the followed series have an episode out (NewEpisodes), at launch and with every
     * refresh: the notify list fetched again and looked at with the row, which then says so, and
     * the launcher's row with it. A failed fetch looks again next time.
     */
    private suspend fun lookForEpisodes() {
        val revision = Library.changes
        val posts = notifyTitles { page ->
            if (session != Api.sessionId || revision != Library.changes) return@notifyTitles null
            runCatching { Api.userList("notify", page, "add_list", background = true) }.getOrNull()
        } ?: return
        if (session != Api.sessionId || revision != Library.changes) return
        val context = context ?: return
        following = posts
        NewEpisodes.look(context, shown() + posts)
        showContinueWatching(watching)
        mirror(context)
    }

    /**
     * The row's titles: not the [dismissed] ones, nor a film this TV left in its credits, which is
     * finished though 30nama's list keeps it with minutes to go. Played again, it is back.
     */
    // ponytail: by this TV's own point; a film finished on another device stays until 30nama's list says where credits start.
    private fun shown(): List<JSONObject> {
        val context = context
        return watching.objects().filter { it.titleId !in dismissed && !(it.isMovie && context != null && Watched.leftSeen(context, it.titleId)) }
    }

    /** The row as it shows, kept for the next launch and mirrored on the launcher's Play Next row (WatchNext). */
    private fun mirror(context: Context) {
        val sessionId = Api.sessionId
        if (session != sessionId || !Api.loggedIn) return
        val shown = shown()
        keep(HomeCache.WATCHING, JSONArray(shown))
        if (Settings.privateViewing) return
        // The launcher's words in the app's language, which the activity's configuration carries and the application's does not.
        val app = context.applicationContext.createConfigurationContext(context.resources.configuration)
        Api.accountScope.launch { WatchNext.sync(app, shown, following, sessionId) }
    }

    private suspend fun showContinueWatching(posts: JSONArray) {
        val context = context ?: return
        val render = ++watchingRender
        watching = posts
        // Here, not below: NewEpisodes and Watched are the main thread's.
        val news = posts.objects().filter { NewEpisodes.of(context, it) != null }.mapTo(HashSet()) { it.titleId }
        val shown = shown()
        val cards = withContext(Dispatchers.Default) {
            shown.map { t ->
                // data: {episode_title: "فصل 1 - قسمت 4", display_time: "00:33:00", progress, ...}. The
                // red bar already says how far in, so the line names only the episode: «فصل ۱، قسمت ۴».
                // A series with an episode out says that instead of the time left.
                val where = t.str("data", "episode_title")?.episodeLabel()
                val progress = t.str("data", "progress")?.toFloatOrNull()?.div(100)
                val caption = if (t.titleId in news) newEpisodeCaption(context) else t.shortTimeLeft(context)
                t.toCard(context, lead = where, progress = progress, left = t.timeLeft(context), caption = caption, onLongClick = { confirmDismiss(t) }) {
                    startActivity(PlayerActivity.intent(context, t.titleId, t.isFree, title = t))
                }
            }
        }
        if (render == watchingRender && session == Api.sessionId) setRow(CONTINUE, R.string.continue_watching, cards)
    }

    /** OK held on a continue card: take it off the row, or go to its page instead of Cancel (Back cancels). */
    private fun confirmDismiss(title: JSONObject) {
        val activity = requireActivity()
        activity.confirm(title.englishName, getString(R.string.continue_remove_question), getString(R.string.continue_remove), art = title.poster,
            secondary = getString(R.string.continue_info), onSecondary = { activity.openDetails(title) },
            actionIcon = R.drawable.settings_ic_clear, secondaryIcon = R.drawable.promo_info) {
            dismiss(title.titleId) { Api.dismissContinueWatching(it) }
        }
    }

    internal fun dismiss(id: Int, request: suspend (Int) -> Unit) {
        val activity = requireActivity()
        if (session != Api.sessionId || !dismissed.add(id)) return
        lifecycleScope.launch {
            try {
                showContinueWatching(watching)
                mirror(activity)
                if (session != Api.sessionId) return@launch
                request(id)
            } catch (e: Exception) {
                if (session == Api.sessionId) dismissed -= id
                if (e is CancellationException) throw e
                if (session != Api.sessionId) return@launch
                showContinueWatching(watching)
                mirror(activity)
                activity.toast(e)
            }
            if (session == Api.sessionId) loadContinueWatching()
        }
    }

    private fun showLists() {
        if (!Api.loggedIn) return setRow(LISTS, R.string.my_lists, emptyList())
        val context = requireContext()
        val names = mapOf("favorite" to R.string.list_favorite, "watchlist" to R.string.list_watchlist, "notify" to R.string.list_notify)
        val icons = mapOf("favorite" to R.drawable.ic_favorite, "watchlist" to R.drawable.ic_watchlist, "notify" to R.drawable.ic_notify)
        val cards = Library.GROUPS.map { group ->
            val name = getString(names.getValue(group))
            Card(name, icon = icons.getValue(group)) { startActivity(GridActivity.list(context, group, name)) }
        }
        setRow(LISTS, R.string.my_lists, cards, lists)
    }

    /**
     * Home's rows' place with none to show and none kept from the last run:
     * «صفحهٔ اصلی بارگیری نشد» over [why], and Retry, which takes the remote. The page is ready, so
     * the rail can take it too; the rows' dock goes meanwhile, as what is in it (the menu's rows)
     * would take the remote unseen. Home back in front while it is up asks again on its own (onStart).
     */
    private fun showNote(why: String) {
        hideSkeleton()
        (activity as? MainActivity)?.homeReady()
        val root = view as? ViewGroup ?: return run { noteOnView = why }
        root.findViewById<ViewGroup>(androidx.leanback.R.id.browse_container_dock)?.apply {
            visibility = View.GONE
            // Gone is not enough: Leanback's onStart, say, still hands the rows the remote by requestFocus.
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        val note = layoutInflater.inflate(R.layout.home_note, root, false)
        note.findViewById<TextView>(R.id.home_note_hint).text = why
        val action = note.findViewById<View>(R.id.home_note_retry)
        action.setOnClickListener { retry() }
        root.addView(note)
        note.reveal(true)
        action.takeFocus() // in touch mode too, the first press lands on it
    }

    /**
     * The note goes, then the rows' dock comes back, unseen and closed to the remote until the rows
     * rise: the remote rests nowhere while home asks again as at launch, not on a row it can't see.
     */
    private fun retry() {
        val root = view as? ViewGroup ?: return
        root.findViewById<View>(R.id.home_note)?.let(root::removeView)
        root.findViewById<View>(androidx.leanback.R.id.browse_container_dock)?.visibility = View.VISIBLE
        load()
    }

    /**
     * Rows live at fixed slots ([key]) so a late answer lands in its place and empty ones vanish.
     * A row already there takes its new cards in place, rebinding only what changed (see
     * [SAME_CARD]): the focused card keeps the remote, a moved one takes it along, and the row
     * stays where it was scrolled.
     */
    private fun setRow(key: Int, @StringRes name: Int, cards: List<Card>, presenter: PresenterSelector = titles) {
        val old = rowsByKey[key]
        if (cards.isEmpty()) {
            if (old != null) rows.remove(old)
            rowsByKey.remove(key)
            focusedRow = -1 // see below
            return
        }
        if (old != null) return (old.adapter as ArrayObjectAdapter).setItems(cards, SAME_CARD)
        val items = ArrayObjectAdapter(presenter).apply { setItems(cards, null) }
        val row = ListRow(HeaderItem(key.toLong(), getString(name)), items)
        val index = rowsByKey.keys.count { rank(it) < rank(key) }
        rows.add(index, row)
        rowsByKey[key] = row
        // A row landing above the focused one moves the grid's selection without a word, and
        // fadePast, taking the next row for the one it had, left it at alpha 0 under the remote.
        focusedRow = -1
        if (index == 0 && loaded) keepFirstRow()
    }

    private fun rank(key: Int) = if (key == firstRow) TOP else key

    companion object {
        /** How old home's rows may get before they are fetched again: the official app's half hour. */
        private const val STALE = 30 * 60_000L
        /** How long the remote rests on a card before its neighbours' covers are fetched: Billboard's own wait for its art. */
        private const val REST = 350L
        /** How often home from the last run asks for a server again while none answers, and how soon a failed fetch is tried again: Api's own wait between host searches. */
        private const val RETRY = 30_000L
        /** Said once, in the "home" preferences: OK held on a Continue Watching poster takes it off the row ([hint]). */
        private const val HELD_OK = "held_ok_said"
        /** Home's answers for the next launch: a folder in filesDir (HomeCache), written one at a time so the last fetched lands last. */
        internal const val KEPT = "home"
        private val keeping = Dispatchers.IO.limitedParallelism(1)

        /** Cards are rebuilt on every load; one showing the same title the same way is the same card. */
        private val SAME_CARD = object : DiffCallback<Card>() {
            override fun areItemsTheSame(old: Card, new: Card) = old.title == new.title && old.image == new.image && old.icon == new.icon
            @SuppressLint("DiffUtilEquals") // Kotlin lists compare the mosaic URLs by value and order.
            override fun areContentsTheSame(old: Card, new: Card) =
                old.progress == new.progress && old.free == new.free && old.backdrop == new.backdrop &&
                    old.mosaic == new.mosaic && old.sameTextAs(new)
        }

        /**
         * Titles taken off Continue Watching on this TV that the server may still send for a while;
         * each is forgotten once its list stops sending it. Main thread only.
         */
        private val dismissed = HashSet<Int>()

        fun clearDismissed(context: Context) {
            dismissed.clear()
            SavedFilters.clear(context)
        }

        const val TOP = -1
        const val CONTINUE = 0
        const val WATCHLIST = 1
        const val TRENDING = 2
        const val SUGGESTED = 3
        const val MOVIES = 4
        const val SERIES = 5
        const val ANIME = 6
        const val LISTS = 7
        const val CATEGORIES = 8
        const val GENRES = 9
        private const val VISIBLE_POSTERS = 7
        private val CATALOGUES = listOf(
            Catalogue(SUGGESTED, "suggested", R.string.suggested),
            Catalogue(MOVIES, "movies", R.string.movies),
            Catalogue(SERIES, "series", R.string.series),
            Catalogue(ANIME, "anime", R.string.anime),
        )
    }
}

/** The session is over (signed out here, or refused by the server): forget it and what came with it. */
fun forgetSession(context: android.content.Context) {
    Api.token = null
    HomeFragment.clearDismissed(context)
    Api.scope.launch { WatchNext.clear(context.applicationContext) }
    // The home kept for the next launch (HomeFragment.KEPT), the watched episodes, the followed
    // series' news and each title's speed and subtitle timing are this account's: they go with it.
    context.applicationContext.filesDir.resolve("home").deleteRecursively()
    Recents.clear(context.applicationContext)
    Watched.clear(context.applicationContext)
    NewEpisodes.clear(context.applicationContext)
    val player = context.getSharedPreferences("player", android.content.Context.MODE_PRIVATE)
    player.edit().apply { player.all.keys.filter { it.startsWith("speed.") || it.startsWith("timing.") }.forEach(::remove) }.apply()
}
