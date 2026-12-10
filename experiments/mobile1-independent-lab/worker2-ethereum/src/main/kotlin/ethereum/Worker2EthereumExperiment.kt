package ethereum

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Offline Ethereum light-client proof micro-experiment.
 * The production baseline is invoked reflectively so this module does not copy production code.
 */
class Worker2EthereumExperiment : MobileExperiment {
    override val id = "worker2-ethereum-ssz"
    override val title = "Ethereum light-client JSON and SSZ branch processing"
    override val techniques = listOf(
        Technique(BASELINE, "Existing BeaconApiClient parser + production SSZ branches + production BLS", true),
        Technique(PAIR, "SHA-256 pair updates without 64-byte concatenation"),
        Technique(PREALLOC, "Preallocated SSZ tree and branch intermediates"),
        Technique(PARALLEL, "Parallel sync-committee pubkey roots + preallocated branch")
    )

    override fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult {
        require(techniques.any { it.id == techniqueId }) { "ETHEREUM_TECHNIQUE_UNKNOWN" }
        val fixtures = loadFixtures(input.fixtureRoot)
        val oracle = fixtures.map { fixture -> productionOracleCache(fixture) }
        val observed = ArrayList<String>(fixtures.size)
        val hashOps = AtomicLong()
        var accepted = 0L
        var rejected = 0L
        val checksPerTrial = fixtures.size.toLong() * 8L
        val pool = if (techniqueId == PARALLEL) Executors.newFixedThreadPool(4) else null
        val sourceBytes = fixtures.sumOf { it.raw.size.toLong() }

        fun evaluate(index: Int): Outcome {
            val fixture = fixtures[index]
            val candidate = if (techniqueId == BASELINE) productionParseAndCheck(fixture)
                else independentParseAndCheck(fixture, techniqueId, hashOps, pool)
            val expected = oracle[index]
            require(candidate.finalizedRoot == expected.finalizedRoot) { "FINALIZED_ROOT_OUTCOME_MISMATCH:${fixture.period}" }
            require(candidate.committeeRoot == expected.committeeRoot) { "COMMITTEE_ROOT_OUTCOME_MISMATCH:${fixture.period}" }
            require(candidate.attestedExecutionBranchValid && candidate.finalizedExecutionBranchValid &&
                candidate.nextBranchValid && candidate.finalityBranchValid) { "VALID_BRANCH_REJECTED:${fixture.period}" }
            require(candidate.attestedExecutionMutationRejected && candidate.finalizedExecutionMutationRejected &&
                candidate.nextMutationRejected && candidate.finalityMutationRejected) { "MUTATED_BRANCH_ACCEPTED:${fixture.period}" }
            require(candidate.quorum == expected.quorum) { "QUORUM_OUTCOME_MISMATCH:${fixture.period}" }
            require(candidate.signatureValid == expected.signatureValid) { "BLS_OUTCOME_MISMATCH:${fixture.period}" }
            return candidate
        }

        // One unmeasured pass warms JSON parsing and the digest/JIT paths. It checks every result as well.
        fixtures.indices.forEach(::evaluate)
        hashOps.set(0)

        val timing = measure {
            repeat(input.trials) {
                fixtures.forEachIndexed { index, fixture ->
                    val candidate = evaluate(index)
                    accepted += 4
                    rejected += 4
                    observed += listOf(fixture.period, candidate.finalizedRoot, candidate.committeeRoot,
                        candidate.attestedExecutionBranchValid, candidate.finalizedExecutionBranchValid,
                        candidate.attestedExecutionMutationRejected, candidate.finalizedExecutionMutationRejected,
                        candidate.nextBranchValid, candidate.finalityBranchValid, candidate.nextMutationRejected,
                        candidate.finalityMutationRejected, candidate.quorum, candidate.signatureValid).joinToString("|")
                }
            }
        }
        pool?.shutdownNow()

        val proofOperationCount = if (techniqueId == BASELINE) {
            // Known Fulu structure: 2 execution roots, their positive/tampered branches, committee root,
            // finalized beacon-header root, next/finality positive+tampered branches.
            fixtures.sumOf { 1_230L } * input.trials
        } else hashOps.get()
        return TechniqueResult(
            techniqueId = techniqueId,
            verificationChecks = checksPerTrial * input.trials,
            acceptedChecks = accepted,
            rejectedChecks = rejected,
            outcomeDigest = sha256(observed.joinToString("\n").toByteArray()).hex(),
            proofOperations = proofOperationCount,
            logicalRequests = 0,
            physicalAttempts = 0,
            bytesSent = 0,
            bytesReceived = sourceBytes * input.trials,
            cpuTimeNanos = timing.cpuNanos,
            wallTimeNanos = timing.wallNanos,
            peakHeapBytes = timing.peakHeapBytes,
            maxObservedStalenessMillis = 0,
            errors = emptyList()
        )
    }

    override fun compare(input: ExperimentInput): ExperimentReport {
        val results = techniques.map { runTechnique(it.id, input) }
        val baseline = results.first { it.techniqueId == BASELINE }.outcomeDigest
        val exact = results.all { it.outcomeDigest == baseline }
        return ExperimentReport(
            experimentId = id,
            title = title,
            baselineTechniqueId = BASELINE,
            input = input,
            results = results,
            exactOutcomeEquality = exact,
            freshnessWithinLimit = false,
            measurementNotes = listOf(
                "Fixtures are offline mainnet updates only; no bootstrap/finality API bundle exists, so EthereumLiveLightClient.sync was not invoked.",
                "Production parser, production branch verifier, production quorum check, and production BLS verifier are called reflectively when adapter/core classes are on the runtime classpath.",
                "Production hash operation count is derived from the fixed Fulu fixture shape (including execution-root recomputation when mutating branches); no production instrumentation seam exists. Candidate counts are measured from independent SHA-256 calls.",
                "BLS verification is run once per fixture before timed candidate loops and the same oracle outcome is compared; BLS cost is excluded from candidate CPU/wall measurements.",
                "bytesReceived is fixture-file bytes per trial, not network traffic. Freshness, Android runtime cost, and battery usage are not measured.",
                "Peak heap uses a 2 ms JVM Runtime sampler and is an approximate sampled high-water mark; null means sampling was unavailable.",
                "Android API 26/BouncyCastle compatibility has not been exercised; this suite is not approved for phone execution until Android build and device tests pass."
            )
        )
    }

    private fun loadFixtures(root: String): List<Fixture> {
        val base = File(root)
        return (1929..1931).map { period ->
            val name = "mainnet-light-client-period-$period.json"
            val raw = if (root.startsWith("classpath:")) {
                val resourceRoot = root.removePrefix("classpath:").trim('/')
                val resourceName = listOf(resourceRoot, name).filter { it.isNotBlank() }.joinToString("/")
                javaClass.classLoader.getResourceAsStream(resourceName)?.use { it.readBytes() }
                    ?: error("ETHEREUM_FIXTURE_RESOURCE_MISSING:$resourceName")
            } else {
                val vectorDir = when {
                    File(base, "mainnet-light-client-period-1929.json").isFile -> base
                    File(base, "test-vectors/ethereum/mainnet-light-client-period-1929.json").isFile -> File(base, "test-vectors/ethereum")
                    else -> error("ETHEREUM_FIXTURE_DIR_NOT_FOUND:$root")
                }
                val file = File(vectorDir, name)
                require(file.isFile) { "ETHEREUM_FIXTURE_MISSING:$period" }
                file.readBytes()
            }
            val json = JsonParser.parseString(raw.toString(Charsets.UTF_8)).asJsonObject
            Fixture(period, name, raw, json, json.getAsJsonObject("update"),
                json.getAsJsonObject("update").getAsJsonObject("data"))
        }
    }

    /** Existing production path. The adapter's public live sync has no complete bootstrap fixtures here. */
    private fun productionOracle(fixture: Fixture): Outcome {
        val parsed = productionParseAndCheck(fixture, verifySignature = true)
        require(parsed.signatureValid) { "PRODUCTION_BLS_REJECTED:${fixture.period}" }
        return parsed
    }

    private fun productionParseAndCheck(fixture: Fixture, verifySignature: Boolean = false): Outcome {
        val loader = javaClass.classLoader
        val sourceClass = Class.forName("ethereum.BeaconApiSource", true, loader)
        val source = sourceClass.getConstructor(String::class.java, String::class.java)
            .newInstance("https://fixture.invalid", "fixture-operator")
        val configClass = Class.forName("ethereum.EthereumLightClientConfig", true, loader)
        val configCtor = configClass.constructors.first { it.parameterCount == 9 }
        val sources = listOf(source, sourceClass.getConstructor(String::class.java, String::class.java)
            .newInstance("https://fixture-b.invalid", "fixture-operator-b"))
        val genesis = parseHex(fixture.json.get("genesisValidatorsRoot").asString)
        val config = configCtor.newInstance(sources, ByteArray(32), fixture.period.toLong(), genesis,
            32L, 256L, 20L * 1024 * 1024, 128, 8192L)
        val body = "[${fixture.update}]".toByteArray()
        val transportClass = Class.forName("ethereum.BeaconHttpTransport", true, loader)
        val responseClass = Class.forName("ethereum.BeaconHttpResponse", true, loader)
        val response = responseClass.getConstructor(Int::class.javaPrimitiveType, ByteArray::class.java,
            Int::class.javaPrimitiveType).newInstance(200, body, body.size)
        val transport = Proxy.newProxyInstance(loader, arrayOf(transportClass)) { _, method, _ ->
            if (method.name == "get") response else null
        }
        val controlClass = Class.forName("ethereum.BeaconRequestControl", true, loader)
        val control = controlClass.getConstructor(Long::class.javaPrimitiveType).newInstance(60_000L)
        val clientClass = Class.forName("ethereum.BeaconApiClient", true, loader)
        val clientCtor = clientClass.constructors.first { it.parameterCount == 4 }
        val client = clientCtor.newInstance(config, transport, 20L * 1024 * 1024, control)
        val updates = clientClass.getMethod("updates", sourceClass, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(client, source, fixture.period.toLong(), 1) as List<*>
        val update = updates.single()!!
        val attested = getter(update, "attestedHeader")!!
        val finalized = getter(update, "finalizedHeader")!!
        val committee = getter(update, "nextSyncCommittee")!!
        val nextBranch = getter(update, "nextSyncCommitteeBranch") as List<ByteArray>
        val finalityBranch = getter(update, "finalityBranch") as List<ByteArray>
        val finalizedRoot = callBytes(finalized, "hashTreeRoot")
        val committeeRoot = callBytes(committee, "hashTreeRoot")
        val stateRoot = getter(attested, "stateRoot") as ByteArray
        val rule = configClass.getMethod("forkAtSlot", Long::class.javaPrimitiveType)
            .invoke(config, getter(attested, "slot") as Long)
        val nextIndex = rule.javaClass.getMethod("getNextCommitteeGindex").invoke(rule) as Long
        val finalityIndex = rule.javaClass.getMethod("getFinalizedRootGindex").invoke(rule) as Long
        val lightClientKt = Class.forName("ethereum.EthereumLightClientKt", true, loader)
        val branchMethod = lightClientKt.getMethod("sszMerkleBranchMatches", ByteArray::class.java,
            List::class.java, Long::class.javaPrimitiveType, ByteArray::class.java)
        val nextValid = branchMethod.invoke(null, committeeRoot, nextBranch, nextIndex, stateRoot) as Boolean
        val finalityValid = branchMethod.invoke(null, finalizedRoot, finalityBranch, finalityIndex, stateRoot) as Boolean
        val nextChanged = flipFirstBranch(nextBranch)
        val finalityChanged = flipFirstBranch(finalityBranch)
        val nextMutationRejected = !(branchMethod.invoke(null, committeeRoot, nextChanged, nextIndex, stateRoot) as Boolean)
        val finalityMutationRejected = !(branchMethod.invoke(null, finalizedRoot, finalityChanged, finalityIndex, stateRoot) as Boolean)
        val parseHeaderMethod = clientClass.methods.first { it.name.startsWith("parseHeader") &&
            it.parameterTypes.contentEquals(arrayOf(JsonObject::class.java)) }
        val attestedExecutionMutationRejected = mutatedExecutionBranchRejected(parseHeaderMethod, client,
            fixture.data.getAsJsonObject("attested_header"))
        val finalizedExecutionMutationRejected = mutatedExecutionBranchRejected(parseHeaderMethod, client,
            fixture.data.getAsJsonObject("finalized_header"))
        val bits = getter(update, "syncCommitteeBits") as ByteArray
        val quorum = lightClientKt.getMethod("hasSyncCommitteeSupermajority", ByteArray::class.java).invoke(null, bits) as Boolean
        val signatureValid = if (verifySignature) runProductionBls(fixture, attested, finalized, bits,
            getter(update, "aggregateSignature") as ByteArray, getter(update, "signatureSlot") as Long)
            else productionOracleCache(fixture).signatureValid
        return Outcome(finalizedRoot.hex(), committeeRoot.hex(), true, true,
            attestedExecutionMutationRejected, finalizedExecutionMutationRejected, nextValid, finalityValid,
            nextMutationRejected, finalityMutationRejected, quorum, signatureValid)
    }

    private fun mutatedExecutionBranchRejected(parseHeaderMethod: java.lang.reflect.Method, client: Any, header: JsonObject): Boolean {
        val mutated = JsonParser.parseString(header.toString()).asJsonObject
        val branch = mutated.getAsJsonArray("execution_branch")
        val changed = parseHex(branch[0].asString).also { it[0] = (it[0].toInt() xor 1).toByte() }
        branch.set(0, JsonPrimitive("0x" + changed.hex()))
        return try {
            parseHeaderMethod.invoke(client, mutated)
            false
        } catch (_: java.lang.reflect.InvocationTargetException) {
            true
        }
    }

    private fun runProductionBls(f: Fixture, attested: Any, finalized: Any, bits: ByteArray,
        signature: ByteArray, signatureSlot: Long): Boolean {
        val loader = javaClass.classLoader
        val trustMemberClass = Class.forName("core.TrustMember", true, loader)
        val memberCtor = trustMemberClass.getConstructor(String::class.java, String::class.java, Long::class.javaPrimitiveType)
        val members = f.json.getAsJsonArray("trustedCommittee").mapIndexed { index, node ->
            memberCtor.newInstance(index.toString(), node.asString.removePrefix("0x"), 1L)
        }
        val trustClass = Class.forName("core.TrustSnapshot", true, loader)
        val trust = trustClass.constructors.first { it.parameterCount == 4 }
            .newInstance(f.json.get("period").asLong, members, null, f.json.get("genesisValidatorsRoot").asString.removePrefix("0x"))
        val updateClass = Class.forName("ethereum.LightClientUpdate", true, loader)
        val update = updateClass.constructors.first { it.parameterCount == 7 }.newInstance(attested, finalized, bits, signature,
            signatureSlot, parseHex(f.json.get("forkVersion").asString), parseHex(f.json.get("genesisValidatorsRoot").asString))
        val evidence = updateClass.getMethod("toEvidence", trustClass, String::class.java).invoke(update, trust, "offline-vector")
        val verifierClass = Class.forName("ethereum.EthereumSyncCommitteeEvidenceVerifier", true, loader)
        val verifier = verifierClass.getConstructor().newInstance()
        val signatureVerifier = Class.forName("core.JvmEd25519Verifier", true, loader).getConstructor().newInstance()
        verifierClass.methods.first { it.name == "assess" && it.parameterCount == 3 }
            .invoke(verifier, evidence, trust, signatureVerifier)
        return true
    }

    private fun independentParseAndCheck(f: Fixture, technique: String, ops: AtomicLong, pool: java.util.concurrent.ExecutorService?): Outcome {
        val data = f.data
        val update = JsonParser.parseString("{\"version\":${f.update.get("version")},\"data\":$data}").asJsonObject.getAsJsonObject("data")
        val engine = HashEngine(technique, ops)
        val attested = update.getAsJsonObject("attested_header")
        val finalized = update.getAsJsonObject("finalized_header")
        val attestedExecution = executionPayloadRoot(attested, engine)
        val finalizedExecution = executionPayloadRoot(finalized, engine)
        val attestedBodyRoot = parseHex(attested.getAsJsonObject("beacon").get("body_root").asString)
        val finalizedBodyRoot = parseHex(finalized.getAsJsonObject("beacon").get("body_root").asString)
        val attestedExecutionBranch = parseBranch(attested.getAsJsonArray("execution_branch"))
        val finalizedExecutionBranch = parseBranch(finalized.getAsJsonArray("execution_branch"))
        val attestedExecValid = branch(attestedExecution, attestedExecutionBranch, 25L, attestedBodyRoot, engine)
        val finalizedExecValid = branch(finalizedExecution, finalizedExecutionBranch, 25L, finalizedBodyRoot, engine)
        val attestedExecMutationRejected = !branch(attestedExecution, flipFirstBranch(attestedExecutionBranch), 25L, attestedBodyRoot, engine)
        val finalizedExecMutationRejected = !branch(finalizedExecution, flipFirstBranch(finalizedExecutionBranch), 25L, finalizedBodyRoot, engine)
        val finalizedRoot = headerRoot(finalized, engine)
        val committeeJson = update.getAsJsonObject("next_sync_committee")
        val committeeRoot = committeeRoot(committeeJson, engine, if (technique == PARALLEL) pool else null)
        val stateRoot = parseHex(attested.getAsJsonObject("beacon").get("state_root").asString)
        val next = branch(committeeRoot, parseBranch(update.getAsJsonArray("next_sync_committee_branch")), 87L, stateRoot, engine)
        val finality = branch(finalizedRoot, parseBranch(update.getAsJsonArray("finality_branch")), 169L, stateRoot, engine)
        val nextMutated = branch(committeeRoot, flipFirstBranch(parseBranch(update.getAsJsonArray("next_sync_committee_branch"))), 87L, stateRoot, engine)
        val finalityMutated = branch(finalizedRoot, flipFirstBranch(parseBranch(update.getAsJsonArray("finality_branch"))), 169L, stateRoot, engine)
        val bits = parseHex(update.getAsJsonObject("sync_aggregate").get("sync_committee_bits").asString)
        val quorum = countBits(bits) >= 342
        val signatureValid = productionOracleCache(f).signatureValid
        return Outcome(finalizedRoot.hex(), committeeRoot.hex(), attestedExecValid, finalizedExecValid,
            attestedExecMutationRejected, finalizedExecMutationRejected, next, finality, !nextMutated, !finalityMutated, quorum, signatureValid)
    }

    private val oracleCache = HashMap<Int, Outcome>()
    private fun productionOracleCache(f: Fixture): Outcome = synchronized(oracleCache) {
        oracleCache.getOrPut(f.period) { productionOracle(f) }
    }

    private fun headerRoot(header: JsonObject, engine: HashEngine): ByteArray {
        val beacon = header.getAsJsonObject("beacon")
        val fields = listOf(uint64(beacon.get("slot").asLong), uint64(beacon.get("proposer_index").asLong),
            parseHex(beacon.get("parent_root").asString), parseHex(beacon.get("state_root").asString),
            parseHex(beacon.get("body_root").asString))
        return engine.merkleize(fields)
    }

    private fun executionPayloadRoot(header: JsonObject, engine: HashEngine): ByteArray {
        val execution = header.getAsJsonObject("execution")
        val feeRecipient = parseHex(execution.get("fee_recipient").asString) + ByteArray(12)
        val logsBloom = parseHex(execution.get("logs_bloom").asString)
        require(logsBloom.size == 256)
        val bloomRoot = engine.merkleize(logsBloom.asList().chunked(32).map { it.toByteArray() })
        val extra = parseHex(execution.get("extra_data").asString)
        require(extra.size <= 32)
        val extraChunk = extra + ByteArray(32 - extra.size)
        val extraRoot = engine.pair(extraChunk, uint64(extra.size.toLong()))
        val baseFee = uint256(execution.get("base_fee_per_gas").asString)
        return engine.merkleize(listOf(
            parseHex(execution.get("parent_hash").asString), feeRecipient,
            parseHex(execution.get("state_root").asString), parseHex(execution.get("receipts_root").asString), bloomRoot,
            parseHex(execution.get("prev_randao").asString), uint64(execution.get("block_number").asLong),
            uint64(execution.get("gas_limit").asLong), uint64(execution.get("gas_used").asLong),
            uint64(execution.get("timestamp").asLong), extraRoot, baseFee, parseHex(execution.get("block_hash").asString),
            parseHex(execution.get("transactions_root").asString), parseHex(execution.get("withdrawals_root").asString),
            uint64(execution.get("blob_gas_used").asLong), uint64(execution.get("excess_blob_gas").asLong)
        ))
    }

    private fun uint256(decimal: String): ByteArray {
        val bigEndian = java.math.BigInteger(decimal).toByteArray().let {
            if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1, 33) else it
        }
        require(bigEndian.size <= 32)
        return ByteArray(32).also { out -> bigEndian.reversedArray().copyInto(out) }
    }

    private fun committeeRoot(json: JsonObject, engine: HashEngine, pool: java.util.concurrent.ExecutorService?): ByteArray {
        val keys = json.getAsJsonArray("pubkeys")
        require(keys.size() == 512) { "SYNC_COMMITTEE_SIZE_INVALID" }
        val leaves = ArrayList<ByteArray>(512)
        if (pool == null) {
            keys.forEach { leaves += bytes48Root(parseHex(it.asString), engine) }
        } else {
            val tasks = (0 until 4).map { part -> Callable {
                val start = part * 128
                (start until start + 128).map { index -> index to bytes48Root(parseHex(keys[index].asString), HashEngine(PAIR, engine.counter)) }
            } }
            pool.invokeAll(tasks).forEach { future -> future.get().forEach { (index, root) ->
                while (leaves.size <= index) leaves += ByteArray(32)
                leaves[index] = root
            } }
        }
        val keysRoot = engine.merkleize(leaves)
        val aggregateRoot = bytes48Root(parseHex(json.get("aggregate_pubkey").asString), engine)
        return engine.pair(keysRoot, aggregateRoot)
    }

    private fun bytes48Root(value: ByteArray, engine: HashEngine): ByteArray {
        require(value.size == 48)
        val right = ByteArray(32)
        System.arraycopy(value, 32, right, 0, 16)
        return engine.pair(value.copyOfRange(0, 32), right)
    }

    private fun branch(leaf: ByteArray, siblings: List<ByteArray>, gindex: Long, expected: ByteArray, engine: HashEngine): Boolean {
        val depth = 63 - java.lang.Long.numberOfLeadingZeros(gindex)
        if (leaf.size != 32 || expected.size != 32 || siblings.size != depth || siblings.any { it.size != 32 }) return false
        var value = leaf.clone()
        var index = gindex
        val output = ByteArray(32)
        for (sibling in siblings) {
            if ((index and 1L) == 0L) engine.pairInto(value, sibling, output) else engine.pairInto(sibling, value, output)
            if (engine.preallocated) {
                val previous = value
                value = output.clone()
                System.arraycopy(previous, 0, output, 0, previous.size)
            } else value = output.clone()
            index = index ushr 1
        }
        return index == 1L && MessageDigest.isEqual(value, expected)
    }

    private fun parseBranch(array: JsonArray): List<ByteArray> = array.map { parseHex(it.asString) }
    private fun flipFirstBranch(branch: List<ByteArray>): List<ByteArray> = branch.mapIndexed { i, b ->
        if (i != 0) b else b.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
    }

    private fun countBits(bytes: ByteArray): Int = bytes.sumOf { Integer.bitCount(it.toInt() and 0xff) }
    private fun parseHex(text: String): ByteArray {
        val value = text.removePrefix("0x")
        require(value.length % 2 == 0 && value.all { it.digitToIntOrNull(16) != null }) { "HEX_INVALID" }
        return ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
    private fun uint64(value: Long): ByteArray = ByteArray(32).also {
        ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(value)
    }

    private fun getter(value: Any, property: String): Any? = value.javaClass.getMethod("get" + property.replaceFirstChar { it.uppercase() }).invoke(value)
    private fun callBytes(value: Any, method: String): ByteArray = value.javaClass.getMethod(method).invoke(value) as ByteArray

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private data class Fixture(val period: Int, val name: String, val raw: ByteArray, val json: JsonObject,
        val update: JsonObject, val data: JsonObject) {
        val nextBranch: List<JsonElement> get() = data.getAsJsonArray("next_sync_committee_branch").toList()
        val finalityBranch: List<JsonElement> get() = data.getAsJsonArray("finality_branch").toList()
    }
    private data class Outcome(val finalizedRoot: String, val committeeRoot: String,
        val attestedExecutionBranchValid: Boolean, val finalizedExecutionBranchValid: Boolean,
        val attestedExecutionMutationRejected: Boolean, val finalizedExecutionMutationRejected: Boolean,
        val nextBranchValid: Boolean, val finalityBranchValid: Boolean,
        val nextMutationRejected: Boolean, val finalityMutationRejected: Boolean,
        val quorum: Boolean, val signatureValid: Boolean)
    private data class Timing(val wallNanos: Long, val cpuNanos: Long?, val peakHeapBytes: Long?)

    private class HashEngine(private val technique: String, val counter: AtomicLong) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val pairBuffer = ByteArray(64)
        private val output = ByteArray(32)
        val preallocated: Boolean get() = technique == PREALLOC || technique == PARALLEL

        fun pair(left: ByteArray, right: ByteArray): ByteArray {
            digest.reset()
            digest.update(left)
            digest.update(right)
            counter.incrementAndGet()
            return digest.digest()
        }

        fun pairInto(left: ByteArray, right: ByteArray, destination: ByteArray) {
            if (preallocated) {
                System.arraycopy(left, 0, pairBuffer, 0, 32)
                System.arraycopy(right, 0, pairBuffer, 32, 32)
                digest.reset()
                digest.update(pairBuffer)
                digest.digest(destination, 0, 32)
            } else {
                digest.reset()
                digest.update(left)
                digest.update(right)
                val computed = digest.digest()
                System.arraycopy(computed, 0, destination, 0, 32)
            }
            counter.incrementAndGet()
        }

        fun merkleize(chunks: List<ByteArray>): ByteArray {
            require(chunks.isNotEmpty() && chunks.all { it.size == 32 })
            val width = Integer.highestOneBit(chunks.size - 1).let { if (it == 0) 1 else it shl 1 }
            val layer = if (preallocated) Array(width) { ByteArray(32) }.also { out -> chunks.forEachIndexed { i, b -> System.arraycopy(b, 0, out[i], 0, 32) } }
                else chunks.map { it.clone() }.toMutableList().let { list -> while (list.size < width) list += ByteArray(32); list.toTypedArray() }
            var size = width
            while (size > 1) {
                for (i in 0 until size step 2) pairInto(layer[i], layer[i + 1], layer[i / 2])
                size /= 2
            }
            return layer[0].clone()
        }
    }

    private fun measure(block: () -> Unit): Timing {
        val runtime = Runtime.getRuntime()
        val peak = AtomicLong(runtime.totalMemory() - runtime.freeMemory())
        val keepSampling = VolatileFlag(true)
        val sampler = Thread {
            try {
                while (keepSampling.value) {
                    val used = runtime.totalMemory() - runtime.freeMemory()
                    peak.accumulateAndGet(used) { a, b -> Math.max(a, b) }
                    Thread.sleep(2)
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }.apply { isDaemon = true; name = "worker2-ethereum-heap-sampler"; start() }
        val cpuBefore = currentThreadCpuNanos()
        val start = System.nanoTime()
        var wall = 0L
        var cpuAfter: Long? = null
        try { block() } finally {
            wall = System.nanoTime() - start
            cpuAfter = currentThreadCpuNanos()
            keepSampling.value = false
            sampler.interrupt()
            sampler.join(100)
        }
        return Timing(wall, if (cpuBefore != null && cpuAfter != null) cpuAfter - cpuBefore else null, peak.get())
    }

    private class VolatileFlag(@Volatile var value: Boolean)
    private fun currentThreadCpuNanos(): Long? = runCatching {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val mxBean = Class.forName("java.lang.management.ThreadMXBean")
        val supported = mxBean.getMethod("isCurrentThreadCpuTimeSupported").invoke(bean) as Boolean
        if (!supported) null else mxBean.getMethod("getCurrentThreadCpuTime").invoke(bean) as Long
    }.getOrNull()

    companion object {
        const val BASELINE = "production-baseline"
        const val PAIR = "sha-pair-no-concat"
        const val PREALLOC = "preallocated-tree-branch"
        const val PARALLEL = "parallel-committee-roots"
    }
}

/** Single offline CLI invocation: writes raw JSON and CSV under this module's results/ directory. */
fun main(args: Array<String>) {
    val fixtureRoot = args.getOrNull(0) ?: error("usage: Worker2EthereumExperimentKt <baseline-root> [trials]")
    val trials = args.getOrNull(1)?.toInt() ?: 3
    val input = ExperimentInput(fixtureRoot = fixtureRoot, trials = trials)
    val report = Worker2EthereumExperiment().compare(input)
    val output = File("results").apply { mkdirs() }
    File(output, "ethereum-proof-experiment.json").writeText(GsonBuilder().setPrettyPrinting().create().toJson(report))
    val csv = buildString {
        appendLine("technique_id,checks,accepted,rejected,sha_operations,fixture_bytes,cpu_time_ns,wall_time_ns,peak_heap_bytes,outcome_digest")
        report.results.forEach { r -> appendLine(listOf(r.techniqueId, r.verificationChecks, r.acceptedChecks, r.rejectedChecks,
            r.proofOperations, r.bytesReceived, r.cpuTimeNanos ?: "", r.wallTimeNanos, r.peakHeapBytes ?: "", r.outcomeDigest).joinToString(",")) }
    }
    File(output, "ethereum-proof-experiment.csv").writeText(csv)
    check(report.exactOutcomeEquality) { "ETHEREUM_EXPERIMENT_OUTCOMES_DIFFER" }
    println("ethereum experiment complete: exactOutcomeEquality=${report.exactOutcomeEquality} results=${output.absolutePath}")
}
