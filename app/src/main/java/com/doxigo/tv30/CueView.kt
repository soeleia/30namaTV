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

private val RTL_LANGUAGES = setOf("fa")

/** [text] with an empty line [gap] of a text line tall after its first [lines] lines. */
internal fun spaced(text: String, lines: Int, gap: Float): CharSequence {
    var cut = -1
    repeat(lines) { cut = text.indexOf('\n', cut + 1).takeIf { it >= 0 } ?: return text }
    if (gap <= 0f || cut < 0) return text
    return SpannableStringBuilder(text).apply {
        insert(cut + 1, " \n")
        setSpan(RelativeSizeSpan(gap), cut + 1, cut + 3, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

/**
 * Two subtitles as one text: Persian on top, else [first] over [second]; an empty one leaves no line.
 * Each line is isolated in its own language's direction, whatever the view's is.
 */
internal fun stackSubtitles(first: String, firstLanguage: String?, second: String, secondLanguage: String?): String {
    fun isolated(text: String, language: String?): String {
        if (text.isBlank()) return ""
        val open = if (language in RTL_LANGUAGES) '\u2067' else '\u2066'
        return text.split('\n').joinToString("\n") { "$open$it\u2069" }
    }
    val lines = listOf(isolated(first, firstLanguage), isolated(second, secondLanguage))
    val ordered = if (secondLanguage == "fa" && firstLanguage != "fa") lines.reversed() else lines
    return ordered.filter { it.isNotEmpty() }.joinToString("\n")
}
