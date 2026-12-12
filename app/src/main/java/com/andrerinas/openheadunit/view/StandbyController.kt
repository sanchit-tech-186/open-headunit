package com.andrerinas.openheadunit.view

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.NightOverlayState
import com.andrerinas.openheadunit.location.DistanceTracker
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.ToastUtils
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Decides when the standby screen covers Android Auto and keeps it fed.
 *
 * It shows while the phone is connected and nothing is navigating, and steps aside the moment a
 * route starts or a call rings. A tap on its Android Auto bar lets the person through; a small
 * Standby chip then brings it back. It owns a GPS listener for the whole time the projection is in
 * front, so the dial and odometer work whatever the "use GPS for navigation" setting says, and it
 * never feeds the location the app shares with the phone.
 */
class StandbyController(
    private val activity: Activity,
    private val lifecycleOwner: LifecycleOwner,
    private val container: FrameLayout,
    private val sendKey: (Int) -> Unit,
    private val isCallActive: () -> Boolean,
    private val isSuppressed: () -> Boolean,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val overlay = StandbyClusterOverlay(activity)
    private val chip = TextView(activity)

    private var navigating = false
    private var callActive = false
    private var peeking = false
    private var sessionOff = false
    private var showing = false
    private var showPending = false
    private var resumed = false

    private var speedKmh: Int? = null
    private var lastFixAtMs = 0L
    private var lastTouchAtMs = 0L
    private var lastReason: String? = null

    private val showRunnable = Runnable {
        showPending = false
        if (eligible()) setShowing(true)
    }

    private val tick = object : Runnable {
        override fun run() {
            val call = isCallActive()
            if (call != callActive) {
                callActive = call
                // A call or the end of one is a fresh start, never an old peek.
                if (call) peeking = false
                evaluate()
            }
            if (lastFixAtMs != 0L && SystemClock.elapsedRealtime() - lastFixAtMs > FIX_STALE_MS) speedKmh = null
            // A peek at Android Auto ends by itself once nobody has touched the screen for a while.
            if (peeking && SystemClock.elapsedRealtime() - lastTouchAtMs > PEEK_IDLE_MS) {
                peeking = false
            }
            // Cheap, and it catches the night overlay or a locked unit changing without telling us.
            evaluate()
            ensureOnTop()
            pushReadings()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastFixAtMs = SystemClock.elapsedRealtime()
            speedKmh = if (location.hasSpeed()) Math.round(location.speed * 3.6f) else null
            DistanceTracker.onFix(location)
            pushReadings()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun attach() {
        DistanceTracker.init(activity)
        overlay.visibility = View.GONE
        overlay.onPrevious = { sendKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS) }
        overlay.onPlayPause = { sendKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
        overlay.onNext = { sendKey(KeyEvent.KEYCODE_MEDIA_NEXT) }
        overlay.onOpenAndroidAuto = {
            peeking = true
            lastTouchAtMs = SystemClock.elapsedRealtime()
            evaluate()
        }
        overlay.onResetTrip = {
            DistanceTracker.resetTrip()
            pushReadings()
            ToastUtils.showToast(activity, activity.getString(R.string.home_trip_reset), Toast.LENGTH_SHORT)
        }
        overlay.onSetOdometer = { askOdometer() }
        container.addView(
            overlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        chip.apply {
            text = activity.getString(R.string.standby_chip)
            setTextColor(0xFFA8C7FA.toInt())
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xFF1C2A44.toInt())
                setStroke(dp(1), 0xFF2B3B5C.toInt())
            }
            visibility = View.GONE
            setOnClickListener {
                peeking = false
                evaluate()
                // The person asked for it, so it does not wait out the usual few seconds.
                if (eligible()) setShowing(true)
            }
            setOnLongClickListener {
                sessionOff = true
                evaluate()
                ToastUtils.showToast(activity, activity.getString(R.string.standby_off_for_session), Toast.LENGTH_LONG)
                true
            }
        }
        container.addView(
            chip,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(8) }
        )

        lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                App.provide(activity).nightOverlayState.content.collect(::onContent)
            }
        }
    }

    fun detach() {
        handler.removeCallbacksAndMessages(null)
        stopGps()
        DistanceTracker.flush()
    }

    fun onResume() {
        resumed = true
        startGps()
        handler.removeCallbacks(tick)
        handler.post(tick)
        evaluate()
    }

    fun onPause() {
        resumed = false
        handler.removeCallbacks(tick)
        stopGps()
        DistanceTracker.flush()
    }

    /** Keeps both views above whatever the projection added after them. */
    fun raise() {
        if (overlay.visibility == View.VISIBLE) overlay.bringToFront()
        if (chip.visibility == View.VISIBLE) chip.bringToFront()
    }

    /**
     * Takes a touch when the standby screen is up, or when it lands on the chip. Anything else goes
     * to Android Auto as usual.
     */
    fun handleTouch(ev: MotionEvent): Boolean {
        lastTouchAtMs = SystemClock.elapsedRealtime()
        val target: View = when {
            overlay.visibility == View.VISIBLE -> overlay
            chip.visibility == View.VISIBLE && insideChip(ev) -> chip
            else -> return false
        }
        val origin = IntArray(2)
        target.getLocationInWindow(origin)
        ev.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
        target.dispatchTouchEvent(ev)
        ev.offsetLocation(origin[0].toFloat(), origin[1].toFloat())
        return true
    }

    private fun insideChip(ev: MotionEvent): Boolean {
        // A chip touch that started on the chip keeps going to the chip until it ends.
        if (ev.actionMasked != MotionEvent.ACTION_DOWN) return chipTouchActive
        val origin = IntArray(2)
        chip.getLocationInWindow(origin)
        val inside = ev.x >= origin[0] && ev.x <= origin[0] + chip.width &&
            ev.y >= origin[1] && ev.y <= origin[1] + chip.height
        chipTouchActive = inside
        return inside
    }

    private var chipTouchActive = false

    // ---------------------------------------------------------------- state

    private fun onContent(content: NightOverlayState.Content) {
        val nowNavigating = content.navigation != null
        // A route starting ends any peek; the standby screen comes back on its own once it ends.
        if (nowNavigating && !navigating) peeking = false
        navigating = nowNavigating
        overlay.setMedia(content.title, content.artist, content.art, content.isPlaying)
        // Kept for the home screen, which shows it while nothing is connected.
        com.andrerinas.openheadunit.utils.LastPlayedStore.save(activity, content.title, content.artist, content.art)
        evaluate()
    }

    private fun enabled(): Boolean = try {
        App.provide(activity).settings.standbyEnabled
    } catch (e: Exception) {
        true
    }

    private fun blockReason(): String? = when {
        !resumed -> "the projection is not in front"
        !enabled() -> "standby is switched off"
        sessionOff -> "standby is off until the next connection"
        navigating -> "Maps is navigating"
        callActive -> "a call is on"
        peeking -> "Android Auto is being used"
        isSuppressed() -> "the night overlay or a locked unit is up"
        else -> null
    }

    private fun eligible(): Boolean = blockReason() == null

    private fun evaluate() {
        val reason = blockReason()
        if (reason != lastReason) {
            lastReason = reason
            AppLog.i("StandbyController: " + (reason?.let { "held back, because $it" } ?: "free to show"))
        }
        if (reason == null) {
            if (!showing && !showPending) {
                showPending = true
                handler.postDelayed(showRunnable, SHOW_DELAY_MS)
            }
        } else {
            handler.removeCallbacks(showRunnable)
            showPending = false
            setShowing(false)
        }
        updateChip()
    }

    private fun setShowing(value: Boolean) {
        showing = value
        overlay.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            pushReadings()
            overlay.bringToFront()
        }
        updateChip()
    }

    /**
     * The projection can add its video surface after us, which would hide the standby screen behind
     * Android Auto while it still takes the touches. Put ours back on top, with the night overlay
     * and the dimmer above it as they were.
     */
    private fun ensureOnTop() {
        val mine = if (showing) overlay else if (chip.visibility == View.VISIBLE) chip else return
        var lastForeign = -1
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v === overlay || v === chip || v is ProjectionDimmerView || v is NightProjectionOverlay) continue
            lastForeign = i
        }
        if (container.indexOfChild(mine) > lastForeign) return
        if (showing) overlay.bringToFront()
        if (chip.visibility == View.VISIBLE) chip.bringToFront()
        val night = ArrayList<View>()
        val dimmers = ArrayList<View>()
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i)
            if (v is NightProjectionOverlay) night.add(v)
            if (v is ProjectionDimmerView) dimmers.add(v)
        }
        night.forEach { it.bringToFront() }
        dimmers.forEach { it.bringToFront() }
    }

    private fun updateChip() {
        val wanted = resumed && enabled() && !sessionOff && peeking && !navigating && !callActive && !isSuppressed()
        chip.visibility = if (wanted) View.VISIBLE else View.GONE
        if (wanted) chip.bringToFront()
    }

    private fun pushReadings() {
        overlay.setReadings(
            speedKmh,
            DistanceTracker.odometerKm(),
            DistanceTracker.tripKm(),
            DistanceTracker.rideTimeMs()
        )
    }

    // ---------------------------------------------------------------- GPS

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.i("StandbyController: no location permission, so no speed or distance")
            return
        }
        val manager = activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        try {
            manager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, locationListener, Looper.getMainLooper()
            )
        } catch (e: Exception) {
            AppLog.w("StandbyController: could not start GPS: ${e.message}")
        }
    }

    private fun stopGps() {
        try {
            (activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(locationListener)
        } catch (e: Exception) {
            AppLog.w("StandbyController: could not stop GPS: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- odometer

    private fun askOdometer() {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.1f", DistanceTracker.odometerKm()))
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.standby_set_odometer)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val km = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (km != null) {
                    DistanceTracker.setOdometerKm(km)
                    pushReadings()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private companion object {
        const val SHOW_DELAY_MS = 3_000L
        const val TICK_MS = 1_000L
        const val GPS_INTERVAL_MS = 1_000L
        const val FIX_STALE_MS = 5_000L
        const val PEEK_IDLE_MS = 15_000L
    }
}
