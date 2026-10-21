package dev.mediaremote.media

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal data class ExpectedTrack(val videoId: String, val title: String, val artist: String, val durationMs: Long)

internal fun expectedTrackConflicts(expected: ExpectedTrack, actual: MediaSnapshot): Boolean =
    actual.available && actual.title.isNotBlank() && actual.artist.isNotBlank() &&
        (!expected.title.trim().equals(actual.title.trim(), ignoreCase = true) ||
            !expected.artist.trim().equals(actual.artist.trim(), ignoreCase = true))

/** Exact-ID catalog evidence must agree on title, artist and duration, including recording variants. */
internal fun expectedTrackMatches(expected: ExpectedTrack, actual: MediaSnapshot): Boolean {
    fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    return actual.available && expected.title.isNotBlank() && expected.artist.isNotBlank() &&
        actual.title.isNotBlank() && actual.artist.isNotBlank() &&
        normalized(expected.title) == normalized(actual.title) &&
        normalized(expected.artist) == normalized(actual.artist) &&
        expected.durationMs > 0L && actual.durationMs > 0L &&
        abs(expected.durationMs - actual.durationMs) <= 2_500L
}
