package com.shilapi.xcertplay.ext.geely.cluster

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.min

/**
 * Draws traffic-light countdown capsules on the `1920x1080` virtual self-draw canvas (inside the
 * top `1920x720` fullscreen cluster viewport).
 *
 * Placed centered in the clean header band above the default fullscreen nav card (`y = 36..102`)
 * so it never collides with the left/right dials, the fullscreen nav card (`y = 118..230`), or the
 * lane guidance bar (`y = 238..314`). If the user drags the fullscreen nav card into the top band,
 * the capsule shifts automatically below the card/lane stack.
 */
internal object GeelyTrafficLightRenderer {
    private const val CAPSULE_HEIGHT = 64f
    private const val CAPSULE_GAP = 14f
    private const val CAPSULE_MIN_WIDTH = 124f
    private const val CAPSULE_WIDE_WIDTH = 152f
    private const val HEADER_TOP_Y = 36f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val countdownPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textSize = 32f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 18f
    }
    private val rect = RectF()
    private val arrowPath = Path()

    val DEMO_LIGHTS: List<GeelyTrafficLight> = listOf(
        GeelyTrafficLight(
            color = GeelyTrafficLightColor.RED,
            countdownSeconds = 24,
            direction = GeelyTrafficLightDirection.STRAIGHT,
        ),
        GeelyTrafficLight(
            color = GeelyTrafficLightColor.GREEN,
            countdownSeconds = 12,
            direction = GeelyTrafficLightDirection.LEFT,
        ),
    )

    fun draw(
        canvas: Canvas,
        config: GeelySelfDrawConfig,
        lights: List<GeelyTrafficLight>,
        nightMode: Boolean,
        hasFullscreenCard: Boolean,
        hasLaneBarBelowCard: Boolean,
    ) {
        if (lights.isEmpty()) return
        val visible = lights.take(3)

        val widths = FloatArray(visible.size) { idx ->
            val l = visible[idx]
            if (l.direction != GeelyTrafficLightDirection.NONE || l.waitRound > 0) CAPSULE_WIDE_WIDTH else CAPSULE_MIN_WIDTH
        }
        val totalWidth = widths.sum() + CAPSULE_GAP * (visible.size - 1)
        val startX = ((GeelyOverlayArea.CANVAS_WIDTH - totalWidth) / 2f)
            .coerceIn(20f, GeelyOverlayArea.CANVAS_WIDTH - totalWidth - 20f)

        val cardArea = config.fullscreenCardArea
        val topY = if (hasFullscreenCard && cardArea.y < HEADER_TOP_Y + CAPSULE_HEIGHT + 12f) {
            val belowCard = cardArea.bottom + if (hasLaneBarBelowCard) 92f else 12f
            min(belowCard, GeelyOverlayArea.VIDEO_HEIGHT - CAPSULE_HEIGHT - 16f)
        } else {
            HEADER_TOP_Y
        }

        val pillFill = if (nightMode) Color.argb(218, 22, 30, 42) else Color.argb(232, 246, 248, 252)
        val primaryText = if (nightMode) Color.WHITE else Color.rgb(18, 24, 34)
        val secondaryText = if (nightMode) Color.argb(200, 210, 224, 238) else Color.argb(190, 45, 58, 72)

        var x = startX
        for (i in visible.indices) {
            val item = visible[i]
            val w = widths[i]
            val accent = signalColor(item.color, nightMode)

            rect.set(x, topY, x + w, topY + CAPSULE_HEIGHT)
            val radius = CAPSULE_HEIGHT / 2f

            bgPaint.color = pillFill
            canvas.drawRoundRect(rect, radius, radius, bgPaint)

            borderPaint.color = Color.argb(165, Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawRoundRect(rect, radius, radius, borderPaint)

            // Signal dot with soft halo
            val dotCx = x + 30f
            val dotCy = topY + CAPSULE_HEIGHT / 2f
            glowPaint.color = Color.argb(55, Color.red(accent), Color.green(accent), Color.blue(accent))
            canvas.drawCircle(dotCx, dotCy, 19f, glowPaint)
            dotPaint.color = accent
            canvas.drawCircle(dotCx, dotCy, 11.5f, dotPaint)

            var contentLeft = x + 52f
            if (item.direction != GeelyTrafficLightDirection.NONE) {
                drawDirectionGlyph(canvas, item.direction, contentLeft + 11f, dotCy, secondaryText)
                contentLeft += 26f
            }

            val textCx = (contentLeft + (x + w - 12f)) / 2f
            val countText = if (item.countdownSeconds > 0) "${item.countdownSeconds}" else "--"
            countdownPaint.color = accent
            val fm = countdownPaint.fontMetrics
            val baseline = dotCy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(countText, textCx, baseline, countdownPaint)

            if (item.waitRound > 0 && item.color == GeelyTrafficLightColor.RED) {
                subPaint.color = primaryText
                canvas.drawText("${item.waitRound}轮", x + w - 24f, topY + CAPSULE_HEIGHT - 10f, subPaint)
            }

            x += w + CAPSULE_GAP
        }
    }

    private fun signalColor(color: GeelyTrafficLightColor, nightMode: Boolean): Int = when (color) {
        GeelyTrafficLightColor.RED -> if (nightMode) Color.rgb(255, 79, 68) else Color.rgb(220, 38, 38)
        GeelyTrafficLightColor.GREEN -> if (nightMode) Color.rgb(48, 219, 91) else Color.rgb(22, 163, 74)
        GeelyTrafficLightColor.YELLOW -> if (nightMode) Color.rgb(255, 214, 10) else Color.rgb(217, 119, 6)
        GeelyTrafficLightColor.UNKNOWN -> if (nightMode) Color.rgb(180, 196, 214) else Color.rgb(71, 85, 105)
    }

    private fun drawDirectionGlyph(
        canvas: Canvas,
        dir: GeelyTrafficLightDirection,
        cx: Float,
        cy: Float,
        color: Int,
    ) {
        arrowPaint.color = color
        arrowPath.reset()
        when (dir) {
            GeelyTrafficLightDirection.STRAIGHT -> {
                arrowPath.moveTo(cx, cy + 11f)
                arrowPath.lineTo(cx, cy - 11f)
                arrowPath.moveTo(cx - 6f, cy - 5f)
                arrowPath.lineTo(cx, cy - 11f)
                arrowPath.lineTo(cx + 6f, cy - 5f)
            }
            GeelyTrafficLightDirection.LEFT -> {
                arrowPath.moveTo(cx + 5f, cy + 11f)
                arrowPath.lineTo(cx + 5f, cy - 2f)
                arrowPath.lineTo(cx - 8f, cy - 2f)
                arrowPath.moveTo(cx - 3f, cy - 7f)
                arrowPath.lineTo(cx - 8f, cy - 2f)
                arrowPath.lineTo(cx - 3f, cy + 3f)
            }
            GeelyTrafficLightDirection.RIGHT -> {
                arrowPath.moveTo(cx - 5f, cy + 11f)
                arrowPath.lineTo(cx - 5f, cy - 2f)
                arrowPath.lineTo(cx + 8f, cy - 2f)
                arrowPath.moveTo(cx + 3f, cy - 7f)
                arrowPath.lineTo(cx + 8f, cy - 2f)
                arrowPath.lineTo(cx + 3f, cy + 3f)
            }
            GeelyTrafficLightDirection.UTURN -> {
                arrowPath.moveTo(cx + 6f, cy + 11f)
                arrowPath.lineTo(cx + 6f, cy - 4f)
                arrowPath.quadTo(cx + 6f, cy - 11f, cx, cy - 11f)
                arrowPath.quadTo(cx - 6f, cy - 11f, cx - 6f, cy - 4f)
                arrowPath.lineTo(cx - 6f, cy + 5f)
                arrowPath.moveTo(cx - 10f, cy + 1f)
                arrowPath.lineTo(cx - 6f, cy + 6f)
                arrowPath.lineTo(cx - 2f, cy + 1f)
            }
            GeelyTrafficLightDirection.NONE -> return
        }
        canvas.drawPath(arrowPath, arrowPaint)
    }
}
