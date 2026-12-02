package io.github.tinmachine.eidolon

import android.app.usage.UsageEvents.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TermuxServiceHistoryTest {
    private val pkg = "com.termux"
    private val service = "com.termux.app.TermuxService"

    @Test fun reportsTermuxServiceTransitionsOnly() {
        val start = latestTermuxServiceTransition(null, Event.FOREGROUND_SERVICE_START, pkg, service, 10)
        assertEquals(ServiceTransition(true, 10), start)
        assertEquals(start, latestTermuxServiceTransition(start, Event.FOREGROUND_SERVICE_STOP, pkg, "com.termux.app.RunCommandService", 20))
        assertEquals(start, latestTermuxServiceTransition(start, Event.FOREGROUND_SERVICE_STOP, "other.package", service, 30))
        assertEquals(start, latestTermuxServiceTransition(start, Event.ACTIVITY_STOPPED, pkg, service, 40))
        assertEquals(ServiceTransition(false, 50), latestTermuxServiceTransition(start, Event.FOREGROUND_SERVICE_STOP, pkg, service, 50))
    }

    @Test fun bootBoundariesInvalidateOldRecords() {
        val start = ServiceTransition(true, 10)
        assertNull(latestTermuxServiceTransition(start, Event.DEVICE_SHUTDOWN, "android", null, 20))
        assertNull(latestTermuxServiceTransition(start, Event.DEVICE_STARTUP, "android", null, 30))
    }
}
