package dev.mediaremote.media

import android.content.Context

/**
 * Persists the last YouTube video identity that MediaRemote could prove.
 *
 * YouTube Music exposes title / artist / duration more reliably than the 11-character video id.
 * Keeping the id bound to that signature lets a later snapshot restore it and, just as importantly,
 * lets us reject an old MediaSession id that survives into the next track.
 */
internal object YouTubeMediaIdentityStore {
    // Discard identities written by the former any-transition acceptance rule.
    private const val PREFS = "youtube_media_identity_verified_v2"
    private const val KEY_VIDEO_ID = "video_id"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val KEY_DURATION_MS = "duration_ms"
    private const val DURATION_TOLERANCE_MS = 2_000L

    fun rememberResolved(
        context: Context,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ) {
        if (videoId.isBlank()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VIDEO_ID, videoId)
            .putString(KEY_TITLE, normalize(title))
            .putString(KEY_ARTIST, normalize(artist))
            .putLong(KEY_DURATION_MS, durationMs.coerceAtLeast(0L))
            .apply()
    }

    /**
     * Decide whether a raw MediaSession video id can be trusted for the visible track.
     *
     * Once an id has been proven for the current title/artist/duration signature, that binding is
     * authoritative. This prevents a stale MediaSession field from replacing a freshly resolved id.
     * When the visible track signature changes, the previous id is rejected while a genuinely new id
     * is allowed through immediately.
     */
    fun acceptsCandidate(
        context: Context,
        videoId: String,
        title: String,
        artist: String,
        durationMs: Long,
    ): Boolean {
        if (videoId.isBlank()) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedVideoId = prefs.getString(KEY_VIDEO_ID, null) ?: return true

        val storedTitle = prefs.getString(KEY_TITLE, "").orEmpty()
        val storedArtist = prefs.getString(KEY_ARTIST, "").orEmpty()
        val storedDuration = prefs.getLong(KEY_DURATION_MS, 0L)
        if (storedTitle.isBlank() && storedArtist.isBlank()) return true

        val signatureMatches =
            storedTitle == normalize(title) &&
                storedArtist == normalize(artist) &&
                durationMatches(storedDuration, durationMs)

        return if (signatureMatches) {
            videoId == storedVideoId
        } else {
            videoId != storedVideoId
        }
    }

    fun resolve(
        context: Context,
        title: String,
        artist: String,
        durationMs: Long,
    ): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedVideoId = prefs.getString(KEY_VIDEO_ID, null)
        if (!storedVideoId.isNullOrBlank()) {
            val storedTitle = prefs.getString(KEY_TITLE, "").orEmpty()
            val storedArtist = prefs.getString(KEY_ARTIST, "").orEmpty()
            val storedDuration = prefs.getLong(KEY_DURATION_MS, 0L)
            if (
                storedTitle == normalize(title) &&
                storedArtist == normalize(artist) &&
                durationMatches(storedDuration, durationMs)
            ) {
                return storedVideoId
            }
        }

        return null
    }

    private fun durationMatches(stored: Long, current: Long): Boolean {
        if (stored <= 0L || current <= 0L) return true
        return kotlin.math.abs(stored - current) <= DURATION_TOLERANCE_MS
    }

    private fun normalize(value: String): String = value.trim().lowercase()
}
