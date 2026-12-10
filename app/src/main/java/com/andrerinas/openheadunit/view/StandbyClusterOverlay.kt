package com.andrerinas.openheadunit.view

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.BatteryManager
import android.telephony.TelephonyManager
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.andrerinas.openheadunit.R
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The standby screen shown over Android Auto while nothing is navigating: a dial with the speed,
 * odometer and trip, the clock, the phone's song with its cover and three transport buttons, and
 * a bar that opens Android Auto.
 *
 * Everything is drawn in one fixed design space of 380 x 224 units, scaled to fit and centered, so
 * the layout keeps its proportions on any screen. The look follows Android Auto's dark theme.
 */
class StandbyClusterOverlay(context: Context) : View(context) {

    var onPrevious: (() -> Unit)? = null
    var onPlayPause: (() -> Unit)? = null
    var onNext: (() -> Unit)? = null
    var onOpenAndroidAuto: (() -> Unit)? = null
    var onResetTrip: (() -> Unit)? = null
    var onSetOdometer: (() -> Unit)? = null

    private var speedKmh: Int? = null
    private var odometerKm = 0.0
    private var tripKm = 0.0
    private var rideTimeMs = 0L
    private var title = ""
    private var artist = ""
    private var art: Bitmap? = null
    private var artShader: BitmapShader? = null
    private var isPlaying: Boolean? = null

    private var timeText = ""
    private var ampmText = ""
    private var dateText = ""
    private var batteryPct = -1
    private var charging = false
    private var signalLevel = -1

    // A drift of a unit or two every few minutes keeps a static picture from marking an OLED screen.
    private var driftX = 0f
    private var driftY = 0f

    private val quote = context.getString(R.string.standby_quote)
    private val quoteFace: Typeface = try {
        Typeface.createFromAsset(context.assets, "fonts/kohinoor_devanagari_semibold.ttf")
    } catch (e: Exception) {
        Typeface.DEFAULT
    }
    private val logo: Bitmap? = try {
        BitmapFactory.decodeResource(resources, R.drawable.ic_android_auto_logo)
    } catch (e: Exception) {
        null
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val path = Path()

    private enum class Target { PREVIOUS, PLAY_PAUSE, NEXT, BAR, TRIP, ODOMETER }

    private var pressed: Target? = null
    private var longPressFired = false
    private var downX = 0f
    private var downY = 0f
    private val longPress = Runnable {
        val target = pressed ?: return@Runnable
        val action = when (target) {
            Target.TRIP -> onResetTrip
            Target.ODOMETER -> onSetOdometer
            else -> null
        } ?: return@Runnable
        longPressFired = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        action()
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            invalidate()
            postDelayed(this, TICK_MS)
        }
    }

    init {
        isClickable = true
        refreshStatus()
    }

    fun setReadings(speed: Int?, odometerKm: Double, tripKm: Double, rideTimeMs: Long) {
        if (speed == speedKmh && odometerKm == this.odometerKm && tripKm == this.tripKm && rideTimeMs == this.rideTimeMs) return
        speedKmh = speed
        this.odometerKm = odometerKm
        this.tripKm = tripKm
        this.rideTimeMs = rideTimeMs
        invalidate()
    }

    fun setMedia(title: String, artist: String, art: Bitmap?, isPlaying: Boolean?) {
        this.title = title
        this.artist = artist
        this.isPlaying = isPlaying
        if (art !== this.art) {
            this.art = art
            artShader = art?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshStatus()
        removeCallbacks(ticker)
        postDelayed(ticker, TICK_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        removeCallbacks(longPress)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            refreshStatus()
            invalidate()
        }
    }

    /** Clock, date, battery, signal and the drift; cheap enough for every half minute. */
    private fun refreshStatus() {
        val now = Date()
        val is24 = DateFormat.is24HourFormat(context)
        val cal = Calendar.getInstance().apply { time = now }
        if (is24) {
            timeText = String.format(Locale.getDefault(), "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
            ampmText = ""
        } else {
            val hour = cal.get(Calendar.HOUR).let { if (it == 0) 12 else it }
            timeText = String.format(Locale.getDefault(), "%d:%02d", hour, cal.get(Calendar.MINUTE))
            ampmText = if (cal.get(Calendar.AM_PM) == Calendar.AM) "am" else "pm"
        }
        dateText = DateFormat.format("EEE, dd MMM", now).toString()

        try {
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        } catch (e: Exception) {
            batteryPct = -1
        }

        signalLevel = readSignalLevel()

        val minute = (cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)) / DRIFT_MINUTES
        when (minute % 4) {
            0 -> { driftX = 0f; driftY = 0f }
            1 -> { driftX = 1.5f; driftY = 0f }
            2 -> { driftX = 1.5f; driftY = 1.5f }
            else -> { driftX = 0f; driftY = 1.5f }
        }
    }

    /** This unit's own signal, 0 to 4. -1 hides the bars: no SIM, or the system will not say. */
    private fun readSignalLevel(): Int = try {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (tm == null || tm.simState != TelephonyManager.SIM_STATE_READY) {
            -1
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            tm.signalStrength?.level ?: -1
        } else {
            -1
        }
    } catch (e: Exception) {
        -1
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BG)
        val scale = min(width / DESIGN_W, height / DESIGN_H)
        if (scale <= 0f) return
        val offX = (width - DESIGN_W * scale) / 2f
        val offY = (height - DESIGN_H * scale) / 2f
        canvas.save()
        canvas.translate(offX + driftX * scale, offY + driftY * scale)
        canvas.scale(scale, scale)
        drawDial(canvas)
        drawClockCard(canvas)
        drawTripCard(canvas)
        drawMusicCard(canvas)
        drawBar(canvas)
        canvas.restore()
    }

    private fun card(c: Canvas, l: Float, t: Float, w: Float, h: Float, r: Float) {
        rect.set(l, t + 2f, l + w, t + 2f + h)
        fill.style = Paint.Style.FILL
        fill.color = SHADOW_SOFT
        c.drawRoundRect(rect, r, r, fill)
        rect.set(l, t, l + w, t + h)
        fill.color = CARD
        c.drawRoundRect(rect, r, r, fill)
        line.color = CARD_STROKE
        line.strokeWidth = 0.5f
        line.strokeCap = Paint.Cap.BUTT
        c.drawRoundRect(rect, r, r, line)
    }

    private fun drawDial(c: Canvas) {
        val cx = 190f
        val cy = 94f
        val r = 74f
        fill.style = Paint.Style.FILL
        fill.color = SHADOW_DEEP
        rect.set(cx - 80f, cy + 7f - 74f, cx + 80f, cy + 7f + 74f)
        c.drawOval(rect, fill)
        line.color = withAlpha(ACCENT, 46)
        line.strokeWidth = 1f
        c.drawCircle(cx, cy, 80f, line)
        fill.color = 0xFF34383D.toInt(); c.drawCircle(cx, cy, 78f, fill)
        fill.color = withAlpha(ACCENT, 140); c.drawCircle(cx, cy, 75.5f, fill)
        fill.color = 0xFF1B1D20.toInt(); c.drawCircle(cx, cy, 74f, fill)
        fill.color = 0xFF0A0B0C.toInt(); c.drawCircle(cx, cy, 71f, fill)

        val maxKmh = if ((speedKmh ?: 0) > 120) 160 else 120
        val fraction = ((speedKmh ?: 0).toFloat() / maxKmh).coerceIn(0f, 1f)

        rect.set(cx - 64f, cy - 64f, cx + 64f, cy + 64f)
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = 3f
        line.color = 0xFF2B2D30.toInt()
        c.drawArc(rect, START_DEG, SWEEP_DEG, false, line)
        if (fraction > 0.01f) {
            line.color = ACCENT
            c.drawArc(rect, START_DEG, SWEEP_DEG * fraction, false, line)
        }

        val steps = maxKmh / 20
        line.strokeCap = Paint.Cap.BUTT
        line.strokeWidth = 1.6f
        line.color = TEXT
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.CENTER
        text.textSize = 10f
        text.color = 0xFFB7BCC2.toInt()
        for (i in 0..steps) {
            val rad = Math.toRadians((START_DEG + SWEEP_DEG * i / steps).toDouble())
            val cs = cos(rad).toFloat()
            val sn = sin(rad).toFloat()
            c.drawLine(cx + cs * 68f, cy + sn * 68f, cx + cs * 61f, cy + sn * 61f, line)
            c.drawText((i * 20).toString(), cx + cs * 51f, cy + sn * 51f + 3f, text)
        }

        val needle = Math.toRadians((START_DEG + SWEEP_DEG * fraction).toDouble())
        line.strokeCap = Paint.Cap.ROUND
        line.strokeWidth = 3f
        line.color = ACCENT
        c.drawLine(
            cx + cos(needle).toFloat() * 30f, cy + sin(needle).toFloat() * 30f,
            cx + cos(needle).toFloat() * 44f, cy + sin(needle).toFloat() * 44f, line
        )

        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 40f
        text.color = Color.WHITE
        c.drawText(speedKmh?.toString() ?: "--", cx, 112f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 9f
        text.color = ACCENT
        c.drawText(context.getString(R.string.home_cluster_unit), cx, 125f, text)

        drawOdometer(c)
    }

    /** Six cells: five whole kilometers and the tenth, drawn inverted like a classic one. */
    private fun drawOdometer(c: Canvas) {
        val tenths = ((odometerKm * 10.0).toLong().coerceAtLeast(0L)) % 1_000_000L
        val digits = tenths.toString().padStart(6, '0')
        text.typeface = Typeface.MONOSPACE
        text.textAlign = Paint.Align.CENTER
        text.textSize = 9f
        for (i in 0 until 6) {
            val x = 158f + i * 11f
            val last = i == 5
            rect.set(x, 132f, x + 9f, 145f)
            fill.style = Paint.Style.FILL
            fill.color = if (last) TEXT else 0xFF17181A.toInt()
            c.drawRoundRect(rect, 1.5f, 1.5f, fill)
            if (!last) {
                line.color = 0xFF2B2D30.toInt()
                line.strokeWidth = 0.5f
                line.strokeCap = Paint.Cap.BUTT
                c.drawRoundRect(rect, 1.5f, 1.5f, line)
            }
            text.color = if (last) BG else TEXT
            c.drawText(digits[i].toString(), x + 4.5f, 142f, text)
        }
    }

    private fun drawClockCard(c: Canvas) {
        card(c, 14f, 14f, 86f, 78f, 14f)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.LEFT
        text.textSize = 26f
        text.color = TEXT_DIM
        c.drawText(timeText, 24f, 46f, text)
        if (ampmText.isNotEmpty()) {
            val w = text.measureText(timeText)
            text.typeface = Typeface.DEFAULT
            text.textSize = 9f
            text.color = MUTED
            c.drawText(ampmText, 24f + w + 2f, 46f, text)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 10f
        text.color = MUTED
        c.drawText(dateText, 24f, 62f, text)

        var x = 24f
        if (signalLevel >= 0) {
            fill.style = Paint.Style.FILL
            for (i in 0 until 4) {
                val h = 3f + i * 2f
                fill.color = if (signalLevel >= i + 1) TEXT_DIM else 0xFF3C4043.toInt()
                rect.set(x + i * 5f, 80f - h, x + i * 5f + 3f, 80f)
                c.drawRoundRect(rect, 0.5f, 0.5f, fill)
            }
            x += 25f
        }
        if (batteryPct >= 0) {
            line.color = MUTED
            line.strokeWidth = 1f
            line.strokeCap = Paint.Cap.BUTT
            rect.set(x, 72f, x + 14f, 80f)
            c.drawRoundRect(rect, 2f, 2f, line)
            fill.style = Paint.Style.FILL
            fill.color = if (batteryPct < 20 && !charging) 0xFFF28B82.toInt() else 0xFF81C995.toInt()
            rect.set(x + 1.5f, 73.5f, x + 1.5f + 9f * batteryPct / 100f, 78.5f)
            c.drawRoundRect(rect, 1f, 1f, fill)
            text.typeface = Typeface.DEFAULT
            text.textSize = 10f
            text.color = TEXT_DIM
            c.drawText("$batteryPct%", x + 18f, 80f, text)
        }
    }

    private fun drawTripCard(c: Canvas) {
        card(c, 14f, 106f, 86f, 60f, 14f)
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.LEFT
        text.textSize = 9f
        text.color = MUTED
        c.drawText(context.getString(R.string.home_cluster_trip), 24f, 120f, text)
        val trip = String.format(Locale.getDefault(), "%.1f", tripKm)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 17f
        text.color = TEXT_DIM
        c.drawText(trip, 24f, 138f, text)
        val w = text.measureText(trip)
        text.typeface = Typeface.DEFAULT
        text.textSize = 9f
        text.color = MUTED
        c.drawText("km", 24f + w + 3f, 138f, text)
        c.drawText(context.getString(R.string.standby_ride_time), 24f, 156f, text)
        val minutes = (rideTimeMs / 60_000L).toInt()
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 11f
        text.color = TEXT_DIM
        c.drawText(String.format(Locale.getDefault(), "%02d:%02d", minutes / 60, minutes % 60), 64f, 156f, text)
    }

    private fun drawMusicCard(c: Canvas) {
        card(c, 280f, 14f, 86f, 154f, 14f)
        rect.set(297f, 26f, 349f, 78f)
        val shader = artShader
        val bitmap = art
        if (shader != null && bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
            val m = android.graphics.Matrix()
            m.setScale(52f / bitmap.width, 52f / bitmap.height)
            m.postTranslate(297f, 26f)
            shader.setLocalMatrix(m)
            bitmapPaint.shader = shader
            c.drawRoundRect(rect, 10f, 10f, bitmapPaint)
            bitmapPaint.shader = null
        } else {
            fill.style = Paint.Style.FILL
            fill.color = 0xFF26282B.toInt()
            c.drawRoundRect(rect, 10f, 10f, fill)
            fill.color = 0xFF7F97BC.toInt()
            c.drawCircle(323f, 52f, 10f, fill)
        }

        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.CENTER
        text.textSize = 11f
        text.color = TEXT_DIM
        c.drawText(TextUtils.ellipsize(title.ifEmpty { "-" }, text, 72f, TextUtils.TruncateAt.END).toString(), 323f, 98f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 9f
        text.color = MUTED
        c.drawText(TextUtils.ellipsize(artist, text, 72f, TextUtils.TruncateAt.END).toString(), 323f, 111f, text)

        fill.style = Paint.Style.FILL
        fill.color = TEXT_DIM
        path.reset(); path.moveTo(303f, 143f); path.lineTo(297f, 147f); path.lineTo(303f, 151f); path.close()
        c.drawPath(path, fill)
        c.drawRect(295f, 143f, 297f, 151f, fill)
        path.reset(); path.moveTo(343f, 143f); path.lineTo(349f, 147f); path.lineTo(343f, 151f); path.close()
        c.drawPath(path, fill)
        c.drawRect(349f, 143f, 351f, 151f, fill)

        fill.color = ACCENT
        c.drawCircle(323f, 147f, 12f, fill)
        fill.color = ON_ACCENT
        if (isPlaying == true) {
            rect.set(319.5f, 141.5f, 322.5f, 152.5f); c.drawRoundRect(rect, 1f, 1f, fill)
            rect.set(324.5f, 141.5f, 327.5f, 152.5f); c.drawRoundRect(rect, 1f, 1f, fill)
        } else {
            path.reset(); path.moveTo(320f, 141f); path.lineTo(320f, 153f); path.lineTo(330f, 147f); path.close()
            c.drawPath(path, fill)
        }
    }

    private fun drawBar(c: Canvas) {
        rect.set(14f, 182f, 366f, 220f)
        fill.style = Paint.Style.FILL
        fill.color = SHADOW_SOFT
        c.drawRoundRect(rect, 15f, 15f, fill)
        rect.set(14f, 180f, 366f, 218f)
        fill.color = 0xFF1C2A44.toInt()
        c.drawRoundRect(rect, 15f, 15f, fill)
        line.color = 0xFF2B3B5C.toInt()
        line.strokeWidth = 0.5f
        line.strokeCap = Paint.Cap.BUTT
        c.drawRoundRect(rect, 15f, 15f, line)

        text.typeface = quoteFace
        text.textAlign = Paint.Align.LEFT
        text.textSize = 12f
        text.color = TEXT
        c.drawText(quote, 28f, 203.5f, text)
        val hx = 28f + text.measureText(quote) + 10f
        fill.color = 0xFFF28B82.toInt()
        c.drawCircle(hx - 3f, 198f, 3.2f, fill)
        c.drawCircle(hx + 3f, 198f, 3.2f, fill)
        path.reset(); path.moveTo(hx - 6f, 199.5f); path.lineTo(hx + 6f, 199.5f); path.lineTo(hx, 207f); path.close()
        c.drawPath(path, fill)

        logo?.let {
            rect.set(250f, 188f, 270f, 209f)
            c.drawBitmap(it, null, rect, bitmapPaint)
        }
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 13f
        text.color = ACCENT
        c.drawText(context.getString(R.string.standby_android_auto), 276f, 203.5f, text)
        line.color = ACCENT
        line.strokeWidth = 2f
        line.strokeCap = Paint.Cap.ROUND
        path.reset(); path.moveTo(346f, 199f); path.lineTo(356f, 199f)
        path.moveTo(351f, 194f); path.lineTo(356f, 199f); path.lineTo(351f, 204f)
        c.drawPath(path, line)
    }

    // ---------------------------------------------------------------- touch

    private fun designX(x: Float): Float {
        val scale = min(width / DESIGN_W, height / DESIGN_H)
        return (x - (width - DESIGN_W * scale) / 2f) / scale - driftX
    }

    private fun designY(y: Float): Float {
        val scale = min(width / DESIGN_W, height / DESIGN_H)
        return (y - (height - DESIGN_H * scale) / 2f) / scale - driftY
    }

    private fun targetAt(x: Float, y: Float): Target? {
        val dx = designX(x)
        val dy = designY(y)
        return when {
            dx in 283f..309f && dy in 131f..163f -> Target.PREVIOUS
            dx in 303f..343f && dy in 127f..167f -> Target.PLAY_PAUSE
            dx in 337f..363f && dy in 131f..163f -> Target.NEXT
            dx in 14f..366f && dy in 178f..220f -> Target.BAR
            dx in 14f..100f && dy in 106f..166f -> Target.TRIP
            dx in 150f..232f && dy in 128f..148f -> Target.ODOMETER
            else -> null
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = targetAt(event.x, event.y)
                longPressFired = false
                downX = event.x
                downY = event.y
                if (pressed == Target.TRIP || pressed == Target.ODOMETER) {
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = ViewConfiguration.get(context).scaledTouchSlop
                if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) removeCallbacks(longPress)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val target = pressed
                if (!longPressFired && target != null && targetAt(event.x, event.y) == target) {
                    when (target) {
                        Target.PREVIOUS -> onPrevious?.invoke()
                        Target.PLAY_PAUSE -> onPlayPause?.invoke()
                        Target.NEXT -> onNext?.invoke()
                        Target.BAR -> onOpenAndroidAuto?.invoke()
                        else -> Unit
                    }
                }
                pressed = null
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                pressed = null
            }
        }
        return true
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    private companion object {
        const val DESIGN_W = 380f
        const val DESIGN_H = 224f
        const val START_DEG = 150f
        const val SWEEP_DEG = 240f
        const val TICK_MS = 30_000L
        const val DRIFT_MINUTES = 3

        // Android Auto's dark theme, as far as it can be read off the screen.
        val BG = 0xFF0B0C0D.toInt()
        val CARD = 0xFF141516.toInt()
        val CARD_STROKE = 0xFF222427.toInt()
        val SHADOW_SOFT = 0x99050506.toInt()
        val SHADOW_DEEP = 0xCC050506.toInt()
        val ACCENT = 0xFFA8C7FA.toInt()
        val ON_ACCENT = 0xFF062E6F.toInt()
        val TEXT = 0xFFE3E3E3.toInt()
        val TEXT_DIM = 0xFFD5D8DC.toInt()
        val MUTED = 0xFF8A8F96.toInt()
    }
}
