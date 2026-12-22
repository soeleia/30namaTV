package com.doxigo.tv30

import android.content.Context
import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming

/** A single rounded subtitle box around centered lines, with an outline when the box is off. */
@SuppressLint("AppCompatCustomView") // The Leanback theme uses native TextView attributes.
internal class CueView(context: Context) : TextView(context) {
    var boxColor = Color.TRANSPARENT
        set(value) {
            field = value
            invalidate()
        }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    init {
        gravity = Gravity.CENTER_HORIZONTAL
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        setLineSpacing(0f, 0.9f)
        balanceLines()
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        typeface = ResourcesCompat.getFont(context, R.font.vazirmatn_medium)
        widenSpaces()
    }

    override fun onDraw(canvas: Canvas) {
        val layout = layout
        val em = textSize
        canvas.save()
        canvas.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
        if (Color.alpha(boxColor) > 0) {
            box.set(layout.width.toFloat(), TRIM * em, 0f, layout.height.toFloat())
            for (i in 0 until layout.lineCount) {
                box.left = minOf(box.left, layout.getLineLeft(i))
                box.right = maxOf(box.right, layout.getLineRight(i))
            }
            box.inset(-PAD * em, 0f)
            boxPaint.color = boxColor
            canvas.drawRoundRect(box, RADIUS * em, RADIUS * em, boxPaint)
        } else {
            val paint = paint
            paint.style = Paint.Style.STROKE
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeWidth = 0.12f * em
            paint.color = Color.BLACK
            paint.setShadowLayer(0.1f * em, 0f, 0.03f * em, Color.BLACK)
            layout.draw(canvas)
            paint.clearShadowLayer()
            paint.style = Paint.Style.FILL
        }
        canvas.restore()
        super.onDraw(canvas)
    }

    companion object {
        const val PAD = 0.35f
        const val RADIUS = 0.12f
        const val TRIM = 0.06f
    }
}

/** Sorted cue starts for seeks, and the next start or end for a playing subtitle. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class CueTimeline(groups: List<CuesWithTiming>) {
    private val cues = groups.sortedWith(compareBy({ it.startTimeUs }, { -it.durationUs }))
    private val starts = LongArray(cues.size) { cues[it].startTimeUs }
    private val ends = LongArray(cues.size) { cues[it].endTimeUs }.apply { sort() }
    private val latestEnd = LongArray(cues.size).apply {
        for (i in indices) this[i] = maxOf(cues[i].endTimeUs, if (i == 0) Long.MIN_VALUE else this[i - 1])
    }

    fun at(time: Long): List<Cue> {
        val end = after(starts, time)
        val first = after(latestEnd, time)
        return buildList {
            for (i in first until end) if (cues[i].endTimeUs > time) addAll(cues[i].cues)
        }
    }

    fun next(time: Long): Long? = listOfNotNull(
        starts.getOrNull(after(starts, time)), ends.getOrNull(after(ends, time)),
    ).minOrNull()

    private fun after(times: LongArray, time: Long): Int {
        var low = 0
        var high = times.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (times[mid] <= time) low = mid + 1 else high = mid
        }
        return low
    }
}

/**
 * [lower], a second subtitle's cues, each lasting as long as the lines of [upper] it translates.
 * Two files time one line a few hundred ms apart, so the lower would come and go under an upper one
 * still being read, which moved up and down for it: 81% of Dune: Part Two's Persian lines over an
 * English file, 1% after this. A cue takes the edges of those it shares at least half its time (or
 * theirs) with, never cuts itself short and never runs into its neighbours. [shift] is how far
 * [lower]'s clock runs behind [upper]'s, in us.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal fun paired(lower: List<CuesWithTiming>, upper: List<CuesWithTiming>, shift: Long = 0): List<CuesWithTiming> {
    val above = upper.sortedBy { it.startTimeUs }
    val below = lower.sortedBy { it.startTimeUs }
    var first = 0
    var free = Long.MIN_VALUE // where the last cue left off
    return below.mapIndexed { i, cue ->
        var start = cue.startTimeUs
        var end = cue.endTimeUs
        while (first < above.size && above[first].endTimeUs - shift <= cue.startTimeUs) first++
        for (j in first until above.size) {
            val from = above[j].startTimeUs - shift
            val to = above[j].endTimeUs - shift
            if (from >= cue.endTimeUs) break
            val shared = minOf(to, cue.endTimeUs) - maxOf(from, cue.startTimeUs)
            if (shared <= 0 || 2 * shared < minOf(to - from, cue.endTimeUs - cue.startTimeUs)) continue
            start = minOf(start, maxOf(from, free))
            end = maxOf(end, minOf(to, below.getOrNull(i + 1)?.startTimeUs ?: to))
        }
        free = end
        CuesWithTiming(cue.cues, start, end - start)
    }
}

/** The languages of the second subtitle's list ([Settings.subtitleSecond]) that are written right to left. */
private val RTL_LANGUAGES = setOf("fa", "ar")

/**
 * Two subtitles as one text, so they share the view's box and move as one: [upper] over [lower],
 * [gap] of a text line between them; an empty one leaves no line, and no gap.
 */
internal fun stackSubtitles(upper: String, upperLanguage: String?, lower: String, lowerLanguage: String?, gap: Float): CharSequence {
    val lines = listOf(isolated(upper, upperLanguage), isolated(lower, lowerLanguage)).filter { it.isNotEmpty() }
    if (lines.size < 2 || gap <= 0f) return lines.joinToString("\n")
    return SpannableStringBuilder(lines[0]).append("\n \n").append(lines[1])
        .apply { setSpan(RelativeSizeSpan(gap), lines[0].length + 1, lines[0].length + 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}

/** Each of [text]'s lines held in [language]'s direction, whatever the view's is. */
private fun isolated(text: String, language: String?): String {
    if (text.isBlank()) return ""
    val open = if (language in RTL_LANGUAGES) '\u2067' else '\u2066'
    return text.split('\n').joinToString("\n") { "$open$it\u2069" }
}
