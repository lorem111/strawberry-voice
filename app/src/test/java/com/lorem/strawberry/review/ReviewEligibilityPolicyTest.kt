package com.lorem.strawberry.review

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewEligibilityPolicyTest {

    private val now = 1_800_000_000_000L

    @Test
    fun `casual day-1 user is not prompted too early`() {
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 5,
                distinctActiveDays = 1,
                sessionSuccessfulTurns = 5,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `returning day-2 user is prompted after 2 clean turns in current session`() {
        assertTrue(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 4,
                distinctActiveDays = 2,
                sessionSuccessfulTurns = 2,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `returning day-2 user waits for second clean turn in current session`() {
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 5,
                distinctActiveDays = 2,
                sessionSuccessfulTurns = 1,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `power day-1 user becomes eligible at 8 total turns and 3 session turns`() {
        assertTrue(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 8,
                distinctActiveDays = 1,
                sessionSuccessfulTurns = 3,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `session error suppresses review prompt`() {
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 12,
                distinctActiveDays = 4,
                sessionSuccessfulTurns = 4,
                hadErrorThisSession = true,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `car mode suppresses review prompt for driving safety`() {
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 12,
                distinctActiveDays = 4,
                sessionSuccessfulTurns = 4,
                hadErrorThisSession = false,
                isCarMode = true,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = now
            )
        )
    }

    @Test
    fun `60-day cooldown and lifetime cap of 2 prompts are enforced`() {
        val thirtyDaysAgo = now - (30L * 24 * 60 * 60 * 1000)
        val seventyDaysAgo = now - (70L * 24 * 60 * 60 * 1000)

        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 20,
                distinctActiveDays = 10,
                sessionSuccessfulTurns = 3,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = thirtyDaysAgo,
                promptCount = 1,
                nowMs = now
            )
        )
        assertTrue(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 20,
                distinctActiveDays = 10,
                sessionSuccessfulTurns = 3,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = seventyDaysAgo,
                promptCount = 1,
                nowMs = now
            )
        )
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = 50,
                distinctActiveDays = 30,
                sessionSuccessfulTurns = 5,
                hadErrorThisSession = false,
                isCarMode = false,
                lastPromptMs = seventyDaysAgo,
                promptCount = 2,
                nowMs = now
            )
        )
    }

    @Test
    fun `foreground session boundary resets error and session turns after 30 minutes backgrounded`() {
        val tracker = ReviewSessionTracker()
        assertTrue(tracker.onForegroundSessionStart(now))

        tracker.recordSuccessfulTurn()
        tracker.recordError()
        assertTrue(tracker.hadErrorThisSession)
        assertEquals(1, tracker.sessionSuccessfulTurns)

        // Background for 29m 59s -> same session, error & turns stay intact
        val bgAt = now + 5_000L
        tracker.onBackgrounded(bgAt)
        assertFalse(tracker.onForegroundSessionStart(bgAt + ReviewEligibilityPolicy.SESSION_TIMEOUT_MS - 1L))
        assertTrue(tracker.hadErrorThisSession)
        assertEquals(1, tracker.sessionSuccessfulTurns)

        // Background for exactly 30m -> fresh session resets error & session turn counter
        val bgAt2 = bgAt + ReviewEligibilityPolicy.SESSION_TIMEOUT_MS
        tracker.onBackgrounded(bgAt2)
        assertTrue(tracker.onForegroundSessionStart(bgAt2 + ReviewEligibilityPolicy.SESSION_TIMEOUT_MS))
        assertFalse(tracker.hadErrorThisSession)
        assertEquals(0, tracker.sessionSuccessfulTurns)
    }

    @Test
    fun `repeated foreground start without background does not reset active session`() {
        val tracker = ReviewSessionTracker()
        assertTrue(tracker.onForegroundSessionStart(now))
        tracker.recordSuccessfulTurn()
        tracker.recordError()

        assertFalse(tracker.onForegroundSessionStart(now + ReviewEligibilityPolicy.SESSION_TIMEOUT_MS + 60_000L))
        assertTrue(tracker.hadErrorThisSession)
        assertEquals(1, tracker.sessionSuccessfulTurns)
    }

    @Test
    fun `turns after a session error still count toward lifetime totals while suppressing review until next session`() {
        val tracker = ReviewSessionTracker()
        tracker.onForegroundSessionStart(now)

        var lifetimeTurns = 0
        val distinctDays = 2

        // Error happens early on day 2
        tracker.recordError()

        // User still completes 3 good turns in that same session -> lifetime turns still advance,
        // but review eligibility remains strictly suppressed during this session.
        repeat(3) {
            val snap = tracker.recordSuccessfulTurn()
            lifetimeTurns += 1
            assertTrue(snap.hadErrorThisSession)
            assertEquals(0, snap.sessionSuccessfulTurns)
            assertFalse(
                ReviewEligibilityPolicy.isEligible(
                    totalCompletedTurns = lifetimeTurns,
                    distinctActiveDays = distinctDays,
                    sessionSuccessfulTurns = snap.sessionSuccessfulTurns,
                    hadErrorThisSession = snap.hadErrorThisSession,
                    isCarMode = false,
                    lastPromptMs = 0L,
                    promptCount = 0,
                    nowMs = now + 10_000L
                )
            )
        }
        assertEquals(3, lifetimeTurns)

        // After >= 30m in background, next session starts clean and leverages persisted lifetimeTurns
        val bgAt = now + 60_000L
        tracker.onBackgrounded(bgAt)
        val resumeAt = bgAt + ReviewEligibilityPolicy.SESSION_TIMEOUT_MS
        assertTrue(tracker.onForegroundSessionStart(resumeAt))

        val turn1 = tracker.recordSuccessfulTurn()
        lifetimeTurns += 1 // 4 lifetime turns, 1 session turn -> not yet eligible
        assertFalse(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = lifetimeTurns,
                distinctActiveDays = distinctDays,
                sessionSuccessfulTurns = turn1.sessionSuccessfulTurns,
                hadErrorThisSession = turn1.hadErrorThisSession,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = resumeAt + 5_000L
            )
        )

        val turn2 = tracker.recordSuccessfulTurn()
        lifetimeTurns += 1 // 5 lifetime turns, 2 clean session turns -> eligible!
        assertTrue(
            ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = lifetimeTurns,
                distinctActiveDays = distinctDays,
                sessionSuccessfulTurns = turn2.sessionSuccessfulTurns,
                hadErrorThisSession = turn2.hadErrorThisSession,
                isCarMode = false,
                lastPromptMs = 0L,
                promptCount = 0,
                nowMs = resumeAt + 10_000L
            )
        )
    }
}
