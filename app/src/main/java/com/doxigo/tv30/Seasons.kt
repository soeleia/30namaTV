package com.doxigo.tv30

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.view.FocusFinder
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.DiffCallback
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.Presenter
import androidx.leanback.widget.RowHeaderPresenter
import androidx.leanback.widget.RowPresenter

// ---- Seasons: a series' episodes on its title page, any season a few presses away. ----

/** A season, or fifty of a long one's episodes: its name («فصل ۱، قسمت ۱ تا ۵۰») and tiles. */
internal typealias Shelf = Pair<String, List<EpisodeItem>>

/**
 * A series' episodes as one row, whatever its seasons: the tiles of the one shown, under chips for
 * them all in the row title's place («فصل‌ها ۱۰ ۹ ۸ …», the newest first), so the tenth is no
 * further than the first and the cast waits one press below them. A chip shows its season as the
 * remote lands on it; Down goes into its tiles and Up comes back to it. Where a season runs past
 * fifty episodes, its stretches of fifty are chips too, on a line of their own. One season that
 * fits keeps the plain title, «فصل ۱».
 */
internal class SeasonsRow(private val context: Context, id: Long, private val tiles: ArrayObjectAdapter) : ListRow(HeaderItem(id, ""), tiles) {
    private var shelves = emptyList<Shelf>()
    private var shown = 0
    /** Where the remote was last among each season's tiles, by its file: a look at another season doesn't lose it. */
    private val places = HashMap<Int, String?>()
    /** The row's views while it is on screen. */
    private var holder: ListRowPresenter.ViewHolder? = null
    private val grid get() = holder?.gridView
    private val head get() = holder?.headerViewHolder?.view as? SeasonHead
    /** The tile to come back to when the row is bound again. */
    private var tile = 0
    /** The chip a held key is passing over (Motion.fast): its season shows once the remote rests ([settle]). */
    private var passing: Int? = null

    /** The seasons in order, each by the shelf it starts at. */
    private val seasons get() = shelves.indices.filter { it == 0 || season(it) != season(it - 1) }
    private fun season(shelf: Int) = shelves[shelf].second.first().file.obj("info")?.optInt("season") ?: 0
    private fun fileId(item: EpisodeItem?) = item?.file?.str("info", "file_id")

    /** How many lines of chips stand over the tiles: none for a season alone, two where one of several is long. */
    val lines get() = seasons.size.let { count -> if (count > 1) if (shelves.size > count) 2 else 1 else if (shelves.size > 1) 1 else 0 }

    /**
     * The seasons as they now are. [stay] keeps the remote's episode where it is, the tiles catching
     * up around it by [diff]; else the row turns to [landing], the episode Play leads to, or with
     * nothing begun to the newest season.
     */
    fun update(shelves: List<Shelf>, landing: Pair<Int, Int>?, stay: Boolean, diff: DiffCallback<EpisodeItem>) {
        val before = this.shelves.getOrNull(shown)
        val here = if (stay) before?.second?.getOrNull(selected).let(::fileId)?.let { id -> locate(shelves, id) } else null
        this.shelves = shelves
        headerItem = HeaderItem(headerItem.id, context.getString(if (seasons.size > 1) R.string.seasons_title else R.string.season_n, season(0)))
        passing = null
        landing?.let(::keep)
        val at = here ?: landing ?: (0 to 0)
        keep(at)
        show(at.first, at.second, diff.takeIf { shelves[at.first].first == before?.first })
        head?.bind(this)
    }

    private fun keep(at: Pair<Int, Int>) {
        places[season(at.first)] = fileId(shelves[at.first].second.getOrNull(at.second))
    }

    /** Turns to the shelf and tile [at]: the episode Play leads to, or one jumped to. */
    fun turnTo(at: Pair<Int, Int>) {
        keep(at)
        show(at.first, at.second)
        head?.mark(this)
    }

    /** The first shelf of [season]. */
    fun start(season: Int) = shelves.indices.firstOrNull { season(it) == season }

    private fun show(shelf: Int, tile: Int, diff: DiffCallback<EpisodeItem>? = null) {
        shown = shelf
        this.tile = tile
        tiles.setItems(shelves[shelf].second, diff)
        grid?.selectedPosition = tile
        grid?.contentDescription = shelves[shelf].first
    }

    private val selected get() = grid?.selectedPosition ?: tile

    private fun locate(shelves: List<Shelf>, id: String): Pair<Int, Int>? {
        shelves.forEachIndexed { at, (_, cards) ->
            val tile = cards.indexOfFirst { fileId(it) == id }
            if (tile >= 0) return at to tile
        }
        return null
    }

    /** A chip took the remote: its shelf shows, on the tile left there, sliding in from the side the remote is heading for. */
    fun pick(shelf: Int) {
        if (Motion.fast) passing = shelf else turn(shelf)
    }

    private fun turn(shelf: Int) {
        passing = null
        if (shelf == shown) return
        val older = shelf > shown
        show(shelf, places[season(shelf)]?.let { locate(shelves, it) }?.takeIf { it.first == shelf }?.second ?: 0)
        head?.mark(this)
        val grid = grid ?: return
        val ahead = if (older == (grid.layoutDirection == View.LAYOUT_DIRECTION_LTR)) 1 else -1
        grid.animate().cancel()
        grid.alpha = 0f
        grid.translationX = Motion.travel(24 * grid.resources.displayMetrics.density * ahead)
        grid.animate().alpha(1f).translationX(0f).setStartDelay(0).setInterpolator(Motion.easeOut).setDuration(Motion.ENTER).start()
    }

    /** The remote stopped racing along the chips, or is about to leave them: the one it is on shows. */
    fun settle() {
        passing?.let(::turn)
    }

    /** Up from the tiles, to the chip they belong to, then a line at a time; false at the top, where Play is next. */
    fun up(): Boolean {
        val head = head ?: return false
        if (grid?.hasFocus() == true) keep(shown to selected) else settle()
        return head.up()
    }

    /** Into the tiles: the grid takes the remote itself while they are still to be laid out, and hands it on. */
    fun into(): View? {
        settle()
        return grid
    }

    /** The first line's chips, each with the shelf it shows: the seasons, or a lone season's stretches. */
    fun first(): List<Chip> =
        if (seasons.size > 1) seasons.map { at ->
            // A long season opens on the stretch its place is in; the shown one stays as it is.
            Chip("${season(at)}".localDigits(), context.getString(R.string.season_n, season(at))) {
                if (season(at) == season(shown)) shown else places[season(at)]?.let { locate(shelves, it)?.first } ?: at
            }
        } else if (shelves.size > 1) shelves.indices.map(::stretch) else emptyList()

    /** The second's: the shown season's stretches, one for a short season, so the tiles stay put from season to season. */
    fun second(): List<Chip> =
        if (lines < 2) emptyList() else shelves.indices.filter { season(it) == season(shown) }.map(::stretch)

    private fun stretch(shelf: Int): Chip {
        val cards = shelves[shelf].second
        val first = "${cards.first().file.episodeNumber}".localDigits()
        val last = "${cards.last().file.episodeNumber}".localDigits()
        return Chip("$first–$last", context.getString(R.string.episode_range, first, last)) { shelf }
    }

    /** Which chip of each line is the shown one. */
    fun current(line: Int): Int {
        val start = seasons.indexOfLast { it <= shown }
        return if (line == 0 && seasons.size > 1) start else shown - seasons[start]
    }

    fun attach(holder: ListRowPresenter.ViewHolder) {
        this.holder = holder
        holder.gridView.selectedPosition = tile
        head?.bind(this)
    }

    fun detach() {
        tile = selected
        grid?.run { animate().cancel(); alpha = 1f; translationX = 0f } // a slide cut short stays with this row
        holder = null
    }

    class Chip(val label: String, val says: String, val shelf: () -> Int)
}

/** The title page's rows: [CardRowPresenter]'s, the episodes' with their chips where the others have a title. */
internal class SeasonRowPresenter : CardRowPresenter() {
    init {
        headerPresenter = object : RowTitle() {
            override fun onCreateViewHolder(parent: ViewGroup): Presenter.ViewHolder =
                RowHeaderPresenter.ViewHolder(SeasonHead(parent.context, super.onCreateViewHolder(parent).view))

            override fun onBindViewHolder(viewHolder: Presenter.ViewHolder, item: Any?) {
                super.onBindViewHolder(viewHolder, item)
                (viewHolder.view as SeasonHead).bind(null) // the episodes' own come with SeasonsRow.attach
            }

            override fun onSelectLevelChanged(holder: RowHeaderPresenter.ViewHolder) {
                super.onSelectLevelChanged(holder)
                (holder.view as? SeasonHead)?.inkLikeTitle()
            }
        }
    }

    override fun onBindRowViewHolder(holder: RowPresenter.ViewHolder, item: Any) {
        super.onBindRowViewHolder(holder, item)
        (item as? SeasonsRow)?.attach(holder as ViewHolder)
    }

    override fun onUnbindRowViewHolder(holder: RowPresenter.ViewHolder) {
        (holder.row as? SeasonsRow)?.detach()
        super.onUnbindRowViewHolder(holder)
    }
}

/**
 * A row's title and, over the episodes, the chips after it: one track a line, as a person's page
 * sets its sort (person_header.xml), the shown season on its glass and the remote's on white. More
 * than fit scroll with the remote, fading over 48dp at an edge with more past it. The remote comes
 * in only by [up]: a row arriving, or Up from the cast, goes to the tiles.
 */
@SuppressLint("ViewConstructor")
private class SeasonHead(context: Context, private val title: View) : LinearLayout(context) {
    private val dp = resources.displayMetrics.density
    private val name = title.findViewById<TextView>(androidx.leanback.R.id.row_header)
    private val range = TextView(context).apply {
        appearance(androidx.leanback.R.style.TextAppearance_Leanback_Row_Header)
        text = context.getString(R.string.episodes)
        maxLines = 1
        widenSpaces()
    }
    private val lines = listOf(Line(title), Line(range))
    private var row: SeasonsRow? = null

    init {
        orientation = VERTICAL
        layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lines.forEachIndexed { i, line -> addView(line, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (i > 0) topMargin = px(8) }) }
    }

    /** One line: its title, then its chips. */
    private inner class Line(title: View) : LinearLayout(context) {
        val chips = LinearLayout(context).apply {
            setBackgroundResource(R.drawable.person_sort_track)
            val side = resources.getDimensionPixelSize(R.dimen.button_inset)
            setPadding(side, 0, side, 0)
        }
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(px(48))
            addView(chips)
        }
        private var labels = emptyList<String>()
        private var picks = emptyList<SeasonsRow.Chip>()

        init {
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(scroll, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = px(16) })
        }

        fun fill(of: List<SeasonsRow.Chip>) {
            scroll.visibility = if (of.isEmpty()) GONE else VISIBLE
            picks = of
            if (of.map { it.label } == labels) return
            labels = of.map { it.label }
            // The remote may be on one of them (a season out while the page is open): the row keeps it, on the shown one's.
            val held = chips.hasFocus()
            if (held) row?.into()?.requestFocus()
            chips.removeAllViews()
            of.forEachIndexed { i, chip ->
                chips.addView(TextView(context).apply {
                    appearance(R.style.TextAppearance_App_Nav)
                    text = chip.label
                    contentDescription = chip.says
                    gravity = Gravity.CENTER
                    minWidth = resources.getDimensionPixelSize(R.dimen.button_height)
                    setBackgroundResource(R.drawable.person_pill)
                    setPadding(px(12), 0, px(12), 0) // after the pill, whose inset would replace it
                    setTextColor(ContextCompat.getColorStateList(context, R.color.person_pill_ink))
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setOnFocusChangeListener { _, has -> if (has) row?.pick(picks[i].shelf()) }
                    setOnClickListener { row?.into()?.requestFocus() } // OK on a season goes into it, as Down does
                }, LayoutParams(WRAP_CONTENT, resources.getDimensionPixelSize(R.dimen.button_target)))
            }
        }

        fun mark(current: Int) {
            for (i in 0 until chips.childCount) chips.getChildAt(i).isSelected = i == current
            // In view, though it may be the thirtieth; the remote brings its own.
            if (!chips.hasFocus()) chips.getChildAt(current)?.let { chip ->
                scroll.post { chip.requestRectangleOnScreen(Rect(0, 0, chip.width, chip.height), true) }
            }
        }
    }

    fun bind(row: SeasonsRow?) {
        this.row = row
        val count = row?.lines ?: 0
        lines[1].visibility = if (count > 1) VISIBLE else GONE
        lines[0].fill(row?.first().orEmpty())
        row?.let { name.text = it.headerItem.name }
        // Two lines of chips start at one edge, past the longer title.
        val wide = if (count > 1) listOf(name, range).maxOf { it.paint.measureText("${it.text}") + it.paddingStart + it.paddingEnd }.toInt() + px(2) else 0
        title.minimumWidth = wide
        range.minWidth = wide
        row?.let(::mark)
    }

    fun mark(row: SeasonsRow) {
        lines[1].fill(row.second())
        for (i in 0 until row.lines) lines[i].mark(row.current(i))
    }

    /** The second line's title in the first's ink, as the row takes the remote and gives it up. */
    fun inkLikeTitle() = range.setTextColor(name.currentTextColor)

    fun up(): Boolean {
        val row = row ?: return false
        val from = lines.indexOfFirst { it.hasFocus() }.let { if (it < 0) row.lines else it }
        return from > 0 && lines[from - 1].chips.getChildAt(row.current(from - 1)).requestFocus()
    }

    /** Between the chips the remote keeps to their line, and Down goes to the next one's shown chip, then the tiles. */
    override fun focusSearch(focused: View, direction: Int): View? {
        val row = row ?: return super.focusSearch(focused, direction)
        val at = lines.indexOfFirst { it.hasFocus() }.takeIf { it >= 0 } ?: return super.focusSearch(focused, direction)
        return when (direction) {
            FOCUS_LEFT, FOCUS_RIGHT -> FocusFinder.getInstance().findNextFocus(lines[at].chips, focused, direction) ?: focused
            FOCUS_DOWN -> {
                row.settle()
                if (at + 1 < row.lines) lines[at + 1].chips.getChildAt(row.current(at + 1)) else row.into()
            }
            else -> super.focusSearch(focused, direction)
        }
    }

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) = Unit
    override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: Rect?) = false

    private fun px(value: Int) = (value * dp).toInt()
}
