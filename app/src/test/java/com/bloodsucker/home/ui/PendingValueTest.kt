package com.bloodsucker.home.ui

import org.junit.Assert.*
import org.junit.Test

class PendingValueTest {
    @Test fun matchingReportDoesNotRequireWarning() {
        val request = PendingValue(true, 8_000L)
        assertFalse(request.unconfirmed(true))
        assertTrue(request.unconfirmed(false))
        assertTrue(request.unconfirmed(null))
    }
    @Test fun latestRequestHasItsOwnDeadlineAndExpectedValue() {
        val old = PendingValue(10, 8_000L)
        val latest = PendingValue(70, 9_000L)
        assertEquals(9_000L, latest.deadline)
        assertTrue(latest.unconfirmed(old.value))
        assertFalse(latest.unconfirmed(70))
    }
}
