package org.publicphoneverifier.android

import android.content.Context
import android.util.Base64
import android.util.AtomicFile
import core.ChainCheckpoint
import core.ChainRef
import core.CheckpointComparator
import core.CheckpointOrder
import core.IdentityAssurance
import core.RunBudget
import core.SourceDescriptor
import core.SourceIdentity
import core.TrustAnchor
import core.VerifiedCheckpointUpdate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Public trust profiles for the mobile runtime. Saving requires an explicit user trust action. */
internal data class MobileNodeProfile(
    val profileId: String,
    val anchor: TrustAnchor,
    val current: ChainCheckpoint,
    val sources: List<SourceDescriptor>,
    val budget: RunBudget,
    val trustConfirmed: Boolean
) {
    val chain: ChainRef get() = anchor.chain
}

internal class NodeProfileStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "mobile-node-profiles-v1.json"))

    fun put(profile: MobileNodeProfile, explicitTrustConfirmation: Boolean) = synchronized(STORE_LOCK) {
        require(explicitTrustConfirmation) { "USER_CONFIRMATION_REQUIRED_FOR_START_POINT" }
        require(profile.trustConfirmed) { "START_POINT_NOT_USER_CONFIRMED" }
        require(profile.anchor.chain == profile.current.chain) { "PROFILE_CHAIN_MISMATCH" }
        require(profile.profileId == profileId(profile.chain)) { "PROFILE_ID_MISMATCH" }
        require(profile.sources.size in 1..MAX_SOURCE_COUNT) { "PROFILE_SOURCE_COUNT_INVALID" }
        require(profile.sources.map { it.identity.sourceId }.distinct().size == profile.sources.size) { "PROFILE_SOURCE_ID_DUPLICATE" }
        val all = readAll().toMutableMap()
        require(profile.profileId !in all) { "PROFILE_EXISTS_USE_FORWARD_CHECKPOINT_UPDATE" }
        all[profile.profileId] = profile
        writeAll(all, profile.profileId)
    }

    fun selected(): MobileNodeProfile? = synchronized(STORE_LOCK) {
        val root = readRootOrEmpty()
        val id = root.optString("selected", "").takeIf { it.isNotBlank() } ?: return@synchronized null
        root.optJSONObject("profiles")?.optJSONObject(id)?.let(::decode)
    }

    fun all(): List<MobileNodeProfile> = synchronized(STORE_LOCK) { readAll().values.toList() }

    fun select(profileId: String) = synchronized(STORE_LOCK) {
        val profiles = readAll()
        require(profiles[profileId]?.trustConfirmed == true) { "USER_CONFIRMED_PROFILE_REQUIRED" }
        writeAll(profiles, profileId)
    }

    fun get(profileId: String): MobileNodeProfile? = synchronized(STORE_LOCK) {
        readRootOrEmpty().optJSONObject("profiles")?.optJSONObject(profileId)?.let(::decode)
    }

    /** Parses an untrusted profile file. Human confirmation is always required separately. */
    fun parseUntrustedImport(bytes: ByteArray): MobileNodeProfile {
        require(bytes.isNotEmpty() && bytes.size <= MAX_PROFILE_IMPORT_BYTES) { "PROFILE_IMPORT_SIZE_INVALID" }
        val parsed = decode(JSONObject(bytes.toString(Charsets.UTF_8)), trustConfirmedOverride = false)
        val untrustedSources = parsed.sources.map { source ->
            source.copy(identity = source.identity.copy(assurance = IdentityAssurance.USER_DECLARED))
        }
        return parsed.copy(sources = untrustedSources, trustConfirmed = false)
    }

    /** Only the core-minted update token can advance a stored checkpoint. */
    fun advance(profileId: String, update: VerifiedCheckpointUpdate, comparator: CheckpointComparator): MobileNodeProfile = synchronized(STORE_LOCK) {
        val profile = get(profileId) ?: error("TRUST_PROFILE_MISSING")
        require(profile.trustConfirmed) { "START_POINT_NOT_USER_CONFIRMED" }
        require(update.chain == profile.chain && update.previous == profile.current) { "CHECKPOINT_UPDATE_PREVIOUS_MISMATCH" }
        require(comparator.compare(update.previous, update.candidate) == CheckpointOrder.AFTER) { "CHECKPOINT_UPDATE_NOT_FORWARD" }
        val nextAnchor = if (profile.chain == ethereum.EthereumMobilePlugin.CHAIN) {
            val nextPeriod = decodeEthereumPeriod(update.candidate.proofContext)
            val trustedPeriod = decodeEthereumPeriod(profile.anchor.payload)
            require(nextPeriod >= trustedPeriod) { "ETHEREUM_CHECKPOINT_PERIOD_ROLLBACK" }
            TrustAnchor(profile.chain, update.candidate, "ethereum-verified-roll-forward", update.candidate.proofContext)
        } else profile.anchor
        val next = profile.copy(anchor = nextAnchor, current = update.candidate)
        val all = readAll().toMutableMap().apply { put(profileId, next) }
        // Advance worker state atomically with profile selection so a concurrent
        // user selection is not replaced by the profile that finished verification.
        val selectedId = readRootOrEmpty().optString("selected", profileId)
            .takeIf { it in all } ?: profileId
        writeAll(all, selectedId)
        next
    }

    companion object {
        private val STORE_LOCK = Any()
        fun profileId(chain: ChainRef): String = "${chain.chainId}@${chain.networkId}"

        private const val MAX_FILE_BYTES = 4 * 1024 * 1024
        const val MAX_PROFILE_IMPORT_BYTES = 2 * 1024 * 1024
        private const val MAX_SOURCE_COUNT = 8

        private fun encodeCheckpoint(value: ChainCheckpoint) = JSONObject()
            .put("chainId", value.chain.chainId).put("networkId", value.chain.networkId)
            .put("position", value.position).put("blockId", value.blockId)
            .put("proofContext", Base64.encodeToString(value.proofContext, Base64.NO_WRAP))

        private fun decodeCheckpoint(j: JSONObject) = ChainCheckpoint(
            ChainRef(j.getString("chainId"), j.getString("networkId")),
            j.getString("position"), j.getString("blockId"),
            Base64.decode(j.optString("proofContext", ""), Base64.DEFAULT)
        )

        private fun encodeSource(value: SourceDescriptor) = JSONObject()
            .put("sourceId", value.identity.sourceId)
            .put("operatorId", value.identity.operatorId)
            .put("networkGroup", value.identity.networkGroup)
            .put("assurance", value.identity.assurance.name)
            .put("route", value.route).put("routeKind", value.routeKind)

        private fun decodeSource(j: JSONObject) = SourceDescriptor(
            SourceIdentity(
                j.getString("sourceId"), j.optString("operatorId").takeIf { it.isNotBlank() },
                j.optString("networkGroup").takeIf { it.isNotBlank() },
                IdentityAssurance.valueOf(j.getString("assurance"))
            ), j.getString("route"), j.getString("routeKind")
        )
    }

    private fun readAll(): Map<String, MobileNodeProfile> {
        val root = readRootOrEmpty()
        val objects = root.optJSONObject("profiles") ?: return emptyMap()
        val result = linkedMapOf<String, MobileNodeProfile>()
        val keys = objects.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = decode(objects.getJSONObject(key))
        }
        return result
    }

    private fun readRootOrEmpty(): JSONObject {
        if (!file.baseFile.exists()) return JSONObject()
        val stream = file.openRead()
        val bytes = stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_FILE_BYTES) { "PROFILE_STORE_SIZE_LIMIT" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        return JSONObject(bytes.toString(Charsets.UTF_8)).also { require(it.optInt("version") == 1) { "PROFILE_STORE_VERSION_UNSUPPORTED" } }
    }

    private fun decode(j: JSONObject, trustConfirmedOverride: Boolean? = null): MobileNodeProfile {
        val chain = ChainRef(j.getString("chainId"), j.getString("networkId"))
        val anchorCheckpoint = decodeCheckpoint(j.getJSONObject("anchorCheckpoint"))
        val current = decodeCheckpoint(j.getJSONObject("current"))
        require(anchorCheckpoint.chain == chain && current.chain == chain) { "PROFILE_CHAIN_MISMATCH" }
        val sourceArray = j.getJSONArray("sources")
        require(sourceArray.length() in 1..MAX_SOURCE_COUNT) { "PROFILE_SOURCE_COUNT_INVALID" }
        val sources = (0 until sourceArray.length()).map { decodeSource(sourceArray.getJSONObject(it)) }
        val budgetJson = j.getJSONObject("budget")
        val profile = MobileNodeProfile(
            j.getString("profileId"),
            TrustAnchor(chain, anchorCheckpoint, j.getString("anchorId"), Base64.decode(j.getString("anchorPayload"), Base64.DEFAULT)),
            current, sources,
            RunBudget(budgetJson.getInt("maxRequests"), budgetJson.getInt("maxAttempts"), budgetJson.getLong("maxResponseBytes"),
                budgetJson.getLong("maxTotalReceivedBytes"), budgetJson.getLong("maxTotalSentBytes"), budgetJson.getLong("deadlineMillis")),
            trustConfirmedOverride ?: j.getBoolean("trustConfirmed")
        )
        require(profile.profileId == profileId(chain)) { "PROFILE_ID_MISMATCH" }
        return profile
    }

    private fun writeAll(profiles: Map<String, MobileNodeProfile>, selectedId: String) {
        val encoded = JSONObject()
        profiles.forEach { (id, p) -> encoded.put(id, encode(p)) }
        val root = JSONObject().put("version", 1).put("selected", selectedId).put("profiles", encoded)
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FILE_BYTES) { "PROFILE_STORE_SIZE_LIMIT" }
        val output = file.startWrite()
        try { output.write(bytes); output.fd.sync(); file.finishWrite(output) }
        catch (t: Throwable) { file.failWrite(output); throw t }
    }

    private fun decodeEthereumPeriod(bytes: ByteArray): Long {
        require(bytes.size == java.lang.Long.BYTES) { "ETHEREUM_CHECKPOINT_PERIOD_CONTEXT_INVALID" }
        return java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.BIG_ENDIAN).long
            .also { require(it >= 0) { "ETHEREUM_CHECKPOINT_PERIOD_CONTEXT_INVALID" } }
    }

    private fun encode(p: MobileNodeProfile) = JSONObject()
        .put("profileId", p.profileId).put("chainId", p.chain.chainId).put("networkId", p.chain.networkId)
        .put("anchorId", p.anchor.anchorId).put("anchorPayload", Base64.encodeToString(p.anchor.payload, Base64.NO_WRAP))
        .put("anchorCheckpoint", encodeCheckpoint(p.anchor.checkpoint)).put("current", encodeCheckpoint(p.current))
        .put("sources", JSONArray().also { array -> p.sources.forEach { array.put(encodeSource(it)) } })
        .put("budget", JSONObject().put("maxRequests", p.budget.maxRequests).put("maxAttempts", p.budget.maxAttempts)
            .put("maxResponseBytes", p.budget.maxResponseBytes).put("maxTotalReceivedBytes", p.budget.maxTotalReceivedBytes)
            .put("maxTotalSentBytes", p.budget.maxTotalSentBytes).put("deadlineMillis", p.budget.deadlineMillis))
        .put("trustConfirmed", p.trustConfirmed)
}
