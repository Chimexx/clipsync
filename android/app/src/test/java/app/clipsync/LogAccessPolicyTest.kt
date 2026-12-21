package app.clipsync

import app.clipsync.LogAccessPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogAccessPolicyTest {
    private val healthy = LogAccessPolicy.State(
        sdk = 35, granted = true, alive = true, approved = true, ageMs = 3_600_000, onTop = false, canPrompt = true,
    )
    private fun check(want: Action, s: LogAccessPolicy.State) = assertEquals(want, LogAccessPolicy.decide(s))

    /** The original bug: the 15-minute watchdog killed a working reader and could not get access back. */
    @Test fun workingReaderIsNeverReplaced() {
        check(Action.NONE, healthy)
        check(Action.NONE, healthy.copy(onTop = true))
        check(Action.NONE, healthy.copy(force = true, onTop = true))
    }

    @Test fun neverConnectsFromTheBackgroundOnAndroid13() {
        val dead = healthy.copy(alive = false, approved = false)
        check(Action.PROMPT, dead)
        check(Action.NONE, dead.copy(canPrompt = false))
        check(Action.NONE, dead.copy(canPrompt = false, force = true))
    }

    @Test fun startsWhenOnTop() {
        check(Action.START, healthy.copy(alive = false, approved = false, onTop = true))
        val pending = healthy.copy(approved = false, onTop = true, ageMs = 5_000)
        check(Action.NONE, pending)
        check(Action.START, pending.copy(force = true))
        check(Action.START, pending.copy(ageMs = 70_000))
    }

    @Test fun freshReaderGetsTimeToProveItself() {
        check(Action.NONE, healthy.copy(approved = false, ageMs = 5_000))
        check(Action.PROMPT, healthy.copy(approved = false, ageMs = 30_000))
    }

    @Test fun olderAndroidJustRestarts() {
        check(Action.START, healthy.copy(sdk = 31, alive = false, approved = false))
        check(Action.NONE, healthy.copy(sdk = 31, approved = false))
    }

    @Test fun withoutPermissionNothingHappens() {
        check(Action.NONE, healthy.copy(granted = false, alive = false, approved = false, onTop = true))
    }

    @Test fun lines() {
        val deny = "E/ClipboardService( 1512): Denying clipboard access to app.clipsync, application is not in focus nor is it a system service for user 0"
        assertTrue(LogLines.provesAccess(deny))
        assertTrue(LogLines.isDenial(deny, "app.clipsync"))
        assertFalse(LogLines.isDenial(deny.replace("app.clipsync", "app.clipsync2"), "app.clipsync"))
        assertFalse(LogLines.isDenial(deny.replace("app.clipsync", "com.other"), "app.clipsync"))
        assertFalse(LogLines.provesAccess("--------- beginning of system"))
        assertFalse(LogLines.provesAccess("I/ClipSync( 99): watcher started"))
        assertFalse(LogLines.provesAccess(""))
    }
}
