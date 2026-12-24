package dev.mediaremote.dial

import org.junit.Assert.*
import org.junit.Test

class RqEndMonitorTest {
    private val monitor = RqEndMonitor()

    @Test fun preparesOnceAndFollowsQueueChanges() {
        assertNull(monitor.update("b", true, 100000, 79999).prefetch)
        assertEquals("b", monitor.update("b", true, 100000, 80000).prefetch)
        assertNull(monitor.update("b", true, 100000, 90000).prefetch)
        assertEquals("c", monitor.update("c", true, 100000, 95000).prefetch)
    }

    @Test fun avoidsPollingWhenPausedUnknownOrAtQueueEnd() {
        val idle = RqEndMonitor.Plan(null, false)
        assertEquals(idle, monitor.update("b", false, 100000, 99999))
        assertEquals(idle, monitor.update("b", true, 0, 0))
        assertEquals(idle, monitor.update(null, true, 100000, 99999))
    }

    @Test fun boundsPollingAndRearmsAfterSeek() {
        assertFalse(monitor.update("b", true, 100000, 98799).poll)
        assertTrue(monitor.update("b", true, 100000, 98800).poll)
        repeat(21) { assertTrue(monitor.update("b", true, 100000, 100000).poll) }
        assertFalse(monitor.update("b", true, 100000, 100000).poll)
        assertFalse(monitor.update("b", true, 100000, 90000).poll)
        assertTrue(monitor.update("b", true, 100000, 99000).poll)
    }
}
