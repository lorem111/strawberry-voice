package com.lorem.strawberry.review

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.settings.SettingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure, unit-testable retention eligibility rules for Google Play's native In-App Review sheet.
 *
 * Strictly complies with Google Play In-App Review policy:
 * - Zero pre-prompt opinion questions / zero review gating.
 * - Triggers solely on objective retention & error-free session delight signals,
 *   never while driving (Car Mode) or after an error.
 */
object ReviewEligibilityPolicy {
    const val RETURNING_MIN_DAYS = 2
    const val RETURNING_MIN_TOTAL_TURNS = 4
    const val RETURNING_MIN_SESSION_TURNS = 2

    const val POWER_USER_MIN_TOTAL_TURNS = 8
    const val POWER_USER_MIN_SESSION_TURNS = 3

    const val COOLDOWN_MS = 60L * 24 * 60 * 60 * 1000 // 60 days
    const val MAX_LIFETIME_PROMPTS = 2

    fun isEligible(
        totalCompletedTurns: Int,
        distinctActiveDays: Int,
        sessionSuccessfulTurns: Int,
        hadErrorThisSession: Boolean,
        isCarMode: Boolean,
        lastPromptMs: Long,
        promptCount: Int,
        nowMs: Long
    ): Boolean {
        if (hadErrorThisSession || isCarMode) return false
        if (promptCount >= MAX_LIFETIME_PROMPTS) return false
        if (lastPromptMs > 0L && (nowMs - lastPromptMs) < COOLDOWN_MS) return false

        val retainedReturningUser =
            distinctActiveDays >= RETURNING_MIN_DAYS &&
                totalCompletedTurns >= RETURNING_MIN_TOTAL_TURNS &&
                sessionSuccessfulTurns >= RETURNING_MIN_SESSION_TURNS

        val powerFirstDayUser =
            totalCompletedTurns >= POWER_USER_MIN_TOTAL_TURNS &&
                sessionSuccessfulTurns >= POWER_USER_MIN_SESSION_TURNS

        return retainedReturningUser || powerFirstDayUser
    }
}

/**
 * Quietly triggers Google Play's native 1-tap In-App Review sheet at peak delight for
 * genuinely retained users:
 * - Returning user (2+ distinct active days, 4+ total turns, 2+ clean turns this session), OR
 * - Power session (8+ total turns, 3+ clean turns this session).
 * - Never fires if any error occurred in the session, while Car Mode is active, or on
 *   quick ACTION_ASSIST launches. Cooldown: 60 days, max 2 lifetime prompts.
 */
@Singleton
class ReviewPromptManager @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val logger: AppLogger,
    private val appScope: CoroutineScope
) {
    companion object {
        private const val TAG = "ReviewPromptManager"
    }

    private val _shouldPromptReview = MutableStateFlow(false)
    val shouldPromptReview: StateFlow<Boolean> = _shouldPromptReview.asStateFlow()

    @Volatile
    private var hadErrorThisSession = false

    private val sessionSuccessfulTurns = AtomicInteger(0)

    fun recordSessionError() {
        hadErrorThisSession = true
        _shouldPromptReview.value = false
    }

    fun recordSuccessfulTurn() {
        if (hadErrorThisSession) return
        val sessionTurns = sessionSuccessfulTurns.incrementAndGet()
        appScope.launch {
            val stats = settingsDataStore.incrementCompletedTurns()
            val settings = settingsDataStore.settings.first()
            val eligible = ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = stats.completedTurns,
                distinctActiveDays = stats.distinctActiveDays,
                sessionSuccessfulTurns = sessionTurns,
                hadErrorThisSession = hadErrorThisSession,
                isCarMode = settings.carMode,
                lastPromptMs = stats.lastPromptMs,
                promptCount = stats.promptCount,
                nowMs = System.currentTimeMillis()
            )
            if (eligible) {
                logger.d(
                    TAG,
                    "User eligible for in-app review (days=${stats.distinctActiveDays}, " +
                        "totalTurns=${stats.completedTurns}, sessionTurns=$sessionTurns)"
                )
                _shouldPromptReview.value = true
            }
        }
    }

    fun launchIfEligible(activity: Activity, isCarMode: Boolean = false) {
        if (
            !_shouldPromptReview.value ||
            hadErrorThisSession ||
            isCarMode ||
            activity.isFinishing ||
            activity.isDestroyed
        ) {
            return
        }
        _shouldPromptReview.value = false

        try {
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful && !activity.isFinishing && !activity.isDestroyed) {
                    manager.launchReviewFlow(activity, task.result).addOnCompleteListener {
                        appScope.launch { settingsDataStore.markReviewPrompted() }
                    }
                    logger.d(TAG, "Launched Google Play in-app review flow")
                } else {
                    logger.d(TAG, "In-app review not available: ${task.exception?.message}")
                }
            }
        } catch (e: Exception) {
            logger.w(TAG, "In-app review prompt skipped: ${e.message}")
        }
    }
}
