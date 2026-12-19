package com.korenskoy.yandexmusic.legacy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.korenskoy.yandexmusic.R

internal object HiFi {
    val Ground = Color.rgb(12, 14, 19)
    val Surface = Color.rgb(25, 30, 40)
    val Raised = Color.rgb(38, 48, 65)
    val Selected = Color.rgb(43, 61, 87)
    val Line = Color.rgb(49, 57, 72)
    val BufferedLine = Color.rgb(82, 91, 106)
    val Primary = Color.rgb(247, 249, 253)
    val Secondary = Color.rgb(170, 182, 202)
    val Accent = Color.rgb(92, 161, 255)
    val AccentFill = Color.rgb(45, 122, 232)

    fun backdrop(): Drawable = GradientDrawable(GradientDrawable.Orientation.TR_BL,
        intArrayOf(Color.rgb(31, 51, 91), Color.rgb(18, 27, 45), Ground))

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
    WAVE(R.drawable.hifi_wave), SEARCH(R.drawable.hifi_search), PLAY(R.drawable.hifi_play), PAUSE(R.drawable.hifi_pause),
    NEXT(R.drawable.hifi_next), PREVIOUS(R.drawable.hifi_previous), BACK(R.drawable.hifi_back),
    FORWARD(R.drawable.hifi_forward), MORE(R.drawable.hifi_more),
    ADD(R.drawable.hifi_add), REFRESH(R.drawable.hifi_refresh),
    QUEUE(R.drawable.hifi_queue), SETTINGS(R.drawable.hifi_settings), TUNE(R.drawable.hifi_tune),
    HEART(R.drawable.hifi_heart), HEART_FILLED(R.drawable.hifi_heart_filled),
    DISLIKE(R.drawable.hifi_dislike), DOWNLOAD(R.drawable.hifi_download),
    MIC(R.drawable.hifi_mic), NOTE(R.drawable.hifi_note), PERSON(R.drawable.hifi_person),
    SHUFFLE(R.drawable.hifi_shuffle), LYRICS(R.drawable.hifi_lyrics),
    VOLUME(android.R.drawable.ic_lock_silent_mode_off)
}

@Suppress("DEPRECATION")
internal fun Context.hifiIcon(glyph: HiFiGlyph, color: Int = HiFi.Primary): Drawable =
    resources.getDrawable(glyph.resource).mutate().apply { setColorFilter(color, PorterDuff.Mode.SRC_IN) }

internal class HiFiWrapLayout(context: Context, private val gap: Int) : ViewGroup(context) {
    private val childBounds = mutableMapOf<View, Rect>()

    override fun generateDefaultLayoutParams() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        childBounds.clear()
        val availableWidth = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        }
        var rowWidth = 0
        var rowHeight = 0
        var widestRow = 0
        var rowTop = paddingTop
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            if (rowWidth > 0 && rowWidth + gap + child.measuredWidth > availableWidth) {
                rowTop += rowHeight + gap
                rowWidth = 0
                rowHeight = 0
            }

            val start = if (rowWidth == 0) 0 else rowWidth + gap
            rowWidth = start + child.measuredWidth
            rowHeight = maxOf(rowHeight, child.measuredHeight)
            widestRow = maxOf(widestRow, rowWidth)
            childBounds[child] = Rect(
                paddingLeft + start, rowTop, paddingLeft + rowWidth, rowTop + child.measuredHeight
            )
        }
        setMeasuredDimension(
            resolveSize(widestRow + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(rowTop + rowHeight + paddingBottom, heightMeasureSpec)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for ((child, bounds) in childBounds) {
            child.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        }
    }
}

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
