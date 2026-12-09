package com.andrerinas.openheadunit.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.annotation.ColorInt
import com.andrerinas.openheadunit.R
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The standby home's instrument cluster: a classic dial with a needle, a digital speed readout,
 * a mechanical-style odometer and trip A. Everything is drawn here, so it needs no images and
 * follows the home palette through [setColors].
 *
 * Wide enough, the dial sits left and the digital readouts right. Narrower, the dial is
 * centered with the speed inside it and the odometer in its open bottom gap.
 */
class HomeClusterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var speedKmh: Int? = null
    private var odometerKm = 0.0
    private var tripKm = 0.0

    @ColorInt private var panelColor = 0xFF1A1F27.toInt()
    @ColorInt private var strokeColor = Color.TRANSPARENT
    @ColorInt private var textColor = Color.WHITE
    @ColorInt private var mutedColor = 0xFF9AA0A6.toInt()
    @ColorInt private var accentColor = 0xFFA8C7FA.toInt()
    @ColorInt private var trackColor = 0xFF39414D.toInt()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setColors(
        @ColorInt panel: Int,
        @ColorInt panelStroke: Int,
        @ColorInt text: Int,
        @ColorInt muted: Int,
        @ColorInt accent: Int,
        @ColorInt track: Int
    ) {
        panelColor = panel
        strokeColor = panelStroke
        textColor = text
        mutedColor = muted
        accentColor = accent
        trackColor = track
        invalidate()
    }

    /** [speed] is null while the GPS has nothing to say; the readout then shows dashes. */
    fun setReadings(speed: Int?, odometerKm: Double, tripKm: Double) {
        if (speed == speedKmh && odometerKm == this.odometerKm && tripKm == this.tripKm) return
        speedKmh = speed
        this.odometerKm = odometerKm
        this.tripKm = tripKm
        contentDescription = String.format(
            Locale.getDefault(), "%s %s, %s %.1f km",
            speed?.toString() ?: "--", context.getString(R.string.home_cluster_unit),
            context.getString(R.string.home_cluster_trip), tripKm
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = dp(8f)

        rect.set(0f, 0f, w, h)
        fill.style = Paint.Style.FILL
        fill.color = panelColor
        canvas.drawRoundRect(rect, dp(10f), dp(10f), fill)
        if (Color.alpha(strokeColor) > 0) {
            line.color = strokeColor
            line.strokeWidth = dp(1f)
            canvas.drawRoundRect(rect, dp(10f), dp(10f), line)
        }

        val dialSize = min(h - 2 * pad, w - 2 * pad)
        val panelLeft = pad * 2 + dialSize
        val wide = w - panelLeft - pad >= dp(120f)
        val maxKmh = if ((speedKmh ?: 0) > 120) 160 else 120
        val fraction = ((speedKmh ?: 0).toFloat() / maxKmh).coerceIn(0f, 1f)

        if (wide) {
            drawDial(canvas, pad + dialSize / 2, h / 2, dialSize / 2, maxKmh, fraction, needle = true)
            drawDigitalPanel(canvas, panelLeft, w - pad, h, pad)
        } else {
            val r = dialSize / 2
            val cx = w / 2
            val cy = h / 2
            drawDial(canvas, cx, cy, r, maxKmh, fraction, needle = false)
            drawSpeed(canvas, cx, cy - r * 0.02f, r * 0.62f)
            val cellW = min(dp(18f), r * 0.2f)
            val strip = 6 * cellW + 5 * dp(2f)
            drawOdometer(canvas, cx - strip / 2, cy + r * 0.56f, cellW, cellW * 1.35f)
            drawTrip(canvas, pad * 1.5f, h - pad, Paint.Align.LEFT, r * 0.17f)
        }
    }

    private fun drawDial(
        canvas: Canvas, cx: Float, cy: Float, r: Float, maxKmh: Int, fraction: Float, needle: Boolean
    ) {
        val arcWidth = maxOf(dp(5f), r * 0.07f)
        val ringR = r - arcWidth
        rect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = arcWidth
        line.color = trackColor
        canvas.drawArc(rect, START_DEG, SWEEP_DEG, false, line)
        if (fraction > 0.01f) {
            line.color = accentColor
            canvas.drawArc(rect, START_DEG, SWEEP_DEG * fraction, false, line)
        }

        // Ticks every 20 km/h, labels when the dial is big enough to carry them.
        val steps = maxKmh / 20
        val tickOuter = ringR - arcWidth * 0.9f
        val tickLen = r * 0.08f
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = dp(1.5f)
        line.color = mutedColor
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.CENTER
        text.color = mutedColor
        text.textSize = r * 0.13f
        for (i in 0..steps) {
            val rad = Math.toRadians((START_DEG + SWEEP_DEG * i / steps).toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            canvas.drawLine(
                cx + c * tickOuter, cy + s * tickOuter,
                cx + c * (tickOuter - tickLen), cy + s * (tickOuter - tickLen), line
            )
            if (r > dp(55f)) {
                val labelR = tickOuter - tickLen - r * 0.11f
                canvas.drawText((i * 20).toString(), cx + c * labelR, cy + s * labelR + text.textSize * 0.35f, text)
            }
        }

        if (needle) {
            val rad = Math.toRadians((START_DEG + SWEEP_DEG * fraction).toDouble())
            val tip = tickOuter - tickLen - r * 0.04f
            line.strokeCap = Paint.Cap.ROUND
            line.strokeWidth = maxOf(dp(2.5f), r * 0.035f)
            line.color = accentColor
            canvas.drawLine(
                cx, cy, cx + cos(rad).toFloat() * tip, cy + sin(rad).toFloat() * tip, line
            )
            fill.color = accentColor
            canvas.drawCircle(cx, cy, maxOf(dp(5f), r * 0.07f), fill)
        }
    }

    /** Speed digits centered on [cx], their visual middle at [midY]. */
    private fun drawSpeed(canvas: Canvas, cx: Float, midY: Float, size: Float) {
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.CENTER
        text.color = textColor
        text.textSize = size
        canvas.drawText(speedKmh?.toString() ?: "--", cx, midY + size * 0.35f, text)
        text.typeface = Typeface.DEFAULT
        text.color = mutedColor
        text.textSize = size * 0.28f
        canvas.drawText(context.getString(R.string.home_cluster_unit), cx, midY + size * 0.35f + size * 0.34f, text)
    }

    private fun drawDigitalPanel(canvas: Canvas, left: Float, right: Float, h: Float, pad: Float) {
        val centerX = (left + right) / 2
        val speedSize = min(h * 0.34f, (right - left) * 0.42f)
        drawSpeed(canvas, centerX, h * 0.30f, speedSize)

        val gap = dp(2f)
        val cellW = min(dp(22f), ((right - left) - 5 * gap) / 6)
        val strip = 6 * cellW + 5 * gap
        val cellH = min(cellW * 1.35f, h * 0.2f)
        drawOdometer(canvas, centerX - strip / 2, h * 0.58f, cellW, cellH)
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.CENTER
        text.color = mutedColor
        text.textSize = min(dp(11f), cellH * 0.5f)
        canvas.drawText(context.getString(R.string.home_cluster_odo), centerX, h * 0.58f + cellH + text.textSize * 1.3f, text)

        drawTrip(canvas, centerX, h - pad * 1.2f, Paint.Align.CENTER, min(dp(14f), h * 0.1f))
    }

    private fun drawTrip(canvas: Canvas, x: Float, baseline: Float, align: Paint.Align, size: Float) {
        text.typeface = Typeface.DEFAULT
        text.textAlign = align
        text.textSize = maxOf(size, dp(11f))
        text.color = mutedColor
        val label = context.getString(R.string.home_cluster_trip) + "  "
        val value = String.format(Locale.getDefault(), "%.1f km", tripKm)
        val labelW = text.measureText(label)
        val valueW = text.measureText(value)
        val start = when (align) {
            Paint.Align.CENTER -> x - (labelW + valueW) / 2
            else -> x
        }
        text.textAlign = Paint.Align.LEFT
        canvas.drawText(label, start, baseline, text)
        text.color = textColor
        text.typeface = Typeface.DEFAULT_BOLD
        canvas.drawText(value, start + labelW, baseline, text)
    }

    /** Six cells: five whole kilometers and the tenth, which is drawn inverted like a classic one. */
    private fun drawOdometer(canvas: Canvas, left: Float, top: Float, cellW: Float, cellH: Float) {
        val tenths = ((odometerKm * 10.0).toLong().coerceAtLeast(0L)) % 1_000_000L
        val digits = tenths.toString().padStart(6, '0')
        val gap = dp(2f)
        val cellColor = mix(panelColor, textColor, 0.14f)
        text.typeface = Typeface.MONOSPACE
        text.textAlign = Paint.Align.CENTER
        text.textSize = cellH * 0.62f
        for (i in 0 until 6) {
            val x = left + i * (cellW + gap)
            val last = i == 5
            rect.set(x, top, x + cellW, top + cellH)
            fill.color = if (last) textColor else cellColor
            canvas.drawRoundRect(rect, dp(2f), dp(2f), fill)
            text.color = if (last) panelColor else textColor
            canvas.drawText(digits[i].toString(), x + cellW / 2, top + cellH / 2 + text.textSize * 0.35f, text)
        }
    }

    @ColorInt
    private fun mix(@ColorInt from: Int, @ColorInt to: Int, amount: Float): Int {
        fun channel(shift: Int): Int {
            val a = (from shr shift) and 0xFF
            val b = (to shr shift) and 0xFF
            return (a + (b - a) * amount).toInt().coerceIn(0, 255)
        }
        return Color.argb(255, channel(16), channel(8), channel(0))
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private companion object {
        // The dial opens at the bottom: it starts lower left and sweeps clockwise to lower right.
        const val START_DEG = 150f
        const val SWEEP_DEG = 240f
    }
}
