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
    var onCancel: (() -> Unit)? = null
    var onLockedControlTap: (() -> Unit)? = null

    /**
     * The home screen's version: it sits in the main card, the bar starts the connection instead of
     * opening Android Auto, and the music card shows the last song with its buttons dimmed.
     */
    var homeMode = false
        set(value) { field = value; invalidate() }
    var controlsEnabled = true
        set(value) { field = value; invalidate() }
    private var connectLabel = ""
    private var connectSub = ""
    private var actionVisible = true
    private var cancelVisible = false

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

    // Layout in design units. The height is always 224; the width grows with the screen, so the
    // side cards and the bottom bar fill it while the dial stays in the middle.
    private var scale = 1f
    private var designW = DESIGN_W
    private var offY = 0f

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

    private enum class Target { PREVIOUS, PLAY_PAUSE, NEXT, BAR, TRIP, ODOMETER, CANCEL }

    private var pressed: Target? = null
    private var longPressFired = false
    private var downX = 0f
    private var downY = 0f
    private val longPress = Runnable {
        val target = pressed
        val action = when (target) {
            Target.TRIP -> onResetTrip
            Target.ODOMETER -> onSetOdometer
            else -> null
        }
        longPressFired = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        if (action != null) action() else if (target == null) performLongClick()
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

    /** What the main button says, mirrored from the card underneath. */
    fun setConnectInfo(label: String, sub: String, actionVisible: Boolean, cancelVisible: Boolean) {
        if (label == connectLabel && sub == connectSub && actionVisible == this.actionVisible && cancelVisible == this.cancelVisible) return
        connectLabel = label
        connectSub = sub
        this.actionVisible = actionVisible
        this.cancelVisible = cancelVisible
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
        if (homeMode) {
            // Inside the card: a rounded panel, so the card's own corners do not show square.
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            fill.style = Paint.Style.FILL
            fill.color = BG
            val corner = 16f * resources.displayMetrics.density
            canvas.drawRoundRect(rect, corner, corner, fill)
        } else {
            canvas.drawColor(BG)
        }
        if (!computeLayout()) return
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(driftX, offY + driftY)
        drawDial(canvas)
        drawClockCard(canvas)
        drawTripCard(canvas)
        drawMusicCard(canvas)
        drawBar(canvas)
        canvas.restore()
    }

    /** Fits the 224-unit height to the screen; the extra width becomes room for the side cards. */
    private fun computeLayout(): Boolean {
        if (width <= 0 || height <= 0) return false
        scale = min(height / DESIGN_H, width / DESIGN_W)
        designW = width / scale
        offY = (height / scale - DESIGN_H) / 2f
        return true
    }

    private val margin = 14f
    private val cx get() = designW / 2f
    private val sideW get() = cx - 90f - margin
    private val rightX get() = cx + 90f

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
        val cx = this.cx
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
            val x = cx - 32f + i * 11f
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
        val left = margin
        val tx = left + 10f
        card(c, left, 14f, sideW, 78f, 14f)
        val k = (sideW / 86f).coerceIn(1f, 1.25f)
        val timeSize = 26f * k
        val base = 14f + 12f + timeSize * 0.8f
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.LEFT
        text.textSize = timeSize
        text.color = TEXT_DIM
        c.drawText(timeText, tx, base, text)
        if (ampmText.isNotEmpty()) {
            val w = text.measureText(timeText)
            text.typeface = Typeface.DEFAULT
            text.textSize = 9f
            text.color = MUTED
            c.drawText(ampmText, tx + w + 2f, base, text)
        }
        text.typeface = Typeface.DEFAULT
        text.textSize = 10f
        text.color = MUTED
        c.drawText(dateText, tx, base + 16f, text)

        var x = tx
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
        val tx = margin + 10f
        card(c, margin, 106f, sideW, 60f, 14f)
        text.typeface = Typeface.DEFAULT
        text.textAlign = Paint.Align.LEFT
        text.textSize = 9f
        text.color = MUTED
        c.drawText(context.getString(R.string.home_cluster_trip), tx, 120f, text)
        val trip = String.format(Locale.getDefault(), "%.1f", tripKm)
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 17f
        text.color = TEXT_DIM
        c.drawText(trip, tx, 138f, text)
        val w = text.measureText(trip)
        text.typeface = Typeface.DEFAULT
        text.textSize = 9f
        text.color = MUTED
        c.drawText("km", tx + w + 3f, 138f, text)
        val label = context.getString(R.string.standby_ride_time)
        c.drawText(label, tx, 156f, text)
        val labelWidth = text.measureText(label)
        val minutes = (rideTimeMs / 60_000L).toInt()
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 11f
        text.color = TEXT_DIM
        c.drawText(
            String.format(Locale.getDefault(), "%02d:%02d", minutes / 60, minutes % 60),
            tx + labelWidth + 5f, 156f, text
        )
    }

    private fun drawMusicCard(c: Canvas) {
        val left = rightX
        val mid = left + sideW / 2f
        card(c, left, 14f, sideW, 154f, 14f)
        val side = min(sideW - 34f, 62f)
        rect.set(mid - side / 2f, 26f, mid + side / 2f, 26f + side)
        val shader = artShader
        val bitmap = art
        if (shader != null && bitmap != null && bitmap.width > 0 && bitmap.height > 0) {
            val m = android.graphics.Matrix()
            m.setScale(side / bitmap.width, side / bitmap.height)
            m.postTranslate(mid - side / 2f, 26f)
            shader.setLocalMatrix(m)
            bitmapPaint.shader = shader
            c.drawRoundRect(rect, 10f, 10f, bitmapPaint)
            bitmapPaint.shader = null
        } else {
            fill.style = Paint.Style.FILL
            fill.color = 0xFF26282B.toInt()
            c.drawRoundRect(rect, 10f, 10f, fill)
            fill.color = 0xFF7F97BC.toInt()
            c.drawCircle(mid, 26f + side / 2f, 10f, fill)
        }

        val titleY = 26f + side + 20f
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.CENTER
        text.textSize = 11f
        text.color = TEXT_DIM
        c.drawText(TextUtils.ellipsize(title.ifEmpty { "-" }, text, sideW - 14f, TextUtils.TruncateAt.END).toString(), mid, titleY, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 9f
        text.color = MUTED
        c.drawText(TextUtils.ellipsize(artist, text, sideW - 14f, TextUtils.TruncateAt.END).toString(), mid, titleY + 13f, text)

        fill.style = Paint.Style.FILL
        fill.color = ctl(TEXT_DIM)
        path.reset(); path.moveTo(mid - 20f, 143f); path.lineTo(mid - 26f, 147f); path.lineTo(mid - 20f, 151f); path.close()
        c.drawPath(path, fill)
        c.drawRect(mid - 28f, 143f, mid - 26f, 151f, fill)
        path.reset(); path.moveTo(mid + 20f, 143f); path.lineTo(mid + 26f, 147f); path.lineTo(mid + 20f, 151f); path.close()
        c.drawPath(path, fill)
        c.drawRect(mid + 26f, 143f, mid + 28f, 151f, fill)

        fill.color = ctl(ACCENT)
        c.drawCircle(mid, 147f, 12f, fill)
        fill.color = ctl(ON_ACCENT)
        if (isPlaying == true) {
            rect.set(mid - 3.5f, 141.5f, mid - 0.5f, 152.5f); c.drawRoundRect(rect, 1f, 1f, fill)
            rect.set(mid + 1.5f, 141.5f, mid + 4.5f, 152.5f); c.drawRoundRect(rect, 1f, 1f, fill)
        } else {
            path.reset(); path.moveTo(mid - 3f, 141f); path.lineTo(mid - 3f, 153f); path.lineTo(mid + 7f, 147f); path.close()
            c.drawPath(path, fill)
        }
    }

    /** The music buttons fade when the phone is not there to act on them. */
    private fun ctl(color: Int): Int = if (controlsEnabled) color else withAlpha(color, 90)

    private fun drawBar(c: Canvas) {
        val right = designW - margin
        rect.set(margin, 182f, right, 220f)
        fill.style = Paint.Style.FILL
        fill.color = SHADOW_SOFT
        c.drawRoundRect(rect, 15f, 15f, fill)
        rect.set(margin, 180f, right, 218f)
        fill.color = 0xFF1C2A44.toInt()
        c.drawRoundRect(rect, 15f, 15f, fill)
        line.color = 0xFF2B3B5C.toInt()
        line.strokeWidth = 0.5f
        line.strokeCap = Paint.Cap.BUTT
        c.drawRoundRect(rect, 15f, 15f, line)

        // Left: the quote and a heart, or Cancel while a connection is on its way.
        val quoteX = margin + 16f
        if (homeMode && cancelVisible) {
            rect.set(margin + 10f, 187f, margin + 74f, 211f)
            fill.style = Paint.Style.FILL
            fill.color = 0xFF26282B.toInt()
            c.drawRoundRect(rect, 12f, 12f, fill)
            text.typeface = Typeface.DEFAULT_BOLD
            text.textAlign = Paint.Align.CENTER
            text.textSize = 11f
            text.color = TEXT
            c.drawText(context.getString(android.R.string.cancel), margin + 42f, 203f, text)
        } else {
            text.typeface = quoteFace
            text.textAlign = Paint.Align.LEFT
            text.textSize = 12f
            text.color = TEXT
            c.drawText(quote, quoteX, 203.5f, text)
            drawHeart(c, quoteX + text.measureText(quote) + 12f, 198.5f)
        }

        // Right: the logo, the name and an arrow, placed from the arrow inward so nothing overlaps.
        val arrowRight = right - 16f
        val arrowLeft = arrowRight - 10f
        text.typeface = Typeface.DEFAULT_BOLD
        text.textAlign = Paint.Align.LEFT
        text.textSize = 13f
        val nameRight = arrowLeft - 10f
        val name: String
        val sub: String
        if (homeMode) {
            val maxName = (designW * 0.36f)
            name = TextUtils.ellipsize(
                connectLabel.ifEmpty { context.getString(R.string.standby_connect) }, text, maxName, TextUtils.TruncateAt.END
            ).toString()
            sub = connectSub
            text.color = if (actionVisible) ACCENT else MUTED
        } else {
            name = context.getString(R.string.standby_android_auto)
            sub = ""
            text.color = ACCENT
        }
        val nameLeft = nameRight - text.measureText(name)
        val nameBase = if (sub.isNotEmpty()) 206f else 203.5f
        c.drawText(name, nameLeft, nameBase, text)
        if (sub.isNotEmpty()) {
            text.typeface = Typeface.DEFAULT
            text.textSize = 8f
            text.color = MUTED
            c.drawText(TextUtils.ellipsize(sub, text, designW * 0.36f, TextUtils.TruncateAt.END).toString(), nameLeft, 193f, text)
        }
        logo?.let {
            rect.set(nameLeft - 28f, 188f, nameLeft - 8f, 209f)
            c.drawBitmap(it, null, rect, bitmapPaint)
        }
        line.color = if (!homeMode || actionVisible) ACCENT else MUTED
        line.strokeWidth = 2f
        line.strokeCap = Paint.Cap.ROUND
        path.reset(); path.moveTo(arrowLeft, 199f); path.lineTo(arrowRight, 199f)
        path.moveTo(arrowRight - 5f, 194f); path.lineTo(arrowRight, 199f); path.lineTo(arrowRight - 5f, 204f)
        c.drawPath(path, line)
    }

    /** A plain, smooth heart about 12 units wide, centered on ([x], [y]). */
    private fun drawHeart(c: Canvas, x: Float, y: Float) {
        path.reset()
        path.moveTo(x, y + 5.5f)
        path.cubicTo(x - 9f, y - 0.5f, x - 5.5f, y - 7.5f, x, y - 3f)
        path.cubicTo(x + 5.5f, y - 7.5f, x + 9f, y - 0.5f, x, y + 5.5f)
        path.close()
        fill.style = Paint.Style.FILL
        fill.color = HEART
        c.drawPath(path, fill)
    }

    // ---------------------------------------------------------------- touch

    private fun designX(x: Float): Float = x / scale - driftX

    private fun designY(y: Float): Float = y / scale - driftY - offY

    private fun targetAt(x: Float, y: Float): Target? {
        if (!computeLayout()) return null
        val dx = designX(x)
        val dy = designY(y)
        val mid = rightX + sideW / 2f
        return when {
            homeMode && cancelVisible && dx in (margin + 8f)..(margin + 76f) && dy in 184f..214f -> Target.CANCEL
            dx in (mid - 42f)..(mid - 14f) && dy in 131f..163f -> Target.PREVIOUS
            dx in (mid - 20f)..(mid + 20f) && dy in 127f..167f -> Target.PLAY_PAUSE
            dx in (mid + 14f)..(mid + 42f) && dy in 131f..163f -> Target.NEXT
            dx in margin..(designW - margin) && dy in 178f..220f -> Target.BAR
            dx in margin..(margin + sideW) && dy in 106f..166f -> Target.TRIP
            dx in (cx - 40f)..(cx + 40f) && dy in 128f..148f -> Target.ODOMETER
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
                if (pressed == Target.TRIP || pressed == Target.ODOMETER || (homeMode && pressed == null)) {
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
                    val media = target == Target.PREVIOUS || target == Target.PLAY_PAUSE || target == Target.NEXT
                    if (media && !controlsEnabled) {
                        onLockedControlTap?.invoke()
                    } else when (target) {
                        Target.PREVIOUS -> onPrevious?.invoke()
                        Target.PLAY_PAUSE -> onPlayPause?.invoke()
                        Target.NEXT -> onNext?.invoke()
                        Target.BAR -> if (!homeMode || actionVisible) onOpenAndroidAuto?.invoke()
                        Target.CANCEL -> onCancel?.invoke()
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
        val HEART = 0xFFE5484D.toInt()
    }
}
