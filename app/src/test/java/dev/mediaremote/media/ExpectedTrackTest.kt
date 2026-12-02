package dev.mediaremote.media

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ExpectedTrackTest {
    private val expected = ExpectedTrack("VxHTOxrKDUQ", "Centro", "MIEL", 219_000)
    private val playing = MediaSnapshot(available = true, title = "Centro", artist = "MIEL", durationMs = 219_020)

    @Test fun alreadyPlayingCorrectNextTrackNeedsNoFurtherTransition() {
        assertTrue(expectedTrackMatches(expected, playing))
        assertFalse(expectedTrackConflicts(expected, playing))
    }

    @Test fun previousTrackReturningCannotConfirmRequestedVideo() {
        val requested = ExpectedTrack("q1QWjrz6TvQ", "Jamaica", "Van She", 275_000)
        assertFalse(expectedTrackMatches(requested, playing.copy(title = "Fall Harder (Single Mix)", artist = "Skylar Spence")))
    }

    @Test fun sameTitleOtherArtistAndLiveVersionAreRejected() {
        assertFalse(expectedTrackMatches(expected, playing.copy(artist = "Other Artist")))
        assertFalse(expectedTrackMatches(expected, playing.copy(title = "Centro (en vivo)")))
        assertFalse(expectedTrackMatches(expected, playing.copy(durationMs = 250_000)))
    }

    @Test fun missingAndStaleDurationDoNotTriggerRedispatchForCorrectMetadata() {
        assertFalse(expectedTrackMatches(expected, playing.copy(durationMs = 0)))
        assertFalse(expectedTrackConflicts(expected, playing.copy(durationMs = 0)))
        assertFalse(expectedTrackConflicts(expected, playing.copy(durationMs = 300_000)))
        assertFalse(expectedTrackMatches(expected, playing.copy(available = false)))
        assertFalse(expectedTrackMatches(expected, playing.copy(artist = "")))
    }

    @Test fun parsesOnlyRequestedExactVideoAndNotOtherQueueRows() {
        val response = JSONObject("""{"contents":[
          {"playlistPanelVideoRenderer":{"videoId":"other","title":{"runs":[{"text":"Centro"}]}}},
          {"playlistPanelVideoRenderer":{"videoId":"VxHTOxrKDUQ","title":{"runs":[{"text":"Centro"}]},
            "shortBylineText":{"runs":[{"text":"MIEL"}]},"lengthText":{"runs":[{"text":"3:39"}]}}}
        ]}""")
        assertEquals(expected, YouTubeMusicTrackResolver.expectedTrackFromResponse(response, expected.videoId))
        assertNull(YouTubeMusicTrackResolver.expectedTrackFromResponse(response, "unavailable"))
    }

    @Test fun incompleteResponseIsNotEvidence() {
        val response = JSONObject("""{"playlistPanelVideoRenderer":{"videoId":"VxHTOxrKDUQ",
          "title":{"simpleText":"Centro"},"lengthText":{"simpleText":"3:39"}}}""")
        assertNull(YouTubeMusicTrackResolver.expectedTrackFromResponse(response, expected.videoId))
    }
}
