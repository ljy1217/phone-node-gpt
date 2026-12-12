package org.publicphoneverifier.android

import android.content.SharedPreferences
import core.ChainCheckpoint
import java.util.UUID

/** Generation-guarded UI state shared by the activity and its WorkManager worker. */
internal object VerificationRunState {
    const val INPUT_GENERATION = "mobile_run_generation"

    private const val KEY_GENERATION = "mobileRunGeneration"
    private const val KEY_EXECUTION_ID = "mobileExecutionId"
    private const val KEY_RESULT_GENERATION = "mobileResultGeneration"
    private const val KEY_RESULT_EXECUTION_ID = "mobileResultExecutionId"
    private const val KEY_CANCEL_REQUEST_GENERATION = "mobileCancelRequestGeneration"
    private const val KEY_CANCEL_STATE = "mobileWorkCancelState"
    private const val KEY_PROFILE_ID = "mobileRuntimeProfileId"
    private const val KEY_STATUS = "mobileRuntimeStatus"
    private const val KEY_REASON = "mobileReason"
    private const val WORK_TAG_PREFIX = "mobile-run-generation:"

    private val lock = Any()

    data class Snapshot(
        val generation: String?,
        val executionId: String?,
        val profileId: String?,
        val status: String,
        val reason: String,
        val cancelState: String
    )

    fun newGeneration(): String = UUID.randomUUID().toString()
    fun newExecutionId(): String = UUID.randomUUID().toString()
    fun workTag(generation: String): String = WORK_TAG_PREFIX + generation

    /** Immediately makes old results ineligible for display, before asynchronous preflight. */
    fun prepare(prefs: SharedPreferences, generation: String) = synchronized(lock) {
        prefs.edit()
            .putString(KEY_GENERATION, generation)
            .putString(KEY_STATUS, "STARTING")
            .putString(KEY_REASON, "PROFILE_PREFLIGHT")
            .putString(KEY_CANCEL_STATE, "NONE")
            .remove(KEY_CANCEL_REQUEST_GENERATION)
            .remove(KEY_EXECUTION_ID)
            .remove(KEY_PROFILE_ID)
            .remove("mobileRuntimeProfileId")
            .remove(KEY_RESULT_GENERATION)
            .remove(KEY_RESULT_EXECUTION_ID)
            .remove("lastResultProfileId")
            .remove("lastConfirmedHeight")
            .remove("lastConfirmedHash")
            .remove("lastBytesReceived")
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN")
            .apply()
    }

    fun snapshot(prefs: SharedPreferences): Snapshot = synchronized(lock) {
        Snapshot(
            prefs.getString(KEY_GENERATION, null),
            prefs.getString(KEY_EXECUTION_ID, null),
            prefs.getString(KEY_PROFILE_ID, null),
            prefs.getString(KEY_STATUS, "IDLE") ?: "IDLE",
            prefs.getString(KEY_REASON, "") ?: "",
            prefs.getString(KEY_CANCEL_STATE, "NONE") ?: "NONE"
        )
    }

    fun isCurrent(prefs: SharedPreferences, generation: String, executionId: String? = null): Boolean = synchronized(lock) {
        prefs.getString(KEY_GENERATION, null) == generation &&
            (executionId == null || prefs.getString(KEY_EXECUTION_ID, null) == executionId)
    }

    /** A worker without the latest UI generation must not run or publish state. */
    fun begin(
        prefs: SharedPreferences,
        generation: String,
        executionId: String,
        profileId: String
    ): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation ||
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation) return@synchronized false

        prefs.edit()
            .putString(KEY_EXECUTION_ID, executionId)
            .putString(KEY_PROFILE_ID, profileId)
            .putString(KEY_STATUS, "RUNNING")
            .putString(KEY_REASON, "WORK_RUNNING")
            .remove(KEY_RESULT_GENERATION)
            .remove(KEY_RESULT_EXECUTION_ID)
            .remove("lastResultProfileId")
            .remove("lastConfirmedHeight")
            .remove("lastConfirmedHash")
            .remove("lastBytesReceived")
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN")
            .putLong("lastAt", System.currentTimeMillis())
            .apply()
        true
    }

    fun setPreflight(
        prefs: SharedPreferences,
        generation: String,
        profileId: String?,
        state: String,
        reason: String
    ): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation ||
            prefs.getString(KEY_STATUS, null) != "STARTING" ||
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation) return@synchronized false
        prefs.edit()
            .putString(KEY_PROFILE_ID, profileId ?: "")
            .putString(KEY_STATUS, state)
            .putString(KEY_REASON, reason)
            .putString("mobileRuntimeProfileId", profileId ?: "")
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN")
            .putLong("lastAt", System.currentTimeMillis())
            .apply()
        true
    }

    fun requestCancel(prefs: SharedPreferences, generation: String): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation) return@synchronized false
        val status = prefs.getString(KEY_STATUS, null)
        if (status != null && status in TERMINAL_STATES &&
            prefs.getString(KEY_CANCEL_STATE, null) == "CANCELLED") return@synchronized false
        prefs.edit()
            .putString(KEY_CANCEL_REQUEST_GENERATION, generation)
            .putString(KEY_CANCEL_STATE, "CANCEL_REQUESTED")
            .apply()
        true
    }

    fun cancellationRequested(prefs: SharedPreferences, generation: String): Boolean = synchronized(lock) {
        prefs.getString(KEY_GENERATION, null) == generation &&
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation
    }

    /**
     * Serializes the final generation/cancellation check with scheduling. A
     * stale preflight must not replace newer unique work after a restart.
     */
    fun enqueueIfCurrentAndNotCancelled(
        prefs: SharedPreferences,
        generation: String,
        enqueue: () -> Boolean
    ): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation ||
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation) return@synchronized false
        enqueue()
    }

    fun completeCancellation(
        prefs: SharedPreferences,
        generation: String,
        executionId: String? = null,
        reason: String = "WORK_CANCELLED"
    ): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation ||
            (executionId != null && prefs.getString(KEY_EXECUTION_ID, null) != executionId)) return@synchronized false
        val status = prefs.getString(KEY_STATUS, null)
        if (prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) != generation)
            return@synchronized false
        val editor = prefs.edit().putString(KEY_CANCEL_STATE, "CANCELLED")
        if (status == null || status !in TERMINAL_STATES) {
            editor.putString(KEY_STATUS, "CANCELLED")
                .putString(KEY_REASON, reason)
                .putString("mobileRuntimeProfileId", prefs.getString(KEY_PROFILE_ID, ""))
                .putString("lastResultProfileId", prefs.getString(KEY_PROFILE_ID, ""))
                .putString("proofStatus", "NOT_RUN")
                .putString("sourcePolicyStatus", "NOT_RUN")
                .remove("lastConfirmedHeight")
                .remove("lastConfirmedHash")
                .remove("lastBytesReceived")
                .putString(KEY_RESULT_GENERATION, generation)
                .putString(KEY_RESULT_EXECUTION_ID, executionId ?: "")
                .putLong("lastAt", System.currentTimeMillis())
        }
        editor.apply()
        true
    }

    /**
     * Settles a cancellation after the scheduler confirms that the unique work
     * chain has no active item. This also covers a process death during
     * STARTING, before WorkManager created a WorkInfo for the generation.
     */
    fun completeCancellationIfNoActiveWork(
        prefs: SharedPreferences,
        generation: String,
        hasActiveWork: Boolean,
        reason: String = "WORK_CANCELLED"
    ): Boolean {
        if (hasActiveWork) return false
        return completeCancellation(prefs, generation, reason = reason)
    }

    fun failFromWorkManager(prefs: SharedPreferences, generation: String, reason: String): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation) return@synchronized false
        val status = prefs.getString(KEY_STATUS, null)
        if (status != null && status in TERMINAL_STATES ||
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation)
            return@synchronized false
        val profileId = prefs.getString(KEY_PROFILE_ID, "") ?: ""
        prefs.edit()
            .putString(KEY_STATUS, "FAILED")
            .putString(KEY_REASON, reason)
            .putString("mobileRuntimeProfileId", profileId)
            .putString("lastResultProfileId", profileId)
            .putString("proofStatus", "NOT_RUN")
            .putString("sourcePolicyStatus", "NOT_RUN")
            .remove("lastConfirmedHeight")
            .remove("lastConfirmedHash")
            .remove("lastBytesReceived")
            .putString(KEY_RESULT_GENERATION, generation)
            .putString(KEY_RESULT_EXECUTION_ID, prefs.getString(KEY_EXECUTION_ID, "") ?: "")
            .putLong("lastAt", System.currentTimeMillis())
            .apply()
        true
    }

    fun finish(
        prefs: SharedPreferences,
        generation: String,
        executionId: String,
        profileId: String,
        state: String,
        reason: String,
        proofStatus: String?,
        sourcePolicyStatus: String?,
        bytes: Long?,
        confirmedCheckpoint: ChainCheckpoint?
    ): Boolean = synchronized(lock) {
        if (prefs.getString(KEY_GENERATION, null) != generation ||
            prefs.getString(KEY_EXECUTION_ID, null) != executionId ||
            prefs.getString(KEY_CANCEL_REQUEST_GENERATION, null) == generation ||
            prefs.getString(KEY_RESULT_GENERATION, null) == generation &&
            prefs.getString(KEY_RESULT_EXECUTION_ID, null) == executionId) return@synchronized false

        val editor = prefs.edit()
            .putString(KEY_STATUS, state)
            .putString(KEY_REASON, reason)
            .putString(KEY_PROFILE_ID, profileId)
            .putString("mobileRuntimeProfileId", profileId)
            .putString("lastResultProfileId", profileId)
            .putString("proofStatus", proofStatus ?: "NOT_RUN")
            .putString("sourcePolicyStatus", sourcePolicyStatus ?: "NOT_RUN")
            .putString(KEY_RESULT_GENERATION, generation)
            .putString(KEY_RESULT_EXECUTION_ID, executionId)
            .putLong("lastAt", System.currentTimeMillis())
            .remove("lastConfirmedHeight")
            .remove("lastConfirmedHash")
            .remove("lastBytesReceived")
        if (confirmedCheckpoint != null) {
            confirmedCheckpoint.position.toLongOrNull()?.let { editor.putLong("lastConfirmedHeight", it) }
            editor.putString("lastConfirmedHash", confirmedCheckpoint.blockId)
        }
        if (bytes != null) editor.putLong("lastBytesReceived", bytes)
        editor.apply()
        true
    }

    private val TERMINAL_STATES = setOf("VERIFIED", "MISMATCH", "UNAVAILABLE", "CANCELLED", "FAILED")
}
