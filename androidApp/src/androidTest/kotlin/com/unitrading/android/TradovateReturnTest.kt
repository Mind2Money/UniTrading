package com.unitrading.android

import org.junit.Assert.assertEquals
import org.junit.Test

class TradovateReturnTest {
    @Test fun waitsFiveSecondsEvenWhenTheBrowserKeepsFocus() {
        assertEquals(5, loginReturnSeconds(0, true))
        assertEquals(5, loginReturnSeconds(999, true))
        assertEquals(4, loginReturnSeconds(1_000, true))
        assertEquals(4, loginReturnSeconds(1_500, true))
        assertEquals(1, loginReturnSeconds(4_999, true))
        assertEquals(0, loginReturnSeconds(5_000, true))
    }

    @Test fun waitsForSystemDialogUntilFocusReturnsOrTimeout() {
        assertEquals(5, loginReturnSeconds(0, false))
        assertEquals(1, loginReturnSeconds(4_999, false))
        assertEquals(55, loginReturnSeconds(5_000, false))
        assertEquals(0, loginReturnSeconds(7_000, true))
        assertEquals(1, loginReturnSeconds(59_999, false))
        assertEquals(0, loginReturnSeconds(60_000, false))
        assertEquals(0, loginReturnSeconds(60_250, false))
    }
}
