package com.lorem.strawberry.review

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.settings.SettingsDataStore
import com.lorem.strawberry.telemetry.ActivationTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
    const val SESSION_TIMEOUT_MS = 30L * 60 * 1000 // 30 minutes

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
 * Pure, unit-testable foreground session boundary tracker.
 *
 * Resets per-session error state and clean turn counts on first foreground or whenever the
 * app returns after being backgrounded for at least [sessionTimeoutMs] (30 minutes).
 */
internal class ReviewSessionTracker(
    private val sessionTimeoutMs: Long = ReviewEligibilityPolicy.SESSION_TIMEOUT_MS
) {
    private var hasStartedSession: Boolean = false
    private var lastBackgroundedAtMs: Long = 0L
    private var _hadErrorThisSession: Boolean = false
    private var _sessionSuccessfulTurns: Int = 0

    val hadErrorThisSession: Boolean
        @Synchronized get() = _hadErrorThisSession

    val sessionSuccessfulTurns: Int
        @Synchronized get() = _sessionSuccessfulTurns

    @Synchronized
    fun onForegroundSessionStart(nowMs: Long): Boolean {
        val elapsedSinceBackground = if (lastBackgroundedAtMs > 0L) {
            nowMs - lastBackgroundedAtMs
        } else {
            0L
        }
        val shouldReset = !hasStartedSession ||
            (lastBackgroundedAtMs > 0L && elapsedSinceBackground >= sessionTimeoutMs)

        lastBackgroundedAtMs = 0L
        if (shouldReset) {
            hasStartedSession = true
            _hadErrorThisSession = false
            _sessionSuccessfulTurns = 0
            return true
        }
        return false
    }

    @Synchronized
    fun onBackgrounded(nowMs: Long) {
        lastBackgroundedAtMs = nowMs
    }

    @Synchronized
    fun recordError() {
        _hadErrorThisSession = true
    }

    data class TurnSnapshot(
        val sessionSuccessfulTurns: Int,
        val hadErrorThisSession: Boolean
    )

    @Synchronized
    fun recordSuccessfulTurn(): TurnSnapshot {
        if (!_hadErrorThisSession) {
            _sessionSuccessfulTurns += 1
        }
        return TurnSnapshot(
            sessionSuccessfulTurns = _sessionSuccessfulTurns,
            hadErrorThisSession = _hadErrorThisSession
        )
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
    private val activationTelemetry: ActivationTelemetry,
    private val logger: AppLogger,
    private val appScope: CoroutineScope
) {
    companion object {
        private const val TAG = "ReviewPromptManager"
        const val SESSION_TIMEOUT_MS = ReviewEligibilityPolicy.SESSION_TIMEOUT_MS
    }

    private val _shouldPromptReview = MutableStateFlow(false)
    val shouldPromptReview: StateFlow<Boolean> = _shouldPromptReview.asStateFlow()

    private val sessionTracker = ReviewSessionTracker(SESSION_TIMEOUT_MS)

    fun onForegroundSessionStart(nowMs: Long = System.currentTimeMillis()) {
        val startedFreshSession = sessionTracker.onForegroundSessionStart(nowMs)
        if (startedFreshSession) {
            _shouldPromptReview.value = false
        }
        appScope.launch {
            if (startedFreshSession) {
                settingsDataStore.recordSessionStart()
            }
            activationTelemetry.trackAppOpenReturningIfNeeded()
            val stats = settingsDataStore.getReviewStats()
            if (stats.distinctActiveDays >= ReviewEligibilityPolicy.RETURNING_MIN_DAYS) {
                activationTelemetry.trackSessionReturnedIfNeeded()
            }
        }
    }

    fun onBackgrounded(nowMs: Long = System.currentTimeMillis()) {
        sessionTracker.onBackgrounded(nowMs)
    }

    fun recordSessionError() {
        sessionTracker.recordError()
        _shouldPromptReview.value = false
    }

    fun recordSuccessfulTurn() {
        val snapshot = sessionTracker.recordSuccessfulTurn()
        appScope.launch {
            // Always persist lifetime completedTurns & distinctActiveDays even if an earlier
            // error occurred in this session.
            val stats = settingsDataStore.incrementCompletedTurns()

            activationTelemetry.trackFirstTurnCompletedIfNeeded()
            if (stats.distinctActiveDays >= ReviewEligibilityPolicy.RETURNING_MIN_DAYS) {
                activationTelemetry.trackSessionReturnedIfNeeded()
            }

            if (snapshot.hadErrorThisSession || sessionTracker.hadErrorThisSession) return@launch

            val settings = settingsDataStore.settings.first()
            val eligible = ReviewEligibilityPolicy.isEligible(
                totalCompletedTurns = stats.completedTurns,
                distinctActiveDays = stats.distinctActiveDays,
                sessionSuccessfulTurns = snapshot.sessionSuccessfulTurns,
                hadErrorThisSession = sessionTracker.hadErrorThisSession,
                isCarMode = settings.carMode,
                lastPromptMs = stats.lastPromptMs,
                promptCount = stats.promptCount,
                nowMs = System.currentTimeMillis()
            )
            if (eligible) {
                logger.d(
                    TAG,
                    "User eligible for in-app review (days=${stats.distinctActiveDays}, " +
                        "totalTurns=${stats.completedTurns}, sessionTurns=${snapshot.sessionSuccessfulTurns})"
                )
                _shouldPromptReview.value = true
            }
        }
    }

    fun launchIfEligible(activity: Activity, isCarMode: Boolean = false) {
        if (
            !_shouldPromptReview.value ||
            sessionTracker.hadErrorThisSession ||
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
                    activationTelemetry.trackReviewFlowRequested()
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
