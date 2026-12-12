package ethereum

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bouncycastle.crypto.bls.BLS12_381G1
import org.bouncycastle.crypto.bls.BLS12_381ProofOfPossession
import org.bouncycastle.crypto.bls.BLS12_381Serialization
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.math.BigInteger
import java.util.Locale

data class SyncCommittee(val publicKeys: List<ByteArray>, val aggregatePublicKey: ByteArray) {
    init {
        require(publicKeys.size == 512) { "SYNC_COMMITTEE_SIZE_INVALID" }
        require(publicKeys.all { it.size == 48 } && aggregatePublicKey.size == 48) { "SYNC_COMMITTEE_KEY_LENGTH_INVALID" }
    }

    fun hashTreeRoot(): ByteArray {
        val keysRoot = merkleize(publicKeys.map(::bytes48Root))
        return sha256(keysRoot + bytes48Root(aggregatePublicKey))
    }
}

private fun bytes48Root(value: ByteArray): ByteArray {
    require(value.size == 48)
    val chunks = listOf(value.copyOfRange(0, 32), value.copyOfRange(32, 48) + ByteArray(16))
    return sha256(chunks[0] + chunks[1])
}

data class EthereumForkRule(
    val activationEpoch: Long,
    val apiVersion: String,
    val forkVersion: ByteArray,
    val currentCommitteeGindex: Long,
    val nextCommitteeGindex: Long,
    val finalizedRootGindex: Long,
)

/** Mainnet constants copied from the official consensus-specs mainnet configuration. */
object EthereumMainnetForks {
    const val GENESIS_VALIDATORS_ROOT = "4b363db94e286120d76eb905340fdd4e54bfe9f06bf33ff6cf5ad27f511bfe95"
    const val GENESIS_TIME_SECONDS = 1_606_824_023L
    private val old = Triple(54L, 55L, 105L)
    private val electra = Triple(86L, 87L, 169L)
    private val fixedRules: List<EthereumForkRule> = listOf(
        rule(0, "phase0", "00000000", old),
        rule(74_240, "altair", "01000000", old),
        rule(144_896, "bellatrix", "02000000", old),
        rule(194_048, "capella", "03000000", old),
        rule(269_568, "deneb", "04000000", old),
        rule(364_032, "electra", "05000000", electra),
        rule(411_392, "fulu", "06000000", electra),
    )
    val rules: List<EthereumForkRule> get() = fixedRules.map { it.copy(forkVersion = it.forkVersion.clone()) }

    private fun rule(epoch: Long, name: String, version: String, indices: Triple<Long, Long, Long>) =
        EthereumForkRule(epoch, name, hexBytes(version), indices.first, indices.second, indices.third)
}

data class EthereumLightClientConfig(
    val sources: List<BeaconApiSource>,
    val checkpointRoot: ByteArray,
    val checkpointPeriod: Long,
    val genesisValidatorsRoot: ByteArray = hexBytes(EthereumMainnetForks.GENESIS_VALIDATORS_ROOT),
    val slotsPerEpoch: Long = 32,
    val epochsPerSyncCommitteePeriod: Long = 256,
    val maxTotalResponseBytes: Long = HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong(),
    val updateCount: Int = 128,
    val maxSignatureAgeSlots: Long = 8_192,
    val expectedCheckpointSlot: Long? = null,
) {
    val forkRules: List<EthereumForkRule> get() = EthereumMainnetForks.rules

    init {
        require(sources.size >= 2) { "TWO_BEACON_SOURCES_REQUIRED" }
        require(sources.map { java.net.URI(it.baseUrl).host.lowercase(Locale.ROOT) }.distinct().size >= 2) { "BEACON_SOURCES_MUST_USE_DISTINCT_HOSTS" }
        require(sources.map { it.operatorId.lowercase(Locale.ROOT) }.distinct().size >= 2) { "BEACON_SOURCES_MUST_USE_DISTINCT_OPERATORS" }
        require(checkpointRoot.size == 32 && genesisValidatorsRoot.size == 32) { "ETHEREUM_ROOT_LENGTH_INVALID" }
        require(checkpointPeriod >= 0 && slotsPerEpoch == 32L && epochsPerSyncCommitteePeriod == 256L) { "ETHEREUM_MAINNET_PERIOD_CONFIG_INVALID" }
        require(maxTotalResponseBytes in 1..HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()) { "BEACON_TOTAL_RESPONSE_LIMIT_INVALID" }
        require(updateCount in 1..128) { "BEACON_UPDATES_RANGE_INVALID" }
        require(maxSignatureAgeSlots in 1..8_192L) { "SIGNATURE_AGE_LIMIT_INVALID" }
        require(expectedCheckpointSlot == null || (expectedCheckpointSlot >= 0 && periodAt(expectedCheckpointSlot) == checkpointPeriod)) {
            "ETHEREUM_CHECKPOINT_SLOT_PERIOD_MISMATCH"
        }
        require(forkRules.last().apiVersion == "fulu" && forkRules.first().activationEpoch == 0L &&
            forkRules.zipWithNext().all { (a, b) -> a.activationEpoch < b.activationEpoch } &&
            forkRules.all { it.forkVersion.size == 4 && it.currentCommitteeGindex > 1 && it.nextCommitteeGindex > 1 &&
                it.finalizedRootGindex > 1 && it.apiVersion.matches(Regex("[a-z0-9]+")) }) { "ETHEREUM_FORK_SCHEDULE_INVALID" }
        require(genesisValidatorsRoot.hex().equals(EthereumMainnetForks.GENESIS_VALIDATORS_ROOT, true)) { "ETHEREUM_GENESIS_ROOT_MISMATCH" }
    }

    fun periodAt(slot: Long): Long {
        require(slot >= 0)
        return slot / Math.multiplyExact(slotsPerEpoch, epochsPerSyncCommitteePeriod)
    }

    fun currentMainnetSlot(nowMillis: Long = System.currentTimeMillis()): Long {
        val elapsedSeconds = nowMillis / 1_000L - EthereumMainnetForks.GENESIS_TIME_SECONDS
        return if (elapsedSeconds <= 0) 0L else elapsedSeconds / 12L
    }

    fun forkAtSlot(slot: Long): EthereumForkRule {
        require(slot >= 0)
        val epoch = slot / slotsPerEpoch
        val rule = forkRules.lastOrNull { it.activationEpoch <= epoch } ?: error("ETHEREUM_FORK_UNSUPPORTED")
        require(forkRules.last().apiVersion == "fulu") { "ETHEREUM_FORK_SCHEDULE_INCOMPLETE" }
        return rule
    }
}

data class LightClientBootstrapData(val apiVersion: String, val header: BeaconHeader,
    val currentSyncCommittee: SyncCommittee, val currentSyncCommitteeBranch: List<ByteArray>)

data class BeaconLightClientUpdateData(
    val apiVersion: String,
    val attestedHeader: BeaconHeader,
    val finalizedHeader: BeaconHeader?,
    val finalityBranch: List<ByteArray>?,
    val nextSyncCommittee: SyncCommittee?,
    val nextSyncCommitteeBranch: List<ByteArray>?,
    val syncCommitteeBits: ByteArray,
    val aggregateSignature: ByteArray,
    val signatureSlot: Long,
)

data class EthereumCheckpointCandidate(val finalizedRoot: String, val period: Long, val slot: Long,
    val sources: List<String>, val bytesReceived: Long, val evidenceDigest: String = "")

internal fun ethereumForkVersionSlot(signatureSlot: Long): Long {
    require(signatureSlot >= 0) { "SIGNATURE_SLOT_INVALID" }
    return maxOf(signatureSlot, 1L) - 1L
}

internal fun isAllowedSignaturePeriod(signaturePeriod: Long, storePeriod: Long, nextCommitteeKnown: Boolean): Boolean =
    signaturePeriod == storePeriod || (nextCommitteeKnown && signaturePeriod == storePeriod + 1L)

internal fun isAllowedNextCommitteeAttestedPeriod(attestedPeriod: Long, storePeriod: Long, nextCommitteeKnown: Boolean): Boolean =
    if (!nextCommitteeKnown) attestedPeriod == storePeriod else attestedPeriod == storePeriod || attestedPeriod == storePeriod + 1L

internal fun isFreshSignatureSlot(signatureSlot: Long, currentSlot: Long, maxAgeSlots: Long): Boolean =
    signatureSlot >= 0 && currentSlot >= signatureSlot && maxAgeSlots >= 0 && currentSlot - signatureSlot <= maxAgeSlots

internal fun advancesFinalizedSlot(finalizedSlot: Long, bootstrapSlot: Long, storedSlot: Long): Boolean =
    finalizedSlot > maxOf(bootstrapSlot, storedSlot)

/**
 * Standard Beacon API light-client sync. A result is returned only after both
 * independent sources provide cryptographically valid finality updates for the same root.
 */
class EthereumLiveLightClient(private val config: EthereumLightClientConfig, private val transport: BeaconHttpTransport) {

    fun sync(currentSlot: Long = config.currentMainnetSlot(), control: BeaconRequestControl = BeaconRequestControl()): EthereumCheckpointCandidate {
        require(currentSlot >= 0) { "CURRENT_SLOT_INVALID" }
        val api = BeaconApiClient(config, transport, config.maxTotalResponseBytes, control)
        val checkpointHex = "0x${config.checkpointRoot.hex()}"
        val bootstrapBySource = config.sources.map { source ->
            val bootstrap = api.bootstrap(source, checkpointHex)
            verifyBootstrap(bootstrap, checkpointHex)
            source to bootstrap
        }
        val bootstrapCommitteeRoot = bootstrapBySource.first().second.currentSyncCommittee.hashTreeRoot()
        require(bootstrapBySource.all { it.second.currentSyncCommittee.hashTreeRoot().contentEquals(bootstrapCommitteeRoot) }) {
            "BEACON_BOOTSTRAP_COMMITTEE_MISMATCH"
        }
        val bootSlot = bootstrapBySource.first().second.header.slot
        require(bootSlot <= currentSlot) { "BOOTSTRAP_CHECKPOINT_IN_FUTURE" }
        config.expectedCheckpointSlot?.let { expected ->
            require(bootSlot == expected) { "BOOTSTRAP_CHECKPOINT_SLOT_MISMATCH" }
        }
        require(bootstrapBySource.all { it.second.header.hashTreeRoot().contentEquals(bootstrapBySource.first().second.header.hashTreeRoot()) }) {
            "BEACON_BOOTSTRAP_HEADER_MISMATCH"
        }
        val bootstrapPeriod = config.periodAt(bootSlot)
        require(bootstrapPeriod == config.checkpointPeriod) { "CHECKPOINT_PERIOD_MISMATCH" }

        val committees = mutableMapOf(bootstrapPeriod to bootstrapBySource.first().second.currentSyncCommittee)
        var storedFinalizedSlot = bootSlot
        var storedFinalizedRoot = bootstrapBySource.first().second.header.hashTreeRoot()
        var nextCommitteeKnown = false
        val currentPeriod = config.periodAt(currentSlot)
        require(currentPeriod - bootstrapPeriod < config.updateCount) { "SYNC_PERIOD_CATCHUP_LIMIT_EXCEEDED" }
        val requestedUpdateCount = (currentPeriod - bootstrapPeriod + 1).coerceIn(1L, config.updateCount.toLong()).toInt()
        val updates = config.sources.flatMap { source -> api.updates(source, bootstrapPeriod, requestedUpdateCount) }
            .distinctBy { "${it.signatureSlot}:${it.nextSyncCommittee?.hashTreeRoot()?.hex() ?: ""}" }
            .sortedBy { it.signatureSlot }
        require(updates.size <= MAX_VERIFIED_UPDATES_PER_RUN) { "BEACON_UPDATE_RESOURCE_LIMIT:${updates.size}" }
        for (update in updates) {
            control.check()
            if (update.signatureSlot <= bootSlot) continue
            val signaturePeriod = config.periodAt(update.signatureSlot)
            verifyApiVersion(update.apiVersion, update.attestedHeader.slot)
            val storePeriod = config.periodAt(storedFinalizedSlot)
            require(isAllowedSignaturePeriod(signaturePeriod, storePeriod, nextCommitteeKnown)) {
                "SYNC_COMMITTEE_PERIOD_SKIP_OR_ROLLBACK"
            }
            val current = committees[signaturePeriod] ?: error("SYNC_COMMITTEE_FOR_SIGNATURE_PERIOD_UNKNOWN")
            verifySignature(update, current, currentSlot, control)
            update.finalizedHeader?.let { finalized ->
                val branch = update.finalityBranch ?: error("FINALITY_BRANCH_MISSING")
                val rule = config.forkAtSlot(update.attestedHeader.slot)
                verifyBranch(finalized.hashTreeRoot(), branch, rule.finalizedRootGindex,
                    update.attestedHeader.stateRoot, "FINALITY_BRANCH_INVALID")
                val finalizedRoot = finalized.hashTreeRoot()
                if (finalized.slot > storedFinalizedSlot) {
                    storedFinalizedSlot = finalized.slot
                    storedFinalizedRoot = finalizedRoot
                } else if (finalized.slot == storedFinalizedSlot) {
                    require(finalizedRoot.contentEquals(storedFinalizedRoot)) { "FINALIZED_ROOT_CONFLICT_AT_SAME_SLOT" }
                }
            }
            val next = update.nextSyncCommittee
            if (next != null) {
                val branch = update.nextSyncCommitteeBranch ?: error("NEXT_SYNC_COMMITTEE_BRANCH_MISSING")
                val attestedPeriod = config.periodAt(update.attestedHeader.slot)
                require(isAllowedNextCommitteeAttestedPeriod(attestedPeriod, storePeriod, nextCommitteeKnown)) {
                    "NEXT_SYNC_COMMITTEE_PERIOD_SKIP_OR_ROLLBACK"
                }
                val nextPeriod = Math.addExact(attestedPeriod, 1L)
                val branchRule = config.forkAtSlot(update.attestedHeader.slot)
                verifyBranch(next.hashTreeRoot(), branch, branchRule.nextCommitteeGindex,
                    update.attestedHeader.stateRoot, "NEXT_SYNC_COMMITTEE_BRANCH_INVALID")
                val old = committees[nextPeriod]
                require(old == null || old.hashTreeRoot().contentEquals(next.hashTreeRoot())) { "NEXT_SYNC_COMMITTEE_CONFLICT" }
                committees[nextPeriod] = next
            }
            nextCommitteeKnown = committees.containsKey(config.periodAt(storedFinalizedSlot) + 1L)
        }

        val verifiedFinality = config.sources.map { source ->
            control.check()
            val finality = api.finalityUpdate(source)
            verifyApiVersion(finality.apiVersion, finality.attestedHeader.slot)
            val finalized = finality.finalizedHeader ?: error("FINALIZED_HEADER_MISSING")
            val branch = finality.finalityBranch ?: error("FINALITY_BRANCH_MISSING")
            val signaturePeriod = config.periodAt(finality.signatureSlot)
            val storePeriod = config.periodAt(storedFinalizedSlot)
            require(isAllowedSignaturePeriod(signaturePeriod, storePeriod, nextCommitteeKnown)) {
                "SYNC_COMMITTEE_PERIOD_SKIP_OR_ROLLBACK"
            }
            val committee = committees[signaturePeriod] ?: error("SYNC_COMMITTEE_FOR_SIGNATURE_PERIOD_UNKNOWN")
            verifySignature(finality, committee, currentSlot, control)
            val rule = config.forkAtSlot(finality.attestedHeader.slot)
            verifyBranch(finalized.hashTreeRoot(), branch, rule.finalizedRootGindex,
                finality.attestedHeader.stateRoot, "FINALITY_BRANCH_INVALID")
            require(finalized.slot >= storedFinalizedSlot) { "FINALITY_ROLLBACK_BEFORE_CHECKPOINT" }
            require(advancesFinalizedSlot(finalized.slot, bootSlot, storedFinalizedSlot)) { "FINALITY_DID_NOT_ADVANCE" }
            source to finality
        }
        val root = (verifiedFinality.first().second.finalizedHeader ?: error("FINALIZED_HEADER_MISSING")).hashTreeRoot()
        require(verifiedFinality.all { (it.second.finalizedHeader ?: error("FINALIZED_HEADER_MISSING")).hashTreeRoot().contentEquals(root) }) { "BEACON_FINALIZED_ROOT_MISMATCH" }
        val finalizedSlot = (verifiedFinality.first().second.finalizedHeader ?: error("FINALIZED_HEADER_MISSING")).slot
        require(config.periodAt(finalizedSlot) >= config.checkpointPeriod) { "CHECKPOINT_ROLLBACK" }
        val evidenceMaterial = verifiedFinality.flatMap { (source, update) ->
            source.baseUrl.toByteArray(Charsets.UTF_8).toList() + update.syncCommitteeBits.toList() +
                update.aggregateSignature.toList() + update.attestedHeader.hashTreeRoot().toList() +
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(update.signatureSlot).array().toList()
        }.toByteArray()
        return EthereumCheckpointCandidate("0x${root.hex()}", config.periodAt(finalizedSlot), finalizedSlot,
            verifiedFinality.map { it.first.baseUrl }, api.bytesReceived, sha256(evidenceMaterial).hex())
    }

    private fun verifyBootstrap(bootstrap: LightClientBootstrapData, checkpointHex: String) {
        verifyApiVersion(bootstrap.apiVersion, bootstrap.header.slot)
        require(bootstrap.header.hashTreeRoot().hex().equals(checkpointHex.removePrefix("0x"), true)) {
            "BOOTSTRAP_CHECKPOINT_ROOT_MISMATCH"
        }
        val rule = config.forkAtSlot(bootstrap.header.slot)
        verifyBranch(bootstrap.currentSyncCommittee.hashTreeRoot(), bootstrap.currentSyncCommitteeBranch,
            rule.currentCommitteeGindex, bootstrap.header.stateRoot, "CURRENT_SYNC_COMMITTEE_BRANCH_INVALID")
    }

    private fun verifyApiVersion(version: String, slot: Long) {
        val rule = config.forkAtSlot(slot)
        require(version.equals(rule.apiVersion, true)) { "BEACON_API_FORK_VERSION_MISMATCH" }
    }

    private fun verifySignature(
        update: BeaconLightClientUpdateData,
        committee: SyncCommittee,
        currentSlot: Long,
        control: BeaconRequestControl
    ) {
        control.check()
        val bits = update.syncCommitteeBits
        require(bits.size == 64 && update.aggregateSignature.size == 96) { "SYNC_AGGREGATE_LENGTH_INVALID" }
        require(isFreshSignatureSlot(update.signatureSlot, currentSlot, config.maxSignatureAgeSlots)) {
            if (update.signatureSlot > currentSlot) "SIGNATURE_SLOT_IN_FUTURE" else "SIGNATURE_SLOT_STALE_OR_INVALID"
        }
        require(update.signatureSlot > update.attestedHeader.slot) { "SIGNATURE_SLOT_NOT_AFTER_ATTESTED_SLOT" }
        update.finalizedHeader?.let { require(update.attestedHeader.slot >= it.slot) { "ATTESTED_SLOT_BEFORE_FINALIZED_SLOT" } }
        val selected = (0 until 512).filter { bit(bits, it) }
        require(hasSyncCommitteeSupermajority(bits)) { "SYNC_COMMITTEE_QUORUM_NOT_MET:${selected.size}/512" }
        val forkVersionSlot = ethereumForkVersionSlot(update.signatureSlot)
        val signingRule = config.forkAtSlot(forkVersionSlot)
        val signingRoot = ethereumSigningRoot(update.attestedHeader, signingRule.forkVersion, config.genesisValidatorsRoot)
        val curve = BLS12_381G1.createCurve()
        val publicKeys = selected.mapIndexed { selectedIndex, i ->
            if (selectedIndex % 16 == 0) control.check()
            val point = BLS12_381Serialization.decompressG1(committee.publicKeys[i], curve)
            require(point.multiply(BLS12_381G1.ORDER).isInfinity) { "BLS_PUBLIC_KEY_NOT_IN_SUBGROUP" }
            point
        }.toTypedArray()
        val aggregate = BLS12_381Serialization.decompressG2(update.aggregateSignature)
        control.check()
        require(BLS12_381ProofOfPossession.fastAggregateVerify(publicKeys, signingRoot, aggregate)) {
            "BLS_AGGREGATE_SIGNATURE_INVALID"
        }
        control.check()
    }

    private fun verifyBranch(leafRoot: ByteArray, branch: List<ByteArray>, generalizedIndex: Long,
        expectedRoot: ByteArray, error: String) {
        require(sszMerkleBranchMatches(leafRoot, branch, generalizedIndex, expectedRoot)) { error }
    }
}

internal fun sszMerkleBranchMatches(leafRoot: ByteArray, branch: List<ByteArray>, generalizedIndex: Long,
    expectedRoot: ByteArray): Boolean {
    if (leafRoot.size != 32 || expectedRoot.size != 32 || generalizedIndex <= 1) return false
    val expectedDepth = 63 - java.lang.Long.numberOfLeadingZeros(generalizedIndex)
    if (branch.size != expectedDepth || branch.any { it.size != 32 }) return false
    var value = leafRoot
    var index = generalizedIndex
    for (sibling in branch) {
        value = if ((index and 1L) == 0L) sha256(value + sibling) else sha256(sibling + value)
        index = index ushr 1
    }
    return index == 1L && value.contentEquals(expectedRoot)
}

internal fun ethereumSigningRoot(header: BeaconHeader, forkVersion: ByteArray, genesisValidatorsRoot: ByteArray): ByteArray {
    require(forkVersion.size == 4 && genesisValidatorsRoot.size == 32) { "ETHEREUM_DOMAIN_INPUT_INVALID" }
    val forkDataRoot = sha256(forkVersion + ByteArray(28) + genesisValidatorsRoot)
    val domain = hexBytes("07000000") + forkDataRoot.copyOfRange(0, 28)
    return sha256(header.hashTreeRoot() + domain)
}

internal fun hasSyncCommitteeSupermajority(bits: ByteArray): Boolean =
    bits.size == 64 && (0 until 512).count { bit(bits, it) } >= 342

internal class BeaconApiClient(
    private val config: EthereumLightClientConfig,
    private val transport: BeaconHttpTransport,
    private val maxTotalBytes: Long,
    private val control: BeaconRequestControl,
) {
    var bytesReceived: Long = 0
        private set

    fun bootstrap(source: BeaconApiSource, root: String): LightClientBootstrapData {
        val parsed = envelope(request(source.bootstrapUrl(root)).body)
        val data = parsed.second
        val header = parseHeader(data.objectOrThrow("header"))
        val committeeObject = data.objectOrThrow("current_sync_committee")
        val committee = parseCommittee(committeeObject)
        val branch = parseBranch(data.arrayOrThrow("current_sync_committee_branch"))
        return LightClientBootstrapData(parsed.first, header, committee, branch)
    }

    fun updates(source: BeaconApiSource, startPeriod: Long, count: Int): List<BeaconLightClientUpdateData> {
        val body = request(source.updatesUrl(startPeriod, count)).body
        val root = parseJson(body)
        require(root.isJsonArray) { "BEACON_UPDATES_DATA_MISSING" }
        val data = root.asJsonArray
        require(data.size() <= count) { "BEACON_UPDATES_COUNT_EXCEEDED" }
        return data.map { parseUpdateEnvelope(it.asJsonObject, requireFinalized = false) }
    }

    fun finalityUpdate(source: BeaconApiSource): BeaconLightClientUpdateData {
        val response = request(source.finalityUpdateUrl())
        return parseUpdateEnvelope(parseJson(response.body).asJsonObject, requireFinalized = true)
    }

    private fun envelope(bytes: ByteArray): Pair<String, JsonObject> {
        val root = parseJson(bytes).asJsonObject
        val version = root.requiredString("version").lowercase(Locale.ROOT)
        val data = root.objectOrThrow("data")
        return version to data
    }

    private fun parseUpdateEnvelope(envelope: JsonObject, requireFinalized: Boolean): BeaconLightClientUpdateData {
        val version = envelope.requiredString("version").lowercase(Locale.ROOT)
        val data = envelope.objectOrThrow("data")
        val attested = parseHeader(data.objectOrThrow("attested_header"))
        require(version.equals(config.forkAtSlot(attested.slot).apiVersion, true)) { "BEACON_API_FORK_VERSION_MISMATCH" }
        val rawFinalityBranch = data.get("finality_branch")?.takeUnless { it.isJsonNull }?.let { parseBranch(it.asJsonArray) }
        val hasFinality = rawFinalityBranch?.any { node -> node.any { it != 0.toByte() } } == true
        val finalized = if (hasFinality) data.get("finalized_header")?.takeUnless { it.isJsonNull }?.let { parseHeader(it.asJsonObject) }
            else null
        val finalityBranch = if (hasFinality) rawFinalityBranch else null
        if (requireFinalized) require(finalized != null && finalityBranch != null) { "FINALITY_DATA_MISSING" }
        val rawNextBranch = data.get("next_sync_committee_branch")?.takeUnless { it.isJsonNull }?.let { parseBranch(it.asJsonArray) }
        val hasNext = rawNextBranch?.any { node -> node.any { it != 0.toByte() } } == true
        val next = if (hasNext) data.get("next_sync_committee")?.takeUnless { it.isJsonNull }?.let { parseCommittee(it.asJsonObject) }
            else null
        val nextBranch = if (hasNext) rawNextBranch else null
        if (hasNext) require(next != null && nextBranch != null) { "NEXT_SYNC_COMMITTEE_DATA_MISSING" }
        val syncAggregate = data.objectOrThrow("sync_aggregate")
        return BeaconLightClientUpdateData(version,
            attested, finalized, finalityBranch, next, nextBranch,
            parseHex(syncAggregate.requiredString("sync_committee_bits"), 64),
            parseHex(syncAggregate.requiredString("sync_committee_signature"), 96),
            data.requiredLong("signature_slot"))
    }

    internal fun parseHeader(obj: JsonObject): BeaconHeader {
        val beacon = obj.objectOrThrow("beacon")
        val header = BeaconHeader(beacon.requiredLong("slot"), beacon.requiredLong("proposer_index"),
            parseHex(beacon.requiredString("parent_root"), 32), parseHex(beacon.requiredString("state_root"), 32),
            parseHex(beacon.requiredString("body_root"), 32))
        val rule = config.forkAtSlot(header.slot)
        val capellaActive = header.slot / config.slotsPerEpoch >= 194_048L
        if (capellaActive) {
            val execution = obj.objectOrThrow("execution")
            val branch = parseBranch(obj.arrayOrThrow("execution_branch"))
            val executionRoot = executionPayloadHeaderRoot(execution, rule.apiVersion)
            require(sszMerkleBranchMatches(executionRoot, branch, 25L, header.bodyRoot)) { "EXECUTION_PAYLOAD_BRANCH_INVALID" }
        } else {
            require(!obj.has("execution") && !obj.has("execution_branch")) { "PRE_CAPELLA_HEADER_SHAPE_INVALID" }
        }
        return header
    }

    private fun executionPayloadHeaderRoot(obj: JsonObject, apiVersion: String): ByteArray {
        val baseFields = mutableListOf(
            parseHex(obj.requiredString("parent_hash"), 32),
            parseHex(obj.requiredString("fee_recipient"), 20).let { it + ByteArray(12) },
            parseHex(obj.requiredString("state_root"), 32),
            parseHex(obj.requiredString("receipts_root"), 32),
            bytes256Root(parseHex(obj.requiredString("logs_bloom"), 256)),
            parseHex(obj.requiredString("prev_randao"), 32),
            uint64Root(obj.requiredLong("block_number")),
            uint64Root(obj.requiredLong("gas_limit")),
            uint64Root(obj.requiredLong("gas_used")),
            uint64Root(obj.requiredLong("timestamp")),
            extraDataRoot(parseVariableHex(obj.requiredString("extra_data"))),
            uint256Root(obj.requiredString("base_fee_per_gas")),
            parseHex(obj.requiredString("block_hash"), 32),
            parseHex(obj.requiredString("transactions_root"), 32),
            parseHex(obj.requiredString("withdrawals_root"), 32),
        )
        if (apiVersion != "capella") {
            baseFields += uint64Root(obj.requiredLong("blob_gas_used"))
            baseFields += uint64Root(obj.requiredLong("excess_blob_gas"))
        }
        return merkleize(baseFields)
    }

    private fun bytes256Root(value: ByteArray): ByteArray {
        require(value.size == 256)
        return merkleize(value.toList().chunked(32).map { chunk -> chunk.toByteArray() })
    }

    private fun extraDataRoot(value: ByteArray): ByteArray {
        require(value.size <= 32) { "EXECUTION_EXTRA_DATA_TOO_LONG" }
        val chunk = value + ByteArray(32 - value.size)
        return sha256(chunk + uint64Root(value.size.toLong()))
    }

    private fun uint256Root(value: String): ByteArray {
        val n = value.toBigIntegerOrNull() ?: error("BEACON_UINT256_INVALID")
        require(n.signum() >= 0 && n.bitLength() <= 256) { "BEACON_UINT256_OUT_OF_RANGE" }
        val bigEndian = n.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, 33) else it }
        require(bigEndian.size <= 32) { "BEACON_UINT256_OUT_OF_RANGE" }
        return ByteArray(32).also { out -> bigEndian.reversedArray().copyInto(out) }
    }

    private fun parseVariableHex(value: String): ByteArray {
        require(value.length <= 66) { "EXECUTION_EXTRA_DATA_TOO_LONG" }
        require(value.startsWith("0x") && value.length % 2 == 0 && value.drop(2).all { it.digitToIntOrNull(16) != null }) {
            "BEACON_HEX_INVALID"
        }
        return hexBytes(value)
    }

    private fun parseCommittee(obj: JsonObject): SyncCommittee {
        val publicKeys = obj.arrayOrThrow("pubkeys")
        require(publicKeys.size() == SYNC_COMMITTEE_SIZE) { "SYNC_COMMITTEE_SIZE_INVALID" }
        val keys = publicKeys.map { parseHex(it.asString, 48) }
        return SyncCommittee(keys, parseHex(obj.requiredString("aggregate_pubkey"), 48))
    }

    private fun parseBranch(array: JsonArray): List<ByteArray> {
        require(array.size() <= MAX_MERKLE_BRANCH_DEPTH) { "BEACON_BRANCH_TOO_DEEP" }
        return array.map { parseHex(it.asString, 32) }
    }

    private fun parseJson(bytes: ByteArray): JsonElement {
        require(bytes.isNotEmpty()) { "BEACON_RESPONSE_EMPTY" }
        val text = bytes.toString(Charsets.UTF_8)
        BeaconJsonBounds.check(text)
        return try { JsonParser.parseString(text) } catch (e: RuntimeException) { throw IllegalArgumentException("BEACON_JSON_INVALID", e) }
    }

    private fun countBytes(count: Int) {
        bytesReceived = Math.addExact(bytesReceived, count.toLong())
        require(bytesReceived <= maxTotalBytes) { "BEACON_TOTAL_RESPONSE_TOO_LARGE:$bytesReceived" }
    }

    internal fun request(url: String): BeaconHttpResponse {
        control.check()
        val remaining = maxTotalBytes - bytesReceived
        require(remaining > 0) { "BEACON_TOTAL_RESPONSE_TOO_LARGE:$bytesReceived" }
        val perRequest = minOf(remaining, HttpUrlConnectionBeaconTransport.MAX_RESPONSE_BYTES.toLong()).toInt()
        val response = transport.get(url, control, perRequest)
        countBytes(response.bytesReceived)
        require(response.statusCode == 200) { "BEACON_HTTP_STATUS:${response.statusCode}" }
        return response
    }
}

private const val SYNC_COMMITTEE_SIZE = 512
private const val MAX_MERKLE_BRANCH_DEPTH = 16
private const val MAX_VERIFIED_UPDATES_PER_RUN = 128

/** Reject pathological JSON before Gson allocates a full object tree. */
internal object BeaconJsonBounds {
    const val MAX_DEPTH = 32
    const val MAX_STRUCTURAL_TOKENS = 32_768
    const val MAX_STRING_CHARS = 262_144

    fun check(text: String) {
        require(text.isNotEmpty()) { "BEACON_RESPONSE_EMPTY" }
        var depth = 0
        var tokens = 0
        var stringChars = 0
        var inString = false
        var escaped = false
        var inPrimitive = false
        for (char in text) {
            if (inString) {
                if (escaped) escaped = false
                else when (char) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                    else -> {
                        stringChars++
                        require(stringChars <= MAX_STRING_CHARS) { "BEACON_JSON_STRING_TOO_LONG" }
                    }
                }
                continue
            }
            if (char.isWhitespace()) {
                inPrimitive = false
                continue
            }
            when (char) {
                '"' -> { inPrimitive = false; inString = true; stringChars = 0; tokens++ }
                '{', '[' -> { inPrimitive = false; depth++; tokens++; require(depth <= MAX_DEPTH) { "BEACON_JSON_DEPTH_LIMIT" } }
                '}', ']' -> { inPrimitive = false; depth--; tokens++; require(depth >= 0) { "BEACON_JSON_INVALID" } }
                ',', ':' -> { inPrimitive = false; tokens++ }
                else -> if (!inPrimitive) { inPrimitive = true; tokens++ }
            }
            require(tokens <= MAX_STRUCTURAL_TOKENS) { "BEACON_JSON_TOKEN_LIMIT" }
        }
        require(!inString && depth == 0) { "BEACON_JSON_INVALID" }
    }
}

private fun JsonObject.requiredString(name: String): String {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(!value.isJsonNull && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "BEACON_JSON_FIELD_INVALID:$name" }
    return value.asString
}

private fun JsonObject.requiredLong(name: String): Long {
    val value = requiredString(name)
    return value.toLongOrNull() ?: error("BEACON_JSON_NUMBER_INVALID:$name")
}

private fun JsonObject.objectOrThrow(name: String): JsonObject {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(value.isJsonObject) { "BEACON_JSON_OBJECT_INVALID:$name" }
    return value.asJsonObject
}

private fun JsonObject.arrayOrThrow(name: String): JsonArray {
    val value = get(name) ?: error("BEACON_JSON_FIELD_MISSING:$name")
    require(value.isJsonArray) { "BEACON_JSON_ARRAY_INVALID:$name" }
    return value.asJsonArray
}

private fun parseHex(value: String, exactBytes: Int): ByteArray {
    require(value.startsWith("0x") && value.length == 2 + exactBytes * 2 && value.drop(2).all { it.digitToIntOrNull(16) != null }) {
        "BEACON_HEX_INVALID"
    }
    return hexBytes(value)
}
