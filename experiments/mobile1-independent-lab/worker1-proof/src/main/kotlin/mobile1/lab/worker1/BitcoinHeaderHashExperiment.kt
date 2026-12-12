package mobile1.lab.worker1

import bitcoin.BitcoinHeader
import bitcoin.BitcoinPowResult
import bitcoin.BitcoinPowVerifier
import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Offline, same-proof benchmark for alternative Bitcoin header hashing implementations.
 * The existing BitcoinPowVerifier is the baseline and remains unmodified.
 */
class BitcoinHeaderHashExperiment : MobileExperiment {
    override val id = "worker1-bitcoin-header-hash"
    override val title = "Bitcoin 메인넷 헤더 해시 경로 비교"
    override val techniques = listOf(
        Technique("existing-verifier", "기존 BitcoinPowVerifier", baseline = true),
        Technique("reuse-parsed-hash", "파싱된 해시 재사용"),
        Technique("reuse-digest-buffer", "MessageDigest·버퍼 재사용"),
        Technique("bounded-parallel-hash", "제한 병렬 헤더 해시")
    )

    private data class Fixture(val headers: List<ByteArray>, val checkpointHeight: Long, val checkpointHash: String,
        val retargetStartHeaders: Map<Long, ByteArray>, val inputBytes: Long)
    private data class Parsed(val raw: ByteArray, val previousHash: String, val timestamp: Long, val bits: Long,
        val hashHex: String)
    private data class ProofOutcome(val accepted: Boolean, val digest: String, val operations: Long, val error: String? = null)

    override fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult {
        require(techniques.any { it.id == techniqueId }) { "WORKER1_TECHNIQUE_UNKNOWN" }
        require(input.failureMode in setOf("none", "tamper")) { "WORKER1_FAILURE_MODE_NOT_RELEVANT" }
        val fixture = loadFixture(input)
        val alteredCheckpoint = input.failureMode == "tamper"
        val expectedAccepted = !alteredCheckpoint
        // One unmeasured full-size pass per technique reduces first-use/JIT bias.
        // The warmup uses the identical fixture and expected decision, but is excluded
        // from reported operation counts and resource measurements.
        execute(techniqueId, fixture, alteredCheckpoint)
        val wallStart = System.nanoTime()
        val cpuStart = CpuClock.read()
        val heapSampler = HeapSampler()
        heapSampler.start()
        val digests = ArrayList<String>(input.trials)
        var accepted = 0L
        var rejected = 0L
        var operations = 0L
        repeat(input.trials) {
            val outcome = execute(techniqueId, fixture, alteredCheckpoint)
            if (outcome.accepted) accepted++ else rejected++
            operations = Math.addExact(operations, outcome.operations)
            digests += outcome.digest
        }
        heapSampler.stop()
        val cpuEnd = CpuClock.read()
        val wall = System.nanoTime() - wallStart
        // The clock below observes only the caller thread. Parallel worker CPU time is unknown.
        val cpu = if (techniqueId != "bounded-parallel-hash" && cpuStart != null && cpuEnd != null && cpuEnd >= cpuStart) cpuEnd - cpuStart else null
        val outcomeDigest = sha256(digests.joinToString("\n").toByteArray(Charsets.UTF_8))
        val errors = buildList {
            if (expectedAccepted && accepted != input.trials.toLong()) add("VALID_FIXTURE_NOT_ACCEPTED")
            if (!expectedAccepted && rejected != input.trials.toLong()) add("TAMPERED_CHECKPOINT_ACCEPTED")
        }
        return TechniqueResult(
            techniqueId = techniqueId,
            verificationChecks = input.trials.toLong(),
            acceptedChecks = accepted,
            rejectedChecks = rejected,
            outcomeDigest = outcomeDigest,
            proofOperations = operations,
            logicalRequests = 0,
            physicalAttempts = 0,
            bytesSent = 0,
            bytesReceived = 0,
            cpuTimeNanos = cpu,
            wallTimeNanos = wall,
            peakHeapBytes = heapSampler.peakUsedBytes(),
            maxObservedStalenessMillis = 0,
            errors = errors
        )
    }

    override fun compare(input: ExperimentInput): ExperimentReport {
        val baselineId = "existing-verifier"
        val rows = techniques.map { runTechnique(it.id, input) }
        val exact = rows.all { it.outcomeDigest == rows.first().outcomeDigest &&
            it.acceptedChecks == rows.first().acceptedChecks && it.rejectedChecks == rows.first().rejectedChecks }
        return ExperimentReport(
            experimentId = id,
            title = title,
            baselineTechniqueId = baselineId,
            input = input,
            results = rows,
            exactOutcomeEquality = exact,
            freshnessWithinLimit = true,
            measurementNotes = listOf(
                "Input is the preserved 2,023-header Bitcoin mainnet fixture (heights 836640–838662), loaded from fixtureRoot/test-vectors/bitcoin/mainnet-headers-836640-838662.hex.",
                "All variants use the same raw headers, checkpoint height/hash, retarget context, and trial count. A `tamper` scenario changes only the checkpoint hash and must be rejected by all variants.",
                "proofOperations counts SHA-256d evaluations in the proof path. The existing verifier repeats PoW hashing after parsing; candidates reuse each already computed hash, a reusable digest/buffer, or bounded parallel hash tasks.",
                "This is an offline algorithm experiment: network requests/attempts/sent bytes/received network bytes are zero. Fixture input bytes are reported in the raw CSV separately.",
        "cpuTimeNanos is reported only when the platform exposes per-thread CPU time; it is null for bounded parallel hashing because the caller-thread clock excludes worker threads. peakHeapBytes is a 1ms sampled JVM heap high-water estimate, not app-attributable battery or exact allocation measurement.",
                "A lower hash count or JVM time alone does not establish lower phone battery consumption. Android API26 device measurement is still required before adopting a technique."
            )
        )
    }

    /** Runner helper for the CLI and test app: number of local fixture bytes. */
    fun fixtureBytes(input: ExperimentInput): Long = loadFixture(input).inputBytes

    private fun existing(f: Fixture, tamper: Boolean): ProofOutcome = try {
        val cp = if (tamper) "ff".repeat(32) else f.checkpointHash
        val result = BitcoinPowVerifier.verify(f.headers, f.checkpointHeight, cp, f.retargetStartHeaders)
        ProofOutcome(true, outcomeDigest(result, f.headers.size), 2L * f.headers.size + 2L)
    } catch (t: Throwable) {
        ProofOutcome(false, "REJECTED:${t.message ?: t.javaClass.simpleName}", 2L * f.headers.size + 2L)
    }

    private fun execute(techniqueId: String, fixture: Fixture, tamper: Boolean): ProofOutcome = when (techniqueId) {
        "existing-verifier" -> existing(fixture, tamper)
        "reuse-parsed-hash" -> cachedParsedHash(fixture, tamper)
        "reuse-digest-buffer" -> sequentialDigestReuse(fixture, tamper)
        "bounded-parallel-hash" -> parallelHash(fixture, tamper)
        else -> error("WORKER1_TECHNIQUE_UNKNOWN")
    }

    /** Same full PoW/difficulty checks; parse once and compare PoW to BitcoinHeader.hash instead of hashing raw again. */
    private fun cachedParsedHash(f: Fixture, tamper: Boolean): ProofOutcome = try {
        val parsed = f.headers.map(BitcoinHeader::fromBytes)
        val cp = if (tamper) "ff".repeat(32) else f.checkpointHash
        if (!parsed.first().hash.equals(cp, true)) error("CHECKPOINT_HEADER_HASH_MISMATCH")
        checkPowFromHash(parsed.first())
        var total = parsed.first().work
        var previous = parsed.first()
        for (i in 1 until parsed.size) {
            val height = Math.addExact(f.checkpointHeight, i.toLong())
            val current = parsed[i]
            require(current.previousHash.equals(previous.hash, true)) { "PREVIOUS_HASH_MISMATCH:$height" }
            val expected = expectedBitsFromParsed(height, previous, parsed, f)
            require(current.bits == expected) { "DIFFICULTY_BITS_MISMATCH:$height" }
            checkPowFromHash(current)
            total = total.add(current.work)
            previous = current
        }
        val result = BitcoinPowResult(total, previous)
        ProofOutcome(true, outcomeDigest(result, parsed.size), parsed.size.toLong())
    } catch (t: Throwable) {
        ProofOutcome(false, "REJECTED:${t.message ?: t.javaClass.simpleName}", f.headers.size.toLong())
    }

    /** Same checks as cachedParsedHash, but hashing/parser share a digest and output buffers per thread. */
    private fun sequentialDigestReuse(f: Fixture, tamper: Boolean): ProofOutcome = try {
        val parsed = f.headers.map { parseWithReusableDigest(it) }
        val cp = if (tamper) "ff".repeat(32) else f.checkpointHash
        require(parsed.first().hashHex.equals(cp, true)) { "CHECKPOINT_HEADER_HASH_MISMATCH" }
        checkPowFromHash(parsed.first())
        var total = work(parsed.first().bits)
        var previous = parsed.first()
        for (i in 1 until parsed.size) {
            val height = Math.addExact(f.checkpointHeight, i.toLong())
            val current = parsed[i]
            require(current.previousHash.equals(previous.hashHex, true)) { "PREVIOUS_HASH_MISMATCH:$height" }
            val expected = expectedBitsFromParsed(height, previous, parsed, f)
            require(current.bits == expected) { "DIFFICULTY_BITS_MISMATCH:$height" }
            checkPowFromHash(current)
            total = total.add(work(current.bits))
            previous = current
        }
        ProofOutcome(true, outcomeDigest(total, previous.hashHex, parsed.size), parsed.size.toLong())
    } catch (t: Throwable) {
        ProofOutcome(false, "REJECTED:${t.message ?: t.javaClass.simpleName}", f.headers.size.toLong())
    }

    /** Hash headers on at most four workers; difficulty and chain links remain strictly sequential and ordered. */
    private fun parallelHash(f: Fixture, tamper: Boolean): ProofOutcome {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val pool = Executors.newFixedThreadPool(threads)
        return try {
            val chunkSize = 64
            val futures = f.headers.chunked(chunkSize).map { chunk ->
                pool.submit(Callable { chunk.map { parseWithReusableDigest(it) } })
            }
            val parsed = futures.flatMap { it.get() }
            val cp = if (tamper) "ff".repeat(32) else f.checkpointHash
            require(parsed.first().hashHex.equals(cp, true)) { "CHECKPOINT_HEADER_HASH_MISMATCH" }
            checkPowFromHash(parsed.first())
            var total = work(parsed.first().bits)
            var previous = parsed.first()
            for (i in 1 until parsed.size) {
                val height = Math.addExact(f.checkpointHeight, i.toLong())
                val current = parsed[i]
                require(current.previousHash.equals(previous.hashHex, true)) { "PREVIOUS_HASH_MISMATCH:$height" }
                val expected = expectedBitsFromParsed(height, previous, parsed, f)
                require(current.bits == expected) { "DIFFICULTY_BITS_MISMATCH:$height" }
                checkPowFromHash(current)
                total = total.add(work(current.bits))
                previous = current
            }
            ProofOutcome(true, outcomeDigest(total, previous.hashHex, parsed.size), parsed.size.toLong())
        } catch (t: Throwable) {
            ProofOutcome(false, "REJECTED:${t.message ?: t.javaClass.simpleName}", f.headers.size.toLong())
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    private fun loadFixture(input: ExperimentInput): Fixture {
        val root = File(input.fixtureRoot)
        val headerFile = File(root, "test-vectors/bitcoin/mainnet-headers-836640-838662.hex")
        val indexFile = File(root, "test-vectors/bitcoin/index.json")
        require(headerFile.isFile && indexFile.isFile) { "WORKER1_FIXTURE_NOT_FOUND:${headerFile.absolutePath}" }
        val text = indexFile.readText(Charsets.UTF_8)
        val height = Regex("\"checkpointHeight\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toLong()
            ?: error("WORKER1_CHECKPOINT_HEIGHT_MISSING")
        val hash = Regex("\"checkpointHash\"\\s*:\\s*\"([0-9a-fA-F]{64})\"").find(text)?.groupValues?.get(1)
            ?: error("WORKER1_CHECKPOINT_HASH_MISSING")
        val headers = headerFile.readLines().filter { it.isNotBlank() }.map(BitcoinHeader::hexToBytes)
        // The canonical benchmark fixture contains 2,023 headers. Allow smaller derived
        // fixtures so tests can model a missing header and resumed checkpoint without
        // altering the preserved vector.
        require(headers.isNotEmpty() && headers.all { it.size == BitcoinHeader.HEADER_BYTES }) { "WORKER1_HEADER_FIXTURE_INVALID" }
        val byHeight = height to headers.first()
        return Fixture(headers, height, hash, mapOf(byHeight), headers.sumOf { it.size.toLong() })
    }

    private fun expectedBitsFromParsed(height: Long, previous: BitcoinHeader, parsed: List<BitcoinHeader>, f: Fixture): Long {
        if (height % BitcoinPowVerifier.RETARGET_INTERVAL != 0L) return previous.bits
        val startHeight = height - BitcoinPowVerifier.RETARGET_INTERVAL
        val startBytes = f.retargetStartHeaders[startHeight] ?: error("RETARGET_CONTEXT_MISSING:$startHeight")
        val first = parsed.firstOrNull { it.raw.contentEquals(startBytes) } ?: BitcoinHeader.fromBytes(startBytes)
        val actualSpan = (previous.timestamp - first.timestamp).coerceIn(
            BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS / 4,
            BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS * 4
        )
        val adjusted = previous.target.multiply(BigInteger.valueOf(actualSpan))
            .divide(BigInteger.valueOf(BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS))
            .coerceAtMost(BitcoinHeader.POW_LIMIT)
        return BitcoinHeader.encodeCompactTarget(adjusted)
    }

    private fun expectedBitsFromParsed(height: Long, previous: Parsed, parsed: List<Parsed>, f: Fixture): Long {
        if (height % BitcoinPowVerifier.RETARGET_INTERVAL != 0L) return previous.bits
        val startHeight = height - BitcoinPowVerifier.RETARGET_INTERVAL
        val startBytes = f.retargetStartHeaders[startHeight] ?: error("RETARGET_CONTEXT_MISSING:$startHeight")
        val first = parsed.firstOrNull { it.raw.contentEquals(startBytes) } ?: parseWithReusableDigest(startBytes)
        val actualSpan = (previous.timestamp - first.timestamp).coerceIn(
            BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS / 4,
            BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS * 4
        )
        val target = BitcoinHeader.decodeCompactTarget(previous.bits)
        val adjusted = target.multiply(BigInteger.valueOf(actualSpan))
            .divide(BigInteger.valueOf(BitcoinPowVerifier.TARGET_TIMESPAN_SECONDS))
            .coerceAtMost(BitcoinHeader.POW_LIMIT)
        return BitcoinHeader.encodeCompactTarget(adjusted)
    }

    private fun checkPowFromHash(header: BitcoinHeader) {
        val numericHash = BigInteger(1, BitcoinHeader.hexToBytes(header.hash))
        require(numericHash <= header.target) { "PROOF_OF_WORK_INVALID:${header.hash}" }
    }

    private fun checkPowFromHash(header: Parsed) {
        val numericHash = BigInteger(1, BitcoinHeader.hexToBytes(header.hashHex))
        require(numericHash <= BitcoinHeader.decodeCompactTarget(header.bits)) { "PROOF_OF_WORK_INVALID:${header.hashHex}" }
    }

    private fun parseWithReusableDigest(raw: ByteArray): Parsed {
        require(raw.size == BitcoinHeader.HEADER_BYTES) { "HEADER_SIZE_INVALID" }
        val digestA = digestLocal.get().first
        val digestB = digestLocal.get().second
        val first = digestLocal.get().firstBytes
        val second = digestLocal.get().secondBytes
        digestA.update(raw)
        val len1 = digestA.digest(first, 0, first.size)
        require(len1 == 32) { "SHA256_OUTPUT_INVALID" }
        digestB.update(first, 0, len1)
        val len2 = digestB.digest(second, 0, second.size)
        require(len2 == 32) { "SHA256D_OUTPUT_INVALID" }
        val storedHash = second.copyOf()
        val hashHex = storedHash.reversedArray().toHex()
        val previousHash = raw.copyOfRange(4, 36).reversedArray().toHex()
        return Parsed(raw.copyOf(), previousHash, uint32LE(raw, 68), uint32LE(raw, 72), hashHex)
    }

    private class DigestSet {
        val first = MessageDigest.getInstance("SHA-256")
        val second = MessageDigest.getInstance("SHA-256")
        val firstBytes = ByteArray(32)
        val secondBytes = ByteArray(32)
    }
    private val digestLocal = object : ThreadLocal<DigestSet>() { override fun initialValue() = DigestSet() }

    private fun uint32LE(bytes: ByteArray, i: Int): Long =
        (bytes[i].toLong() and 0xff) or ((bytes[i + 1].toLong() and 0xff) shl 8) or
            ((bytes[i + 2].toLong() and 0xff) shl 16) or ((bytes[i + 3].toLong() and 0xff) shl 24)

    private fun work(bits: Long): BigInteger = BigInteger.ONE.shiftLeft(256)
        .divide(BitcoinHeader.decodeCompactTarget(bits).add(BigInteger.ONE))

    private fun outcomeDigest(result: BitcoinPowResult, headerCount: Int): String =
        outcomeDigest(result.chainWork, result.finalHeader.hash, headerCount)

    private fun outcomeDigest(chainWork: BigInteger, finalHash: String, headerCount: Int): String =
        sha256((chainWork.toString() + ":" + finalHash + ":" + headerCount).toByteArray(Charsets.UTF_8))

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private object CpuClock {
        fun read(): Long? = try {
            val androidDebug = Class.forName("android.os.Debug")
            (androidDebug.getMethod("threadCpuTimeNanos").invoke(null) as Number).toLong()
        } catch (_: Throwable) {
            try {
                val factory = Class.forName("java.lang.management.ManagementFactory")
                val bean = factory.getMethod("getThreadMXBean").invoke(null)
                // Invoke through the public interface: the runtime bean implementation
                // is often non-public and reflective access to its class is denied.
                val api = Class.forName("java.lang.management.ThreadMXBean")
                val supported = api.getMethod("isThreadCpuTimeSupported").invoke(bean) as Boolean
                if (!supported) null else {
                    val enabled = api.getMethod("isThreadCpuTimeEnabled").invoke(bean) as Boolean
                    if (!enabled) api.getMethod("setThreadCpuTimeEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
                    (api.getMethod("getCurrentThreadCpuTime").invoke(bean) as Number).toLong().takeIf { it >= 0 }
                }
            } catch (_: Throwable) { null }
        }
    }

    private class HeapSampler {
        private val running = AtomicBoolean(false)
        private val peak = AtomicLong(0)
        @Volatile private var baselineUsed = 0L
        private var sampler: Thread? = null
        fun start() {
            val runtime = Runtime.getRuntime()
            baselineUsed = runtime.totalMemory() - runtime.freeMemory()
            running.set(true)
            sampler = Thread {
                while (running.get()) {
                    val used = runtime.totalMemory() - runtime.freeMemory()
                    peak.accumulateAndGet((used - baselineUsed).coerceAtLeast(0L), ::maxOf)
                    try { Thread.sleep(1) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                }
            }.apply { isDaemon = true; name = "worker1-heap-sampler"; start() }
        }
        fun stop() { running.set(false); sampler?.join(100) }
        /** Approximate peak increase over the JVM used-heap sample at benchmark start. */
        fun peakUsedBytes(): Long? = peak.get().takeIf { it > 0 }
    }
}
