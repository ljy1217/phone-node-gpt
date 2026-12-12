package org.publicphoneverifier.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import core.ResultStatus
import core.GuardedRunControl
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class NodeWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    companion object { const val INPUT_PROFILE_ID = "mobile_node_profile_id" }
    @Volatile private var activeTask: FutureTask<*>? = null
    @Volatile private var activeExecutor: ExecutorService? = null
    @Volatile private var measurementStart: MeasurementJournal.Start? = null
    @Volatile private var measurementSampler: ScheduledExecutorService? = null
    @Volatile private var mobileRunControl: core.RunControl? = null
    @Volatile private var activeProfileId: String? = null
    @Volatile private var activeRunGeneration: String? = null
    @Volatile private var activeExecutionId: String? = null
    @Volatile private var profileRunStateFinished: Boolean = false
    @Volatile private var profileRunLease: ProfileRunGate.Lease? = null
    private val cancellationRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    private data class LiveOutcome(
        val verification: core.VerificationResult,
        val bytesReceived: Long?,
        val ethereumCandidate: ethereum.EthereumCheckpointCandidate? = null,
        val ethereumStore: EthereumCheckpointStore? = null,
    )

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        cancellationRequested.set(false)
        val profileIdInput = inputData.getString(INPUT_PROFILE_ID)
        val generationInput = inputData.getString(VerificationRunState.INPUT_GENERATION)
        val prefs = applicationContext.getSharedPreferences("node_status_v1", Context.MODE_PRIVATE)
        if (profileIdInput != null) {
            // Old scheduled work without a generation is stale. It must not race
            // with the current UI run or publish an unowned result.
            val generation = generationInput ?: return@withContext Result.failure()
            val executionId = VerificationRunState.newExecutionId()
            if (!VerificationRunState.begin(prefs, generation, executionId, profileIdInput))
                return@withContext Result.success()
            activeRunGeneration = generation
            activeExecutionId = executionId
            activeProfileId = profileIdInput
            profileRunStateFinished = false
        }
        // Run the handler as cancellation begins, not only after blocking I/O
        // returns. This disconnects the active HttpURLConnection immediately.
        coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion(
            onCancelling = true, invokeImmediately = true
        ) { cause ->
            if (cause != null) {
                cancellationRequested.set(true)
                activeTask?.cancel(true)
                mobileRunControl?.cancel("WORK_CANCELLED")
            }
        }
        // Telemetry persistence failure must not cause a verifier to skip its proof workload.
        measurementStart = runCatching { MeasurementJournal(applicationContext).start(applicationContext) }.getOrNull()
        measurementStart?.let { start ->
            runCatching {
                val sampler = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "mobile1-run-measurement").apply { isDaemon = true }
                }
                measurementSampler = sampler
                sampler.scheduleAtFixedRate({
                    runCatching { MeasurementJournal(applicationContext).sample(applicationContext, start) }
                }, MeasurementJournal.SAMPLE_INTERVAL_MS, MeasurementJournal.SAMPLE_INTERVAL_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        try {
        profileIdInput?.let { profileId ->
            return@withContext try {
                runMobileRuntime(profileId, prefs)
            } catch (t: Throwable) {
                mobileRunControl?.cancel("WORKER_RUNTIME_EXCEPTION")
                mobileRunControl = null
                if (cancellationRequested.get() || isStopped || t is kotlinx.coroutines.CancellationException)
                    finishMobileRuntime(prefs, "CANCELLED", "WORK_CANCELLED", null, null)
                else finishMobileRuntime(prefs, "UNAVAILABLE", "WORKER_RUNTIME_EXCEPTION:${t.javaClass.simpleName}", null, null)
            }
        }
        val chain = NodePreferences.chain(applicationContext)
        val count = incrementCount(prefs)
        try {
            val readiness = RunReadiness.current(applicationContext)
            if (!RunPolicy.mayRun(readiness.charging, readiness.wifi, readiness.unmetered, !readiness.batteryNotLow))
                return@withContext result(prefs, chain, "대기", "비종량 Wi-Fi 또는 배터리 조건을 기다립니다", "미확인")
            if (chain == ChainChoice.SOLANA_COMPAT) {
                return@withContext result(prefs, chain, "확인 불가", "현재 Alpenglow 체인은 확인 불가", "미생성")
            }
            val ethPrefs = if (chain == ChainChoice.ETHEREUM) EthereumPreferences.load(applicationContext) else null
            val ethStore = if (ethPrefs != null) EthereumCheckpointStore(applicationContext) else null
            val bitcoinSettings = if (chain == ChainChoice.BITCOIN) NodePreferences.bitcoin(applicationContext) else null
            val signer = DeviceSigner(applicationContext)
            val keyInfo = signer.keyInfo()
            val pool = Executors.newSingleThreadExecutor()
            activeExecutor = pool
            val task = FutureTask {
                if (chain == ChainChoice.BITCOIN) {
                    val out = BitcoinAdapterBridge.verifyWithUsage(bitcoinSettings!!)
                    LiveOutcome(out.result, out.bytesReceived)
                } else {
                    val settings = ethPrefs!!
                    val store = ethStore!!
                    val checkpoint = store.loadOrInitialize(settings)
                    val (verification, candidate) = EthereumAdapterBridge.verify(settings, checkpoint)
                    LiveOutcome(verification, candidate?.bytesReceived, candidate, store)
                }
            }
            activeTask = task
            if (cancellationRequested.get()) task.cancel(true) else pool.execute(task)
            val started = SystemClock.elapsedRealtime()
            var stopReason: String? = null
            while (!task.isDone) {
                if (RunPolicy.timeLimitReached(started, SystemClock.elapsedRealtime())) {
                    stopReason = "RUN_LIMIT_5_MINUTES"; task.cancel(true); break
                }
                val battery = batteryState()
                if (RunPolicy.mustStop(battery.temperatureTenthsC)) {
                    stopReason = if (battery.temperatureTenthsC == null) "TEMPERATURE_UNAVAILABLE" else "TEMPERATURE_AT_OR_ABOVE_40C"
                    task.cancel(true); break
                }
                val readyNow = RunReadiness.current(applicationContext)
                if (!readyNow.charging || !readyNow.wifi || !readyNow.unmetered || !readyNow.batteryNotLow) {
                    stopReason = when {
                        !readyNow.charging -> "CHARGER_DISCONNECTED"
                        !readyNow.wifi -> "WIFI_DISCONNECTED"
                        !readyNow.unmetered -> "NETWORK_BECAME_METERED"
                        else -> "BATTERY_LOW"
                    }
                    task.cancel(true); break
                }
                if (isStopped) { stopReason = "WORK_CANCELLED"; task.cancel(true); break }
                kotlinx.coroutines.delay(RunPolicy.POLL_MS)
            }
            activeTask = null
            pool.shutdownNow()
            activeExecutor = null
            if (stopReason != null) return@withContext result(prefs, chain, "중단", stopReason, keyInfo.hardware, count)

            val completionTemperature = batteryState().temperatureTenthsC
            if (RunPolicy.mustStop(completionTemperature)) {
                val reason = if (completionTemperature == null) "TEMPERATURE_UNAVAILABLE" else "TEMPERATURE_AT_OR_ABOVE_40C"
                return@withContext result(prefs, chain, "중단", reason, keyInfo.hardware, count)
            }

            val live = task.get()
            val verification = live.verification
            val record = verification.record
            if (verification.status == ResultStatus.VERIFIED && record != null) {
                val signature = signer.signRecord(record)
                RecordStore(applicationContext, record.chainIdentifier).save(record, signature, keyInfo.hardware, System.currentTimeMillis(), keyInfo)
                val checkpointText = if (chain == ChainChoice.BITCOIN) {
                    CheckpointStore(applicationContext).advanceAfterVerified(record)
                    "비트코인 작업증명 증거와 헤더 체인 확인 완료"
                } else {
                    val candidate = live.ethereumCandidate ?: error("ETHEREUM_CHECKPOINT_CANDIDATE_MISSING")
                    val updated = live.ethereumStore!!.advance(candidate)
                    EthereumPreferences.saveVerifiedCheckpoint(applicationContext, updated.root, updated.period, updated.slot)
                    "이더리움 라이트 클라이언트 확정 검증 완료 period=${updated.period}"
                }
                result(prefs, chain, "확인 완료", checkpointText, keyInfo.hardware, count,
                    CheckpointStore.Checkpoint(record.slot, record.blockHash), bytesReceived = live.bytesReceived)
            } else {
                result(prefs, chain, "검증 미완료", verification.reasons.joinToString(", ").ifBlank { verification.status.name }, keyInfo.hardware, count,
                    bytesReceived = live.bytesReceived)
            }
        } catch (t: Throwable) {
            val reason = when (t) {
                is ClassNotFoundException -> "BITCOIN_ADAPTER_NOT_MERGED"
                else -> "${t.javaClass.simpleName}:${t.message ?: "unknown"}"
            }
            result(prefs, chain, "오류", reason, "확인 불가")
        }
        } finally {
            if (profileIdInput != null && !profileRunStateFinished &&
                (cancellationRequested.get() || isStopped || activeRunGeneration?.let {
                    VerificationRunState.cancellationRequested(prefs, it)
                } == true)) {
                activeRunGeneration?.let { generation ->
                    activeExecutionId?.let { executionId ->
                        VerificationRunState.requestCancel(prefs, generation)
                        profileRunStateFinished = VerificationRunState.completeCancellation(
                            prefs, generation, executionId, "WORK_CANCELLED"
                        )
                    }
                }
            }
            if (profileIdInput != null && !profileRunStateFinished && isCurrentProfileRun(prefs)) {
                profileRunStateFinished = activeRunGeneration?.let { generation ->
                    activeExecutionId?.let { executionId ->
                        VerificationRunState.finish(
                            prefs, generation, executionId, profileIdInput, "UNAVAILABLE",
                            "WORKER_EXITED_WITHOUT_RESULT", null, null, null, null
                        )
                    }
                } ?: false
            }
            activeTask?.cancel(true)
            activeExecutor?.shutdownNow()
            activeTask = null
            activeExecutor = null
            profileRunLease?.close()
            profileRunLease = null
            measurementSampler?.shutdownNow()
            measurementSampler = null
            // Coroutine cancellation and unexpected exits must leave a durable measurement row too.
            measurementStart?.let { start ->
                runCatching {
                    MeasurementJournal(applicationContext).append(
                        applicationContext, start, null,
                        if (profileRunStateFinished && cancellationRequested.get()) "CANCELLED" else "UNAVAILABLE",
                        if (profileRunStateFinished && cancellationRequested.get()) "WORK_CANCELLED" else "WORKER_EXITED_BEFORE_RESULT"
                    )
                }
                measurementStart = null
            }
            if (profileIdInput != null && profileRunStateFinished) {
                activeRunGeneration?.let { generation -> enqueueAutoFollowUp(prefs, profileIdInput, generation) }
            }
            activeRunGeneration = null
            activeExecutionId = null
            activeProfileId = null
        }
    }

    private data class BatteryState(val temperatureTenthsC: Int?)
    private fun runMobileRuntime(profileId: String, prefs: android.content.SharedPreferences): Result {
        val mobileStartedAt = SystemClock.elapsedRealtime()
        val profiles = NodeProfileStore(applicationContext)
        activeProfileId = profileId
        val selectedProfileId = runCatching { profiles.selected()?.profileId }.getOrNull()
        if (selectedProfileId != profileId)
            return finishMobileRuntime(prefs, "UNAVAILABLE", "PROFILE_NO_LONGER_SELECTED", null, null)
        profileRunLease = ProfileRunGate.tryAcquire()
        if (profileRunLease == null)
            return finishMobileRuntime(prefs, "UNAVAILABLE", "DUPLICATE_RUN_REJECTED", null, null)
        val profile = runCatching { profiles.get(profileId) }.getOrNull()
        if (profile == null || !profile.trustConfirmed)
            return finishMobileRuntime(prefs, "UNAVAILABLE", "TRUST_PROFILE_MISSING_OR_UNCONFIRMED", null, null)
        val registry = MobileRuntimeBindings.current(applicationContext)
        val plugin = registry.plugin(profile.chain)
            ?: return finishMobileRuntime(prefs, "UNAVAILABLE", "CHAIN_PLUGIN_UNAVAILABLE", null, null)
        val recordStore = RecordStore(applicationContext, profile.chain.chainId, profile.chain.networkId)
        val saved = runCatching { recordStore.read() }.getOrElse {
            return finishMobileRuntime(prefs, "UNAVAILABLE", "SIGNED_RECORD_INVALID:${it.message ?: "invalid"}", null, null)
        }
        val recoveryCandidate = if (saved != null && saved.recordKind == VerifiedRecordCodec.KIND) {
            val metadata = runCatching { VerifiedRecordCodec.decode(saved.signedCanonical) }.getOrElse {
                return finishMobileRuntime(prefs, "UNAVAILABLE", "SIGNED_RECORD_CANONICAL_INVALID", null, null)
            }
            when {
                checkpointMatches(profile.current, metadata.candidate) -> null
                checkpointMatches(profile.current, metadata.previous) -> metadata.candidate
                else -> return finishMobileRuntime(prefs, "UNAVAILABLE", "SIGNED_RECORD_CHECKPOINT_DISCONTINUITY", null, null)
            }
        } else if (saved != null) {
            return finishMobileRuntime(prefs, "UNAVAILABLE", "LEGACY_RECORD_REQUIRES_MIGRATION", null, null)
        } else null

        prefs.edit().putString("chain", profile.chain.chainId).apply()
        val boundedBudget = profile.budget.copy(
            deadlineMillis = minOf(profile.budget.deadlineMillis, RunPolicy.MAX_RUN_MS.toLong())
        )
        val guardedControl = GuardedRunControl(core.BoundedRunControl(boundedBudget)) { safeResourceSample(applicationContext) }
        val cancellableControl = CancellationAwareRunControl(guardedControl)
        mobileRunControl = cancellableControl
        if (cancellationRequested.get()) cancellableControl.cancel("WORK_CANCELLED")
        val result = try { registry.verify(profile, cancellableControl) }
        catch (t: Throwable) {
            mobileRunControl = null
            if (cancellationRequested.get() || isStopped || t is kotlinx.coroutines.CancellationException)
                return finishMobileRuntime(prefs, "CANCELLED", "WORK_CANCELLED", null, null)
            return finishMobileRuntime(prefs, "UNAVAILABLE", "RUNTIME_ERROR:${t.javaClass.simpleName}", null, null)
        } ?: return finishMobileRuntime(prefs, "UNAVAILABLE", "EVIDENCE_TRANSPORT_UNAVAILABLE", null, null).also { mobileRunControl = null }
        if (cancellationRequested.get() || isStopped)
            return finishMobileRuntime(prefs, "CANCELLED", "WORK_CANCELLED", result.proofStatus?.name, null, result.receivedBytes)
        if (!isCurrentProfileRun(prefs)) return Result.success()
        val completionSafety = safeResourceSample(applicationContext)
        val completionStop = when {
            RunPolicy.timeLimitReached(mobileStartedAt, SystemClock.elapsedRealtime()) -> "RUN_LIMIT_5_MINUTES"
            !completionSafety.charging -> "CHARGER_DISCONNECTED"
            !completionSafety.batteryNotLow -> "BATTERY_LOW"
            completionSafety.batteryTemperatureTenthsC >= RunPolicy.MAX_TEMP_C * 10 -> "TEMPERATURE_AT_OR_ABOVE_40C"
            else -> null
        }
        if (completionStop != null) {
            mobileRunControl = null
            return finishMobileRuntime(prefs, "UNAVAILABLE", completionStop, result.proofStatus?.name, "REJECTED", result.receivedBytes)
        }
        mobileRunControl = null

        val finalState = when (result.status) {
            ResultStatus.VERIFIED -> "VERIFIED"
            ResultStatus.MISMATCH -> "MISMATCH"
            else -> "UNAVAILABLE"
        }
        var reason = result.reasons.joinToString(",").ifBlank { result.status.name }
        if (result.status == ResultStatus.VERIFIED) {
            if (result.proofStatus != ResultStatus.VERIFIED)
                return finishMobileRuntime(prefs, "UNAVAILABLE", "FINAL_VERIFIED_WITHOUT_CRYPTO_PROOF_STATUS", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            val record = result.verifiedRecord
                ?: return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_MISSING", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            if (!isCurrentProfileRun(prefs)) return Result.success()
            if (record.chain != profile.chain || record.previousCheckpoint != profile.current)
                return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_CHECKPOINT_MISMATCH", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            val approvedUpdate = result.candidateUpdate
            if (approvedUpdate != null && (approvedUpdate.chain != record.chain ||
                    approvedUpdate.previous != record.previousCheckpoint || approvedUpdate.candidate != record.verifiedCheckpoint))
                return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_UPDATE_TOKEN_MISMATCH", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            if (recoveryCandidate != null && !checkpointMatches(record.verifiedCheckpoint, recoveryCandidate))
                return finishMobileRuntime(prefs, "UNAVAILABLE", "RECOVERY_CANDIDATE_CHANGED_REVERIFY_REQUIRED", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            val signer = DeviceSigner(applicationContext)
            val keyInfo = runCatching { signer.keyInfo() }.getOrElse {
                return finishMobileRuntime(prefs, "UNAVAILABLE", "DEVICE_KEY_UNAVAILABLE:${it.message ?: "error"}", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            }
            if (!isCurrentProfileRun(prefs)) return Result.success()
            val signature = runCatching { signer.signVerified(record) }.getOrElse {
                return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_SIGN_FAILED", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            }
            val durable = runCatching {
                if (!isCurrentProfileRun(prefs)) throw kotlinx.coroutines.CancellationException("RUN_SUPERSEDED")
                recordStore.saveVerified(record, signature, keyInfo.hardware, System.currentTimeMillis(), profile.current, keyInfo)
            }.getOrElse {
                if (cancellationRequested.get() || isStopped || !isCurrentProfileRun(prefs))
                    return finishMobileRuntime(prefs, "CANCELLED", "WORK_CANCELLED", result.proofStatus?.name, null, result.receivedBytes)
                return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_DURABLE_SAVE_FAILED:${it.message ?: "error"}", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            }
            if (durable.status != ResultStatus.VERIFIED.name || durable.signedCanonical.isEmpty())
                return finishMobileRuntime(prefs, "UNAVAILABLE", "VERIFIED_RECORD_READBACK_INVALID", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            val update = approvedUpdate
            if (update != null) {
                if (!isCurrentProfileRun(prefs)) return Result.success()
                runCatching {
                    profiles.advance(profileId, update, plugin.descriptor.checkpointComparator)
                    if (profile.chain == ethereum.EthereumMobilePlugin.CHAIN) {
                        val period = java.nio.ByteBuffer.wrap(update.candidate.proofContext).long
                        EthereumPreferences.saveVerifiedCheckpoint(applicationContext, update.candidate.blockId, period,
                            update.candidate.position.toLong())
                    }
                }
                    .onFailure {
                        reason = "CHECKPOINT_COMMIT_PENDING_SIGNED_RECORD:${it.message ?: "invalid"}"
                        return finishMobileRuntime(prefs, "UNAVAILABLE", reason, result.proofStatus?.name, "COMMIT_PENDING", result.receivedBytes)
                    }
            } else if (record.verifiedCheckpoint != profile.current) {
                return finishMobileRuntime(prefs, "UNAVAILABLE", "CHECKPOINT_TOKEN_MISSING_FOR_ADVANCE", result.proofStatus?.name, "REJECTED", result.receivedBytes)
            }
        }
        val sourcePolicy = when {
            result.status == ResultStatus.VERIFIED -> "ACCEPTED"
            result.proofStatus == ResultStatus.VERIFIED -> "NOT_ACCEPTED_OR_INSUFFICIENT"
            else -> "NOT_VERIFIED"
        }
        val confirmedCheckpoint = result.verifiedRecord?.verifiedCheckpoint.takeIf { finalState == "VERIFIED" }
        return finishMobileRuntime(prefs, finalState, reason, result.proofStatus?.name, sourcePolicy,
            result.receivedBytes, confirmedCheckpoint)
    }

    private fun finishMobileRuntime(
        prefs: android.content.SharedPreferences,
        state: String,
        reason: String,
        proofStatus: String?,
        sourcePolicyStatus: String?,
        bytes: Long? = null,
        confirmedCheckpoint: core.ChainCheckpoint? = null
    ): Result {
        val generation = activeRunGeneration
        val executionId = activeExecutionId
        val profileId = activeProfileId
        val cancelObserved = state == "CANCELLED" || cancellationRequested.get() || isStopped || generation?.let {
            VerificationRunState.cancellationRequested(prefs, it)
        } == true
        val finalState = if (cancelObserved) "CANCELLED" else state
        val finalReason = if (cancelObserved) "WORK_CANCELLED" else reason
        profileRunStateFinished = when {
            generation == null || executionId == null || profileId == null -> false
            finalState == "CANCELLED" -> {
                VerificationRunState.requestCancel(prefs, generation)
                VerificationRunState.completeCancellation(prefs, generation, executionId, finalReason)
            }
            !isCurrentProfileRun(prefs) -> false
            else -> VerificationRunState.finish(
                prefs, generation, executionId, profileId, finalState, finalReason, proofStatus,
                sourcePolicyStatus, bytes, confirmedCheckpoint
            )
        }
        measurementStart?.let { start ->
            runCatching {
                MeasurementJournal(applicationContext).append(
                    applicationContext, start, if (finalState == "CANCELLED") null else bytes,
                    finalState, finalReason
                )
            }
            measurementStart = null
        }
        profileRunLease?.close()
        profileRunLease = null
        mobileRunControl = null
        activeProfileId = null
        return Result.success()
    }

    private fun isCurrentProfileRun(prefs: android.content.SharedPreferences): Boolean {
        val generation = activeRunGeneration ?: return false
        val executionId = activeExecutionId ?: return false
        return VerificationRunState.isCurrent(prefs, generation, executionId) &&
            !VerificationRunState.cancellationRequested(prefs, generation) &&
            runCatching { NodeProfileStore(applicationContext).selected()?.profileId == activeProfileId }.getOrDefault(false)
    }

    private fun enqueueAutoFollowUp(
        prefs: android.content.SharedPreferences,
        profileId: String,
        generation: String
    ) {
        if (!prefs.getBoolean("autoNodeEnabled", false) || cancellationRequested.get() || isStopped ||
            VerificationRunState.cancellationRequested(prefs, generation)) return
        val profile = runCatching { NodeProfileStore(applicationContext).selected() }.getOrNull()
        if (profile == null || profile.profileId != profileId || !profile.trustConfirmed) return
        val request = runCatching {
            SelectedNodeWork.oneTimeRequest(profileId, generation, RunPolicy.MIN_INTERVAL_MINUTES)
        }.getOrNull() ?: return
        runCatching {
            VerificationRunState.enqueueIfCurrentAndNotCancelled(prefs, generation) {
                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    SelectedNodeWork.UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request
                )
                true
            }
        }
    }

    private fun checkpointMatches(checkpoint: core.ChainCheckpoint, point: VerifiedRecordCodec.Point): Boolean =
        checkpoint.chain.chainId == point.chainId && checkpoint.chain.networkId == point.networkId &&
            checkpoint.position == point.position && checkpoint.blockId == point.blockId &&
            core.sha256(checkpoint.proofContext) == point.proofContextHash

    private fun batteryState(): BatteryState {
        val i = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return BatteryState(null)
        val temperature = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1).takeIf { it >= 0 }
        return BatteryState(temperature)
    }

    /** Fail closed when Android cannot provide either battery health input. */
    private fun safeResourceSample(context: Context): core.RunSafetySample {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val charging = BatteryPowerState.isCharging(intent)
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.takeIf { it >= 0 }
        return core.RunSafetySample(
            batteryNotLow = percent > 15,
            batteryTemperatureTenthsC = temperature ?: RunPolicy.MAX_TEMP_C * 10,
            charging = charging
        )
    }

    private fun incrementCount(prefs: android.content.SharedPreferences): Int {
        val today = LocalDate.now().toString()
        val count = if (prefs.getString("countDay", null) == today) prefs.getInt("count", 0) + 1 else 1
        prefs.edit().putString("countDay", today).putInt("count", count).apply()
        return count
    }

    private fun result(prefs: android.content.SharedPreferences, chain: ChainChoice, status: String, reason: String, key: String,
                       count: Int? = null, confirmed: CheckpointStore.Checkpoint? = null, bytesReceived: Long? = null): Result {
        val cp = if (chain == ChainChoice.BITCOIN) runCatching { CheckpointStore(applicationContext).getOrCreateDefault() }.getOrNull() else null
        val editor = prefs.edit().putLong("legacyLastAt", System.currentTimeMillis()).putString("legacyChain", chain.label)
            .putString("legacyStatus", status).putString("legacyReason", reason).putString("legacyKeyKind", key)
            .remove("legacyLastConfirmedHeight").remove("legacyLastConfirmedHash").remove("legacyLastBytesReceived")
        if (count != null) editor.putString("legacyCountDay", LocalDate.now().toString()).putInt("legacyCount", count)
        if (cp != null) editor.putLong("legacyCheckpointHeight", cp.height).putString("legacyCheckpointHash", cp.hash)
        if (confirmed != null) editor.putLong("legacyLastConfirmedHeight", confirmed.height).putString("legacyLastConfirmedHash", confirmed.hash)
        if (bytesReceived != null) editor.putLong("legacyLastBytesReceived", bytesReceived)
        editor.apply()
        measurementStart?.let { start ->
            runCatching { MeasurementJournal(applicationContext).append(applicationContext, start, bytesReceived, status, reason) }
            measurementStart = null
        }
        return Result.success()
    }
}
