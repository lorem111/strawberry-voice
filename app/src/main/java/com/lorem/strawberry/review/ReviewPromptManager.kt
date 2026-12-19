package com.lorem.strawberry.review

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.settings.SettingsDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Quietly triggers Google Play's native 1-tap In-App Review sheet after the user
 * completes at least [MIN_TURNS_FOR_REVIEW] smooth conversations, at most once every 30 days.
 */
@Singleton
class ReviewPromptManager @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val logger: AppLogger,
    private val appScope: CoroutineScope
) {
    companion object {
        private const val TAG = "ReviewPromptManager"
        private const val MIN_TURNS_FOR_REVIEW = 5
        private const val COOLDOWN_MS = 30L * 24 * 60 * 60 * 1000 // 30 days
    }

    private val _shouldPromptReview = MutableStateFlow(false)
    val shouldPromptReview: StateFlow<Boolean> = _shouldPromptReview.asStateFlow()

    fun recordSuccessfulTurn() {
        appScope.launch {
            val turns = settingsDataStore.incrementCompletedTurns()
            val (_, lastPromptMs) = settingsDataStore.getReviewStats()
            val now = System.currentTimeMillis()
            if (turns >= MIN_TURNS_FOR_REVIEW && (now - lastPromptMs) >= COOLDOWN_MS) {
                _shouldPromptReview.value = true
            }
        }
    }

    fun launchIfEligible(activity: Activity) {
        if (!_shouldPromptReview.value) return
        _shouldPromptReview.value = false

        appScope.launch {
            settingsDataStore.markReviewPrompted()
        }

        try {
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    manager.launchReviewFlow(activity, task.result)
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
