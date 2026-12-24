package dev.mediaremote.dial

/** Only requests metadata and fresh observations. A clock alone never authorizes a skip. */
internal class RqEndMonitor {
    data class Plan(val prefetch: String?, val poll: Boolean)

    private var prepared: String? = null
    private var polls = 0

    fun update(nextId: String?, playing: Boolean, durationMs: Long, positionMs: Long): Plan {
        val remaining = durationMs - positionMs
        if (nextId == null || durationMs <= 0 || positionMs < 0 || remaining !in 0L..20_000L) {
            prepared = null
            polls = 0
            return Plan(null, false)
        }
        if (!playing) return Plan(null, false)
        val changed = prepared != nextId
        prepared = nextId
        if (changed || remaining > 1_200L) polls = 0
        // Bound extra reads even when the player stays at duration indefinitely.
        val poll = remaining <= 1_200L && polls < 22
        if (poll) polls++
        return Plan(nextId.takeIf { changed }, poll)
    }
}
