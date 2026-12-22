package com.lorem.strawberry.review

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
}
