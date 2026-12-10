package com.andrerinas.openheadunit.location

import android.content.Context
import android.content.SharedPreferences
import android.location.Location

/**
 * Counts the distance travelled and keeps the odometer and trip A across restarts.
 *
 * Fed from two places, never both at once: [LocationHolder.update] while a projection session
 * runs, and the home screen's own GPS listener while the unit sits in standby.
 *
 * Distance comes from the speed the GPS reports times the time between fixes, not from the
 * distance between positions. Two position sources (the unit's own GPS and the phone's) can
 * alternate, and their small offset would otherwise be counted as movement on every switch.
 * Kept out of Settings on purpose: it is written often and must never throw before first unlock.
 */
object DistanceTracker {

    private const val PREFS = "distance_tracker"
    private const val KEY_ODO = "odometer-m"
    private const val KEY_TRIP = "trip-a-m"
    private const val KEY_TRIP_MOVING = "trip-a-moving-ms"

    private const val MAX_ACCURACY_M = 30f
    private const val MAX_GAP_MS = 60_000L
    private const val MAX_SPEED_MS = 70f          // 252 km/h: anything faster is a bad fix
    private const val MIN_MOVING_SPEED_MS = 1.0f  // under ~3.6 km/h is a parked unit's drift
    private const val MIN_STEP_M = 5.0            // fallback when a fix has no speed
    private const val SAVE_EVERY_M = 100.0

    private val lock = Any()
    private var prefs: SharedPreferences? = null
    private var odometerM = 0.0
    private var tripM = 0.0
    private var tripMovingMs = 0L
    private var unsavedM = 0.0
    private var lastFix: Location? = null

    /** Safe to call any number of times. Distance counted before the first call is kept. */
    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val stored = try {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            } catch (e: Exception) {
                return
            }
            prefs = stored
            odometerM += Double.fromBits(stored.getLong(KEY_ODO, 0.0.toRawBits()))
            tripM += Double.fromBits(stored.getLong(KEY_TRIP, 0.0.toRawBits()))
            tripMovingMs += stored.getLong(KEY_TRIP_MOVING, 0L)
            saveLocked()
        }
    }

    fun onFix(location: Location?) {
        if (location == null) return
        synchronized(lock) {
            if (location.hasAccuracy() && location.accuracy > MAX_ACCURACY_M) return
            val previous = lastFix
            lastFix = location
            if (previous == null) return
            val dtMs = location.time - previous.time
            if (dtMs <= 0L || dtMs > MAX_GAP_MS) return
            val seconds = dtMs / 1000.0
            val meters = if (previous.hasSpeed() && location.hasSpeed()) {
                val v = (previous.speed + location.speed) / 2f
                if (v < MIN_MOVING_SPEED_MS) 0.0 else v * seconds
            } else {
                val d = previous.distanceTo(location).toDouble()
                if (d < MIN_STEP_M) 0.0 else d
            }
            if (meters <= 0.0 || meters / seconds > MAX_SPEED_MS) return
            odometerM += meters
            tripM += meters
            tripMovingMs += dtMs
            unsavedM += meters
            if (unsavedM >= SAVE_EVERY_M) saveLocked()
        }
    }

    fun odometerKm(): Double = synchronized(lock) { odometerM / 1000.0 }

    fun tripKm(): Double = synchronized(lock) { tripM / 1000.0 }

    /** Time spent moving since the last trip reset, the standby screen's Ride time. */
    fun rideTimeMs(): Long = synchronized(lock) { tripMovingMs }

    fun resetTrip() {
        synchronized(lock) {
            tripM = 0.0
            tripMovingMs = 0L
            saveLocked()
        }
    }

    /** Set the odometer to what the bike's own dash shows. */
    fun setOdometerKm(km: Double) {
        synchronized(lock) {
            odometerM = km.coerceAtLeast(0.0) * 1000.0
            saveLocked()
        }
    }

    /** Writes what is counted but not yet saved. Called when the home screen pauses. */
    fun flush() {
        synchronized(lock) { saveLocked() }
    }

    private fun saveLocked() {
        unsavedM = 0.0
        prefs?.edit()
            ?.putLong(KEY_ODO, odometerM.toRawBits())
            ?.putLong(KEY_TRIP, tripM.toRawBits())
            ?.putLong(KEY_TRIP_MOVING, tripMovingMs)
            ?.apply()
    }
}
