package org.publicphoneverifier.android

import android.content.Context
import android.net.Uri
import core.AttestationRecord
import core.ResultStatus
import org.json.JSONObject

internal enum class ChainChoice(val label: String) { BITCOIN("비트코인"), ETHEREUM("이더리움"), SOLANA_COMPAT("솔라나 Alpenglow") }

internal data class BitcoinSettings(val sources: List<String>, val checkpoint: CheckpointStore.Checkpoint)

internal object BitcoinDefaults {
    const val SOURCE_ONE = "https://mempool.space/api"
    const val SOURCE_TWO = "https://blockstream.info/api"
    const val CHECKPOINT_HEIGHT = 978000L
    const val CHECKPOINT_HASH = "000000000000000000009b1a0ad2061875defef57afe452ed9cc2582fef62918"
    const val CHECKPOINT_SOURCE = "El Salvador National Bitcoin Office 블록 페이지와 SoChain 블록 페이지에서 해시를 대조, 조회 2026-12-07 UTC"
}

internal object NodePreferences {
    private const val NAME = "mobile1_chain_v1"

    fun chain(context: Context): ChainChoice = runCatching {
        ChainChoice.valueOf(prefs(context).getString("chain", ChainChoice.BITCOIN.name)!!)
    }.getOrDefault(ChainChoice.BITCOIN)

    fun saveChain(context: Context, choice: ChainChoice) {
        prefs(context).edit().putString("chain", choice.name).apply()
    }

    fun bitcoin(context: Context): BitcoinSettings {
        val p = prefs(context)
        val sourceOne = p.getString("source1", BitcoinDefaults.SOURCE_ONE)!!
        val sourceTwo = p.getString("source2", BitcoinDefaults.SOURCE_TWO)!!
        val checkpoint = CheckpointStore(context).getOrCreateDefault()
        return BitcoinSettings(listOf(sourceOne, sourceTwo), checkpoint)
    }

    fun saveBitcoin(context: Context, sourceOne: String, sourceTwo: String, heightText: String, hashText: String) {
        val sources = listOf(sourceOne.trim().trimEnd('/'), sourceTwo.trim().trimEnd('/'))
        require(sources.distinct().size >= 2 && sources.all(::validHttpsSource)) { "TWO_DISTINCT_HTTPS_SOURCES_REQUIRED" }
        val height = heightText.trim().toLongOrNull() ?: error("CHECKPOINT_HEIGHT_INVALID")
        require(height >= 0) { "CHECKPOINT_HEIGHT_INVALID" }
        val hash = hashText.trim().lowercase()
        require(hash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        CheckpointStore(context).saveUserCheckpoint(height, hash)
        prefs(context).edit().putString("source1", sources[0]).putString("source2", sources[1]).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private fun validHttpsSource(value: String): Boolean = runCatching {
        val uri = Uri.parse(value)
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null && uri.query == null
    }.getOrDefault(false)
}

/** Monotonic trust anchor and latest accepted checkpoint; no update is made from a placeholder result. */
internal class CheckpointStore(
    context: Context,
    private val lastSignedRecord: () -> RecordStore.Saved? = { RecordStore(context).read() }
) {
    data class Checkpoint(val height: Long, val hash: String)
    private val file = android.util.AtomicFile(java.io.File(context.filesDir, "bitcoin-checkpoint-v1.json"))

    fun getOrCreateDefault(): Checkpoint = synchronized(LOCK) {
        val checkpoint = if (file.baseFile.exists()) readFile() else Checkpoint(BitcoinDefaults.CHECKPOINT_HEIGHT, BitcoinDefaults.CHECKPOINT_HASH).also(::write)
        recoverFromSignedRecord(checkpoint)
    }

    fun read(): Checkpoint = synchronized(LOCK) {
        recoverFromSignedRecord(readFile())
    }

    fun saveUserCheckpoint(height: Long, hash: String) = synchronized(LOCK) {
        val previous = getOrCreateDefault()
        require(height > previous.height || (height == previous.height && hash.equals(previous.hash, true))) {
            if (height == previous.height) "CHECKPOINT_HASH_CONFLICT" else "CHECKPOINT_ROLLBACK"
        }
        write(Checkpoint(height, hash.lowercase()))
    }

    fun advanceAfterVerified(record: AttestationRecord) = synchronized(LOCK) {
        require(record.status == ResultStatus.VERIFIED && record.chainIdentifier == "bitcoin-mainnet") { "BITCOIN_VERIFIED_RECORD_REQUIRED" }
        val previous = getOrCreateDefault()
        val saved = lastSignedRecord()
        if (previous.height == record.slot && previous.hash.equals(record.blockHash, true) &&
            saved?.status == ResultStatus.VERIFIED.name && saved.chainIdentifier == "bitcoin-mainnet" && saved.slot == record.slot &&
            saved.blockHash.equals(record.blockHash, true)) return@synchronized
        require(record.slot > previous.height) { if (record.slot == previous.height) "DUPLICATE_CHECKPOINT" else "CHECKPOINT_ROLLBACK" }
        require(record.blockHash.matches(Regex("[0-9a-fA-F]{64}"))) { "CHECKPOINT_HASH_INVALID" }
        write(Checkpoint(record.slot, record.blockHash.lowercase()))
    }

    private fun write(checkpoint: Checkpoint) = synchronized(LOCK) {
        val stream = file.startWrite()
        try {
            stream.write(JSONObject().put("height", checkpoint.height).put("hash", checkpoint.hash).toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (t: Throwable) { file.failWrite(stream); throw t }
    }

    private fun readFile(): Checkpoint {
        val json = JSONObject(file.openRead().use { it.readBytes().toString(Charsets.UTF_8) })
        val height = json.getLong("height")
        val hash = json.getString("hash").lowercase()
        require(height >= 0 && hash.matches(Regex("[0-9a-f]{64}"))) { "CHECKPOINT_STORE_INVALID" }
        return Checkpoint(height, hash)
    }

    private fun recoverFromSignedRecord(checkpoint: Checkpoint): Checkpoint {
        val signed = lastSignedRecord() ?: return checkpoint
        if (signed.status != ResultStatus.VERIFIED.name || signed.chainIdentifier != "bitcoin-mainnet" || signed.slot <= checkpoint.height) return checkpoint
        require(signed.blockHash.matches(Regex("[0-9a-fA-F]{64}"))) { "SIGNED_CHECKPOINT_HASH_INVALID" }
        return Checkpoint(signed.slot, signed.blockHash.lowercase()).also(::write)
    }

    companion object { private val LOCK = Any() }
}

internal data class WifiReadiness(val charging: Boolean, val wifi: Boolean, val unmetered: Boolean, val batteryNotLow: Boolean) {
    /** Charging is reported for diagnostics, but safe off-charger work is allowed. */
    val ready: Boolean get() = wifi && unmetered && batteryNotLow
}

internal object ManualCheckGate {
    const val WAIT_MESSAGE = "비종량 Wi-Fi와 배터리 상태를 확인하면 시작합니다"
    fun request(readiness: WifiReadiness, schedule: () -> Unit): String {
        if (!readiness.ready) return WAIT_MESSAGE
        schedule()
        return "확인 작업을 예약했습니다"
    }
}

/** Reflection bridge for the Bitcoin adapter interface. */
internal object BitcoinAdapterBridge {
    data class Outcome(val result: core.VerificationResult, val bytesReceived: Long?)

    fun verify(settings: BitcoinSettings): core.VerificationResult = verifyWithUsage(settings).result

    fun verifyWithUsage(settings: BitcoinSettings): Outcome {
        try {
            val configClass = Class.forName("bitcoin.BitcoinLiveConfig")
            val adapterClass = Class.forName("bitcoin.BitcoinLiveAdapter")
            val verifierClass = Class.forName("bitcoin.BitcoinWorkHeadersEvidenceVerifier")
            val transportClass = Class.forName("bitcoin.HttpGetTransport")
            val defaultTransportClass = Class.forName("bitcoin.UrlGetTransport")
            val transport = defaultTransportClass.getField("INSTANCE").get(null)
            val checkpoint = settings.checkpoint
            val config = configClass.getConstructor(List::class.java, java.lang.Long.TYPE, String::class.java,
                Integer.TYPE, Integer.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE)
                .newInstance(settings.sources, checkpoint.height, checkpoint.hash, 6, 2016, 2_000_000L, 10L)
            val adapter = adapterClass.getConstructor(configClass, transportClass).newInstance(config, transport) as core.ChainAdapter
            val verifier = verifierClass.getDeclaredConstructor().newInstance() as core.EvidenceVerifier
            val trust = core.TrustSnapshot(epoch = 0, members = emptyList(), checkpoint = core.FinalizedPoint(checkpoint.height, checkpoint.hash), chainIdentifier = "bitcoin-mainnet")
            val result = core.VerificationEngine(AndroidEd25519Verifier(), maxBytes = 2_000_000L,
                evidenceVerifiers = listOf(verifier)).verify(adapter, trust)
            val usage = adapterClass.getMethod("dataUsage").invoke(adapter) as? core.DataUsage
            return Outcome(result, usage?.bytes)
        } catch (_: ClassNotFoundException) {
            return Outcome(core.VerificationResult(core.ResultStatus.UNVERIFIED, listOf("BITCOIN_ADAPTER_NOT_MERGED"), null), null)
        } catch (t: Throwable) {
            return Outcome(core.VerificationResult(core.ResultStatus.ERROR,
                listOf("BITCOIN_ADAPTER_INTERFACE_MISMATCH:${t.javaClass.simpleName}:${t.message ?: "unknown"}"), null), null)
        }
    }
}
