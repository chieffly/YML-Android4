package com.korenskoy.yandexmusic.legacy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import com.korenskoy.yandexmusic.R

internal object HiFi {
    val Ground = Color.rgb(12, 14, 19)
    val Surface = Color.rgb(25, 30, 40)
    val Raised = Color.rgb(38, 48, 65)
    val Selected = Color.rgb(43, 61, 87)
    val Line = Color.rgb(49, 57, 72)
    val Primary = Color.rgb(247, 249, 253)
    val Secondary = Color.rgb(170, 182, 202)
    val Accent = Color.rgb(92, 161, 255)
    val AccentFill = Color.rgb(45, 122, 232)

    fun backdrop(wide: Boolean, mirror: Boolean): Drawable {
        val orientation = when {
            !wide -> GradientDrawable.Orientation.TOP_BOTTOM
            mirror -> GradientDrawable.Orientation.TL_BR
            else -> GradientDrawable.Orientation.TR_BL
        }
        return GradientDrawable(orientation, intArrayOf(Color.rgb(31, 51, 91), Color.rgb(18, 27, 45), Ground))
    }

    fun shape(color: Int, radius: Float, stroke: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (stroke != Color.TRANSPARENT) setStroke(1, stroke)
    }

    fun control(color: Int, radius: Float) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), shape(Raised, radius))
        addState(intArrayOf(android.R.attr.state_focused), shape(Selected, radius, Accent))
        addState(intArrayOf(), shape(color, radius))
    }
}

internal enum class HiFiGlyph(val resource: Int) {
    WAVE(R.drawable.hifi_wave), SEARCH(R.drawable.hifi_search), LIBRARY(R.drawable.hifi_library),
    CAR(R.drawable.hifi_car), PLAY(R.drawable.hifi_play), PAUSE(R.drawable.hifi_pause),
    NEXT(R.drawable.hifi_next), PREVIOUS(R.drawable.hifi_previous), BACK(R.drawable.hifi_back),
    DOWN(R.drawable.hifi_down), FORWARD(R.drawable.hifi_forward), MORE(R.drawable.hifi_more),
    QUEUE(R.drawable.hifi_queue), SETTINGS(R.drawable.hifi_settings), TUNE(R.drawable.hifi_tune),
    HEART(R.drawable.hifi_heart), DISLIKE(R.drawable.hifi_dislike), DOWNLOAD(R.drawable.hifi_download),
    MIC(R.drawable.hifi_mic), NOTE(R.drawable.hifi_note), PERSON(R.drawable.hifi_person),
    TIMER(R.drawable.hifi_timer), SHUFFLE(R.drawable.hifi_shuffle), LYRICS(R.drawable.hifi_lyrics)
}

@Suppress("DEPRECATION")
internal fun Context.hifiIcon(glyph: HiFiGlyph, color: Int = HiFi.Primary): Drawable =
    resources.getDrawable(glyph.resource).mutate().apply { setColorFilter(color, PorterDuff.Mode.SRC_IN) }

internal class HiFiArtwork(context: Context, radius: Float, glyph: HiFiGlyph = HiFiGlyph.NOTE) : FrameLayout(context) {
    private val picture = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val placeholder = ImageView(context).apply { setImageDrawable(context.hifiIcon(glyph, HiFi.Secondary)) }

    init {
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(HiFi.Selected, HiFi.Surface)).apply {
            cornerRadius = radius
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) clipToOutline = true
        addView(picture, LayoutParams(-1, -1))
        addView(placeholder, centered(1))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = minOf(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        resizeSquare(placeholder, (size * .28f).toInt())
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun setBitmap(bitmap: Bitmap?) {
        picture.setImageBitmap(bitmap)
        placeholder.visibility = if (bitmap == null) VISIBLE else GONE
    }

    private fun centered(size: Int) = LayoutParams(size, size, Gravity.CENTER)
}

internal class HiFiDial(context: Context, private val ring: Boolean) : FrameLayout(context) {
    private val ticks = ImageView(context).apply { setImageResource(R.drawable.hifi_dial_ticks) }
    private val progressLine = ImageView(context).apply { setImageResource(R.drawable.hifi_dial_progress) }
    private val cue = ImageView(context).apply { setImageDrawable(context.hifiIcon(HiFiGlyph.PLAY)) }
    private val center = FrameLayout(context)
    private var playing = false
    private var loading = false

    init {
        isFocusable = true
        if (ring) {
            addView(ticks, LayoutParams(-1, -1))
            addView(progressLine, LayoutParams(-1, -1))
        }
        center.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), metal(HiFi.Accent))
            addState(intArrayOf(android.R.attr.state_focused), metal(HiFi.Accent))
            addState(intArrayOf(), metal(HiFi.Secondary))
        }
        center.isDuplicateParentStateEnabled = true
        addView(center, centered(1))
        center.addView(cue, centered(1))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = minOf(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        resizeSquare(center, (size * if (ring) .62f else .93f).toInt())
        resizeSquare(cue, (size * if (ring) .19f else .41f).toInt())
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun update(playing: Boolean, loading: Boolean, progress: Float) {
        if (ring) progressLine.setImageLevel((progress.coerceIn(0f, 1f) * 10_000).toInt())
        if (this.playing == playing && this.loading == loading) return
        this.playing = playing
        this.loading = loading
        cue.setImageDrawable(context.hifiIcon(
            if (loading) HiFiGlyph.MORE else if (playing) HiFiGlyph.PAUSE else HiFiGlyph.PLAY,
            if (loading) HiFi.Accent else HiFi.Primary
        ))
        contentDescription = if (loading) "Загрузка" else if (playing) "Пауза" else "Воспроизвести"
    }

    private fun centered(size: Int) = LayoutParams(size, size, Gravity.CENTER)

    private fun metal(stroke: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        intArrayOf(HiFi.Raised, HiFi.Surface, HiFi.Ground)).apply {
        shape = GradientDrawable.OVAL
        setStroke(1, stroke)
    }
}

private fun resizeSquare(child: View, size: Int) {
    val edge = size.coerceAtLeast(1)
    child.layoutParams.width = edge
    child.layoutParams.height = edge
}
