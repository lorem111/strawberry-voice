package com.lorem.strawberry.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HabitPromptPolicyTest {

    @Test
    fun `habit prompt stays hidden before 6 turns or 2 sessions`() {
        // Old threshold (2 turns, 1 session) must no longer trigger
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 2,
                sessionsCount = 1,
                isCarMode = false,
                isDismissed = false
            )
        )
        // 5 turns across 3 sessions -> still below 6 turns
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 5,
                sessionsCount = 3,
                isCarMode = false,
                isDismissed = false
            )
        )
        // 10 turns in first session -> still below 2 sessions
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 10,
                sessionsCount = 1,
                isCarMode = false,
                isDismissed = false
            )
        )
    }

    @Test
    fun `habit prompt shows at 6 turns and 2 sessions when not blocked`() {
        assertTrue(
            HabitPromptPolicy.shouldShow(
                completedTurns = 6,
                sessionsCount = 2,
                isCarMode = false,
                isDismissed = false,
                isDefaultAssistant = false
            )
        )
    }

    @Test
    fun `habit prompt stays hidden in car mode, when dismissed, or when already default assistant`() {
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 12,
                sessionsCount = 4,
                isCarMode = true,
                isDismissed = false,
                isDefaultAssistant = false
            )
        )
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 12,
                sessionsCount = 4,
                isCarMode = false,
                isDismissed = true,
                isDefaultAssistant = false
            )
        )
        assertFalse(
            HabitPromptPolicy.shouldShow(
                completedTurns = 12,
                sessionsCount = 4,
                isCarMode = false,
                isDismissed = false,
                isDefaultAssistant = true
            )
        )
    }
}
