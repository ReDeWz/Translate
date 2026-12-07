package com.curtaintranslator.desktop.win32

import com.sun.jna.LastErrorException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Win32ErrorsTest {
    private var now = 0L
    private var code = 0
    private val logs = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val win32 = Win32ErrorLog(
        log = { logs += it },
        error = { stage, e -> errors += "$stage ${e.javaClass.simpleName}" },
        nowMs = { now },
        lastError = { code },
        clearLastError = { code = 0 },
    )

    @Test fun failedCallLogsItsErrorCodeAtMostOncePerMinutePerCallName() {
        val seen = mutableListOf<Int>()
        code = 5
        assertFalse(win32.call("SetWindowPos", { !it }, { seen += it }) { false })
        win32.call("SetWindowPos", { !it }, { seen += it }) { false }
        now = 59_999
        win32.call("SetWindowPos", { !it }, { seen += it }) { false }
        win32.call("RegisterHotKey", { !it }) { false }
        now = 60_000
        code = 1400
        win32.call("SetWindowPos", { !it }, { seen += it }) { false }
        assertTrue(win32.call("SetWindowPos", { !it }, { seen += it }) { true }) // Success never logs.
        assertEquals(listOf(
            "event=win32_error call=SetWindowPos code=5",
            "event=win32_error call=RegisterHotKey code=5",
            "event=win32_error call=SetWindowPos code=1400",
        ), logs)
        // A suppressed log line still hands the code to the caller.
        assertEquals(listOf(5, 5, 5, 1400), seen)
    }

    @Test fun lastErrorExceptionIsLoggedWithItsCodeAndRethrown() {
        val thrown = assertFailsWith<LastErrorException> {
            win32.call<Boolean>("GetMessage", { false }) { throw LastErrorException(1400) }
        }
        assertEquals(1400, thrown.errorCode)
        assertEquals(listOf("event=win32_error call=GetMessage code=1400"), logs)
    }

    @Test fun zeroResultIsAFailureOnlyWhenTheClearedLastErrorWasSet() {
        code = 87 // Left over from an unrelated earlier call.
        assertEquals(0, win32.callZeroAmbiguous("SetWindowLong") { 0 }) // Previous style was 0.
        assertEquals(0x80, win32.callZeroAmbiguous("SetWindowLong") { code = 5; 0x80 })
        assertTrue(logs.isEmpty(), logs.toString())
        assertEquals(0, win32.callZeroAmbiguous("SetWindowLong") { code = 1400; 0 })
        assertEquals(listOf("event=win32_error call=SetWindowLong code=1400"), logs)
    }

    @Test fun bindingExceptionsAreLoggedByStageAndRateLimited() {
        win32.exception("overlay_style", UnsatisfiedLinkError())
        win32.exception("overlay_style", UnsatisfiedLinkError())
        now = 60_000
        win32.exception("overlay_style", IllegalStateException())
        assertEquals(listOf("overlay_style UnsatisfiedLinkError", "overlay_style IllegalStateException"), errors)
    }
}
