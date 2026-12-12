package org.publicphoneverifier.android

import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf

/** A user tap queues one bounded verification run; it never creates a recurring schedule. */
internal object SelectedNodeWork {
    const val UNIQUE_NAME = "mobile-runtime-selected-profile-v3"

    fun oneTimeRequest(profileId: String, generation: String): OneTimeWorkRequest {
        require(profileId.isNotBlank()) { "PROFILE_ID_REQUIRED" }
        require(generation.isNotBlank()) { "RUN_GENERATION_REQUIRED" }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()
        return OneTimeWorkRequestBuilder<NodeWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(
                NodeWorker.INPUT_PROFILE_ID to profileId,
                VerificationRunState.INPUT_GENERATION to generation
            ))
            .addTag(VerificationRunState.workTag(generation))
            .build()
    }
}
