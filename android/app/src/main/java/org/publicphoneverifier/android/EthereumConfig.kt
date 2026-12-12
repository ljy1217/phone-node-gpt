package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import core.AttestationRecord
import core.ResultStatus
import core.VerificationResult
import ethereum.BeaconApiSource
import ethereum.EthereumCheckpointCandidate
import ethereum.EthereumLightClientConfig
import ethereum.EthereumLiveLightClient
import ethereum.HttpUrlConnectionBeaconTransport
import java.io.File

internal data class EthereumSettings(
    val endpoints: List<String>,
    val operators: List<String>,
    val checkpointRoot: String,
    val checkpointPeriod: Long,
    val checkpointSlot: Long = -1L,
)

internal object EthereumPreferences {
    private const val PREFS = "mobile1_ethereum_v1"

    fun load(context: Context): EthereumSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return EthereumSettings(
            listOf(prefs.getString("endpoint1", "")!!, prefs.getString("endpoint2", "")!!),
            listOf(prefs.getString("operator1", "")!!, prefs.getString("operator2", "")!!),
            prefs.getString("checkpointRoot", "")!!,
            prefs.getLong("checkpointPeriod", -1L),
            prefs.getLong("checkpointSlot", -1L),
        )
    }

    fun save(context: Context, endpoints: List<String>, operators: List<String>, root: String, period: String, slot: String = "") {
        require(endpoints.size == 2 && endpoints.distinct().size == 2 && endpoints.all(::validHttps)) { "TWO_DISTINCT_BEACON_HTTPS_ENDPOINTS_REQUIRED" }
        require(operators.size == 2 && operators.all { it.trim().matches(Regex("[A-Za-z0-9._-]{2,64}")) } &&
            operators.map { it.lowercase() }.distinct().size == 2) { "TWO_DISTINCT_BEACON_OPERATOR_IDS_REQUIRED" }
        val normalizedRoot = root.trim().removePrefix("0x").lowercase()
        require(normalizedRoot.matches(Regex("[0-9a-f]{64}"))) { "ETHEREUM_CHECKPOINT_ROOT_INVALID" }
        val normalizedPeriod = period.trim().toLongOrNull() ?: error("ETHEREUM_CHECKPOINT_PERIOD_INVALID")
        require(normalizedPeriod >= 0) { "ETHEREUM_CHECKPOINT_PERIOD_INVALID" }
        val slotText = slot.trim()
        val normalizedSlot = if (slotText.isEmpty()) -1L else slotText.toLongOrNull()
            ?: error("ETHEREUM_CHECKPOINT_SLOT_INVALID")
        require(normalizedSlot >= -1L) { "ETHEREUM_CHECKPOINT_SLOT_INVALID" }
        EthereumCheckpointStore(context).existingOrNull()?.let { current ->
            require(normalizedRoot == current.root && normalizedPeriod == current.period) { "ETHEREUM_CHECKPOINT_CHANGE_REQUIRES_VERIFIED_ADVANCE" }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("endpoint1", endpoints[0].trim().trimEnd('/'))
            .putString("endpoint2", endpoints[1].trim().trimEnd('/'))
            .putString("operator1", operators[0].trim())
            .putString("operator2", operators[1].trim())
            .putString("checkpointRoot", normalizedRoot)
            .putLong("checkpointPeriod", normalizedPeriod)
            .putLong("checkpointSlot", normalizedSlot)
            .apply()
    }

    fun saveVerifiedCheckpoint(context: Context, root: String, period: Long, slot: Long = -1L) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("checkpointRoot", root.removePrefix("0x").lowercase())
            .putLong("checkpointPeriod", period)
            .putLong("checkpointSlot", slot).apply()
    }

    private fun validHttps(value: String) = runCatching {
        val uri = Uri.parse(value.trim())
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null
    }.getOrDefault(false)
}

/** App-owned monotonic finalized root/period. Verification code returns candidates; only VERIFIED advances it. */
internal class EthereumCheckpointStore(context: Context) {
    data class Checkpoint(val root: String, val period: Long, val slot: Long)
    private val file = AtomicFile(File(context.filesDir, "ethereum-checkpoint-v1.json"))

    @Synchronized fun existingOrNull(): Checkpoint? = if (file.baseFile.exists()) read() else null

    @Synchronized fun loadOrInitialize(settings: EthereumSettings): Checkpoint {
        if (file.baseFile.exists()) return read()
        val root = settings.checkpointRoot.removePrefix("0x").lowercase()
        require(root.matches(Regex("[0-9a-f]{64}")) && settings.checkpointPeriod >= 0) { "ETHEREUM_CHECKPOINT_NOT_CONFIGURED" }
        // The UI trust input is finalized root+period; exact slot is learned from its verified bootstrap.
        return Checkpoint(root, settings.checkpointPeriod, -1L).also(::write)
    }

    @Synchronized fun advance(candidate: EthereumCheckpointCandidate): Checkpoint {
        val previous = read()
        val root = candidate.finalizedRoot.removePrefix("0x").lowercase()
        require(root.matches(Regex("[0-9a-f]{64}")) && candidate.period >= previous.period && candidate.slot >= 0) { "ETHEREUM_CHECKPOINT_CANDIDATE_INVALID" }
        require(previous.slot < 0 || candidate.slot > previous.slot) { "ETHEREUM_CHECKPOINT_NOT_ADVANCED" }
        return Checkpoint(root, candidate.period, candidate.slot).also(::write)
    }

    @Synchronized fun read(): Checkpoint {
        val json = org.json.JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        val root = json.getString("root").lowercase()
        val period = json.getLong("period")
        val slot = json.optLong("slot", -1L)
        require(root.matches(Regex("[0-9a-f]{64}")) && period >= 0 && slot >= -1) { "ETHEREUM_CHECKPOINT_STORE_CORRUPT" }
        return Checkpoint(root, period, slot)
    }

    private fun write(value: Checkpoint) {
        val out = file.startWrite()
        try {
            out.write(org.json.JSONObject().put("root", value.root).put("period", value.period).put("slot", value.slot).toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
            file.finishWrite(out)
        } catch (t: Throwable) { file.failWrite(out); throw t }
    }
}

internal object EthereumAdapterBridge {
    fun verify(settings: EthereumSettings, checkpoint: EthereumCheckpointStore.Checkpoint): Pair<VerificationResult, EthereumCheckpointCandidate?> = try {
        val sources = settings.endpoints.zip(settings.operators).map { (url, operator) -> BeaconApiSource(url, operator) }
        val config = EthereumLightClientConfig(sources, decodeHex(checkpoint.root), checkpoint.period)
        val candidate = EthereumLiveLightClient(config, HttpUrlConnectionBeaconTransport()).sync()
        require(candidate.evidenceDigest.matches(Regex("[0-9a-f]{64}"))) { "ETHEREUM_EVIDENCE_DIGEST_INVALID" }
        val rpcHash = core.sha256(sources.joinToString("\n") { it.baseUrl })
        val record = object : AttestationRecord {
            override val slot = candidate.slot
            override val blockHash = candidate.finalizedRoot.removePrefix("0x").lowercase()
            override val voteSignaturesHash = candidate.evidenceDigest
            override val stakeNumerator = 2L
            override val stakeDenominator = 3L
            override val rpcListHash = rpcHash
            override val status = ResultStatus.VERIFIED
            override val recordFormatVersion = 1
            override val chainIdentifier = "ethereum-mainnet"
            override val adapterName = "ethereum-sync-committee-live"
            override val trustEpoch = candidate.period
            override val trustSnapshotHash = checkpoint.root
            override val blockHashSource = "two-configured-beacon-operators"
            override fun canonicalBytes() = listOf(slot.toString(), blockHash, voteSignaturesHash,
                "$stakeNumerator/$stakeDenominator", rpcListHash, status.name.lowercase(), recordFormatVersion.toString(),
                chainIdentifier, adapterName, trustEpoch.toString(), trustSnapshotHash, blockHashSource)
                .joinToString("\n").toByteArray(Charsets.UTF_8)
        }
        VerificationResult(ResultStatus.VERIFIED, emptyList(), record) to candidate
    } catch (t: Throwable) {
        val detail = t.message ?: t.javaClass.simpleName
        val mismatch = detail.contains("MISMATCH") || detail.contains("DISAGREEMENT") || detail.contains("CONFLICT")
        VerificationResult(if (mismatch) ResultStatus.MISMATCH else ResultStatus.UNVERIFIED, listOf(detail), null) to null
    }

    private fun decodeHex(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
