package org.publicphoneverifier.android

import core.ChainPlugin
import core.ChainRef
import core.EvidenceTransport
import core.MobileVerificationRequest
import core.MobileVerificationResult
import core.MobileVerifier
import core.RunBudget
import core.RunControl
import core.RunSafetySample
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager

/** Remove result fields from a previous attempt before a new verification is shown. */
internal fun invalidatePreviousVerificationResult(prefs: android.content.SharedPreferences) {
    prefs.edit()
        .remove("lastResultProfileId")
        .remove("lastConfirmedHeight")
        .remove("lastConfirmedHash")
        .remove("lastBytesReceived")
        .putString("proofStatus", "NOT_RUN")
        .putString("sourcePolicyStatus", "NOT_RUN")
        .apply()
}

internal enum class MobileNodeState { QUEUED, OS_DEFERRED, RUNNING, VERIFIED, MISMATCH, UNAVAILABLE }

internal data class MobileNodeStatus(val state: MobileNodeState, val reason: String, val profileId: String? = null)

internal data class MobileRuntimeReadiness(
    val connected: Boolean,
    val batteryNotLow: Boolean,
    val unmetered: Boolean = connected
) {
    val ready: Boolean get() = connected && unmetered && batteryNotLow
}

internal object MobileRuntimeReadinessProbe {
    fun current(context: Context): MobileRuntimeReadiness {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
        val connected = capabilities != null
        val unmetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        return MobileRuntimeReadiness(connected, percent > 15, unmetered)
    }
}

/** Runtime plugin registry. Production starts empty; only reviewed plugins are installed by the app. */
internal class MobileProviderRegistry(
    plugins: Collection<ChainPlugin> = emptyList(),
    private val transport: EvidenceTransport? = null
) {
    private val byChain = plugins.associateBy { it.descriptor.chain }

    fun plugin(chain: ChainRef): ChainPlugin? = byChain[chain]
    fun hasTransport(): Boolean = transport != null
    fun supportedChains(): Set<ChainRef> = byChain.keys

    fun verify(profile: MobileNodeProfile, control: RunControl): MobileVerificationResult? {
        val selectedTransport = transport ?: return null
        val plugin = plugin(profile.chain) ?: return null
        val verifier = MobileVerifier(byChain, selectedTransport, controlFactory = { control })
        return verifier.verify(MobileVerificationRequest(profile.anchor, profile.current, profile.sources, profile.budget))
    }
}


internal fun androidResourceSample(context: Context): RunSafetySample {
    val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val percent = if (level >= 0 && scale > 0) level * 100 / scale else 0
    val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
    return RunSafetySample(percent > 15, temperature)
}

/** Global binding for Android's WorkManager worker. Never fabricates a provider or trust anchor. */
internal object MobileRuntimeBindings {
    @Volatile private var installed = MobileProviderRegistry()
    @Synchronized fun current(context: Context): MobileProviderRegistry {
        if (installed.supportedChains().isEmpty() || !installed.hasTransport()) {
            installed = MobileProviderRegistry(
                plugins = listOf(ethereum.EthereumMobilePlugin()),
                transport = HttpUrlConnectionEvidenceTransport()
            )
        }
        return installed
    }
    @Synchronized fun install(registry: MobileProviderRegistry) { installed = registry }
}

internal class MobileNodeController(
    private val profiles: NodeProfileStore,
    private val registry: MobileProviderRegistry
) {
    /** Returns the same blocking decision used by start(), without scheduling work. */
    fun preflight(profileId: String?): MobileNodeStatus? {
        if (profileId.isNullOrBlank()) return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "USER_CONFIRMED_PROFILE_REQUIRED")
        val profile = runCatching { profiles.get(profileId) }.getOrElse {
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "USER_PROFILE_INVALID:${it.message ?: "invalid"}", profileId)
        } ?: return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "USER_CONFIRMED_PROFILE_REQUIRED", profileId)
        if (!profile.trustConfirmed) return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "START_POINT_NOT_USER_CONFIRMED", profileId)
        val plugin = registry.plugin(profile.chain)
            ?: return MobileNodeStatus(MobileNodeState.UNAVAILABLE, missingPluginReason(profile.chain), profileId)
        if (!registry.hasTransport()) return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "EVIDENCE_TRANSPORT_UNAVAILABLE", profileId)
        val policy = plugin.descriptor.sourcePolicy
        val configuredSources = profile.sources.filter { it.identity.assurance == core.IdentityAssurance.CONFIGURED_REGISTRY }
        val configuredOperators = configuredSources.mapNotNull { it.identity.operatorId }.distinct().size
        val configuredNetworks = configuredSources.mapNotNull { it.identity.networkGroup }.distinct().size
        if (profile.sources.size < policy.minSuccessfulSources)
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "SOURCE_POLICY_NEEDS_MORE_SOURCES", profileId)
        if (configuredOperators < policy.minConfiguredOperatorGroups)
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "SOURCE_POLICY_OPERATOR_GROUPS_UNCONFIRMED", profileId)
        if (configuredNetworks < policy.minConfiguredNetworkGroups)
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "SOURCE_POLICY_NETWORK_GROUPS_UNCONFIRMED", profileId)
        if (plugin.descriptor.chain != profile.anchor.chain || profile.current.chain != profile.anchor.chain)
            return MobileNodeStatus(MobileNodeState.MISMATCH, "PROFILE_CHAIN_NETWORK_MISMATCH", profileId)
        val order = runCatching { plugin.descriptor.checkpointComparator.compare(profile.anchor.checkpoint, profile.current) }.getOrElse {
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "CHECKPOINT_ORDER_UNAVAILABLE", profileId)
        }
        if (order == core.CheckpointOrder.BEFORE)
            return MobileNodeStatus(MobileNodeState.MISMATCH, "CURRENT_CHECKPOINT_BEFORE_TRUST_ANCHOR", profileId)
        if (order == core.CheckpointOrder.INCOMPARABLE)
            return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "CHECKPOINT_ORDER_INCOMPARABLE", profileId)
        return null
    }

    /** The scheduler returns false if WorkManager could not accept a request. */
    fun start(profileId: String?, readiness: MobileRuntimeReadiness, enqueue: (String) -> Boolean): MobileNodeStatus {
        preflight(profileId)?.let { return it }
        val acceptedProfileId = profileId ?: return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "USER_CONFIRMED_PROFILE_REQUIRED")
        val accepted = runCatching { enqueue(acceptedProfileId) }.getOrDefault(false)
        if (!accepted) return MobileNodeStatus(MobileNodeState.UNAVAILABLE, "WORK_REQUEST_REJECTED", acceptedProfileId)
        return if (readiness.ready) MobileNodeStatus(MobileNodeState.QUEUED, "WORK_QUEUED", acceptedProfileId)
        else MobileNodeStatus(MobileNodeState.OS_DEFERRED, deferredReason(readiness), acceptedProfileId)
    }

    fun markRunning(profileId: String) = MobileNodeStatus(MobileNodeState.RUNNING, "WORK_RUNNING", profileId)

    private fun deferredReason(readiness: MobileRuntimeReadiness): String = when {
        !readiness.connected -> "OS_DEFERRED_WAITING_FOR_NETWORK"
        !readiness.unmetered -> "OS_DEFERRED_WAITING_FOR_UNMETERED_NETWORK"
        !readiness.batteryNotLow -> "OS_DEFERRED_WAITING_FOR_BATTERY_NOT_LOW"
        else -> "OS_DEFERRED"
    }

    private fun missingPluginReason(chain: ChainRef): String = if (chain.chainId.startsWith("solana", ignoreCase = true))
        "SOLANA_ALPENGLOW_EVIDENCE_PLUGIN_UNAVAILABLE:${chain.chainId}"
    else "CHAIN_PLUGIN_UNAVAILABLE:${chain.chainId}"
}

internal fun mapRuntimeState(statusName: String): MobileNodeState = when (statusName) {
    "VERIFIED" -> MobileNodeState.VERIFIED
    "MISMATCH" -> MobileNodeState.MISMATCH
    else -> MobileNodeState.UNAVAILABLE
}
