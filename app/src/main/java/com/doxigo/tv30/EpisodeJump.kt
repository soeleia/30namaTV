package com.doxigo.tv30

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

internal fun episodePosition(files: List<JSONObject>, number: Int): Pair<Int, Int>? {
    val index = files.indexOfFirst { it.episodeNumber == number }
    if (index < 0) return null
    val chunks = ranges(files.size)
    if (chunks.isEmpty()) return 0 to index
    val row = chunks.indexOfFirst { index in it }
    return row to index - chunks[row].first
}

internal fun Activity.jumpToEpisode(season: Int, files: List<JSONObject>, select: (Pair<Int, Int>) -> Unit) {
    val density = resources.displayMetrics.density
    fun px(dp: Int) = (dp * density).toInt()
    val card = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(24), px(24), px(24), px(24))
        background = GradientDrawable().apply {
            cornerRadius = px(20).toFloat()
            setColor(getColor(R.color.surface))
        }
    }
    val sheet = Sheet(this, card, FrameLayout.LayoutParams(px(384), WRAP_CONTENT, Gravity.CENTER), 0xF2141414.toInt(), dy = px(16).toFloat())
    val title = dotted(getString(R.string.episode_jump), getString(R.string.season_n, season))
    card.addView(TextView(this).apply {
        appearance(R.style.TextAppearance_App_DialogTitle)
        text = title
        gravity = Gravity.CENTER
        widenSpaces()
    }, MATCH_PARENT, WRAP_CONTENT)
    val readout = TextView(this).apply {
        appearance(R.style.TextAppearance_App_Body)
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        widenSpaces()
    }
    card.addView(readout, MATCH_PARENT, px(56))
    val delete = -1
    val go = -2
    var digits = ""
    fun enter(key: Int) {
        when (key) {
            delete -> digits = digits.dropLast(1)
            go -> {
                val target = digits.toIntOrNull()?.let { episodePosition(files, it) }
                if (target != null) sheet.close { select(target) } else {
                    digits = ""
                    readout.text = getString(R.string.episode_jump_missing)
                }
                return
            }
            else -> if (digits.length < 6) digits += key
        }
        readout.text = if (digits.isEmpty()) "" else getString(R.string.episode_numbered, digits.localDigits())
    }
    val remote = View.OnKeyListener { _, code, event ->
        val key = when (code) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
            KeyEvent.KEYCODE_DEL -> delete
            else -> return@OnKeyListener false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) enter(key)
        true
    }
    lateinit var first: Button
    for (keys in ((1..9).toList() + listOf(delete, 0, go)).chunked(3)) {
        val row = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            clipChildren = false
        }
        for (key in keys) {
            val button = Button(this, null, 0, R.style.Widget_App_Button).apply {
                text = when (key) {
                    delete -> getString(R.string.episode_jump_delete)
                    go -> getString(R.string.episode_jump_go)
                    else -> key.toString().localDigits()
                }
                setPadding(px(4), paddingTop, px(4), paddingBottom)
                widenSpaces()
                setOnKeyListener(remote)
                setOnClickListener { enter(key) }
            }
            if (key == 1) first = button
            row.addView(button, LinearLayout.LayoutParams(0, px(48), 1f).apply { setMargins(px(4), px(4), px(4), px(4)) })
        }
        card.addView(row, MATCH_PARENT, WRAP_CONTENT)
    }
    sheet.open(first, title)
}
