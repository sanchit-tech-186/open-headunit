package com.andrerinas.openheadunit.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * The last song the phone played over Android Auto, with its cover, so the home screen can show it
 * while nothing is connected. Written from the standby screen; read by the home screen.
 */
object LastPlayedStore {

    data class Track(val title: String, val artist: String, val art: Bitmap?)

    private const val PREFS = "last_played"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val ART_FILE = "last_played_art.jpg"

    private var cached: Track? = null

    @Synchronized
    fun save(context: Context, title: String, artist: String, art: Bitmap?) {
        if (title.isBlank()) return
        val old = cached
        if (old != null && old.title == title && old.artist == artist && old.art === art) return
        cached = Track(title, artist, art)
        try {
            val app = context.applicationContext
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TITLE, title)
                .putString(KEY_ARTIST, artist)
                .apply()
            val file = File(app.filesDir, ART_FILE)
            if (art != null) {
                file.outputStream().use { art.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            } else if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            // The home screen simply shows nothing, as it did before the first ride.
        }
    }

    @Synchronized
    fun load(context: Context): Track {
        cached?.let { return it }
        val track = try {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val file = File(app.filesDir, ART_FILE)
            Track(
                prefs.getString(KEY_TITLE, "") ?: "",
                prefs.getString(KEY_ARTIST, "") ?: "",
                if (file.exists()) BitmapFactory.decodeFile(file.absolutePath) else null
            )
        } catch (e: Exception) {
            Track("", "", null)
        }
        cached = track
        return track
    }
}
