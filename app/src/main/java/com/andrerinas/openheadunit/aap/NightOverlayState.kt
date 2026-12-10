package com.andrerinas.openheadunit.aap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.andrerinas.openheadunit.aap.protocol.proto.MediaPlayback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Small, session-owned display state; independent of media notification preferences. */
class NightOverlayState {
    enum class NavigationIcon {
        DEPART,
        STRAIGHT,
        TURN_SLIGHT_LEFT,
        TURN_LEFT,
        TURN_SHARP_LEFT,
        U_TURN_LEFT,
        RAMP_LEFT,
        FORK_LEFT,
        MERGE,
        ROUNDABOUT,
        TURN_SLIGHT_RIGHT,
        TURN_RIGHT,
        TURN_SHARP_RIGHT,
        U_TURN_RIGHT,
        RAMP_RIGHT,
        FORK_RIGHT,
        FERRY_BOAT,
        FERRY_TRAIN,
        DESTINATION
    }

    data class Navigation(
        val maneuver: String,
        val distanceMeters: Int?,
        val timeToManeuverSeconds: Int?,
        val road: String? = null,
        val details: String? = null,
        val icon: NavigationIcon? = null,
    )
    data class Content(
        val navigation: Navigation? = null,
        val title: String = "",
        val artist: String = "",
        val isPlaying: Boolean? = null,
        /** The phone's cover, already shrunk to thumbnail size. Only the standby screen draws it. */
        val art: Bitmap? = null
    )

    private var owner: AaPresentationSession? = null
    private var artKey = 0
    private val mutableContent = MutableStateFlow(Content())
    val content = mutableContent.asStateFlow()

    @Synchronized
    fun begin(session: AaPresentationSession) {
        owner = session
        artKey = 0
        mutableContent.value = Content()
    }

    @Synchronized
    fun metadata(session: AaPresentationSession, metadata: MediaPlayback.MediaMetaData) {
        if (owner !== session || !session.isActive) return
        val raw = if (metadata.hasAlbumArt()) metadata.albumArt.toByteArray() else null
        val key = raw?.contentHashCode() ?: 0
        // The same cover arrives with every metadata message; decode it once.
        val art = when {
            raw == null || raw.isEmpty() -> null
            key == artKey -> mutableContent.value.art
            else -> decodeArt(raw)
        }
        artKey = key
        mutableContent.value = mutableContent.value.copy(
            title = metadata.song.trim(),
            artist = metadata.artist.trim(),
            art = art
        )
    }

    /** A thumbnail is all the standby card shows, so a large cover is read at a fraction of its size. */
    private fun decodeArt(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= ART_TARGET_PX && bounds.outHeight / (sample * 2) >= ART_TARGET_PX) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (e: Exception) {
        null
    }

    @Synchronized
    fun playback(session: AaPresentationSession, status: MediaPlayback.MediaPlaybackStatus) {
        if (owner !== session || !session.isActive || !status.hasState()) return
        mutableContent.value = mutableContent.value.copy(
            isPlaying = status.state == MediaPlayback.MediaPlaybackStatus.State.PLAYING
        )
    }

    @Synchronized
    fun navigation(session: AaPresentationSession, navigation: Navigation?) {
        if (owner !== session || !session.isActive) return
        mutableContent.value = mutableContent.value.copy(navigation = navigation)
    }

    @Synchronized
    fun close(session: AaPresentationSession) {
        if (owner !== session) return
        owner = null
        artKey = 0
        mutableContent.value = Content()
    }

    private companion object {
        const val ART_TARGET_PX = 256
    }
}
