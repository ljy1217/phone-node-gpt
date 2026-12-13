package org.publicphoneverifier.android

import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/** A bounded user-approved verification run, optionally delayed for the next safe cycle. */
internal object SelectedNodeWork {
    const val UNIQUE_NAME = "mobile-runtime-selected-profile-v3"

    fun oneTimeRequest(profileId: String, generation: String, initialDelayMinutes: Long = 0L): OneTimeWorkRequest {
        require(profileId.isNotBlank()) { "PROFILE_ID_REQUIRED" }
        require(generation.isNotBlank()) { "RUN_GENERATION_REQUIRED" }
        require(initialDelayMinutes >= 0) { "INITIAL_DELAY_INVALID" }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .build()
        return OneTimeWorkRequestBuilder<NodeWorker>()
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES)
            .setInputData(workDataOf(
                NodeWorker.INPUT_PROFILE_ID to profileId,
                VerificationRunState.INPUT_GENERATION to generation
            ))
            .addTag(VerificationRunState.workTag(generation))
            .build()
    }
}
