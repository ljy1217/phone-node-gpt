package mobile1.worker3

import com.google.gson.JsonParser
import mobile1.lab.ExperimentInput
import mobile1.lab.ExperimentReport
import mobile1.lab.MobileExperiment
import mobile1.lab.Technique
import mobile1.lab.TechniqueResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Network transport model, not a live Beacon API client. All wire bytes and
 * latency are deterministic simulations around preserved mainnet response fixtures.
 */
class EthereumTransportExperiment : MobileExperiment {
    override val id = "worker3-transport"
    override val title = "Ethereum light-client evidence transport cost (simulated)"

    override val techniques = listOf(
        Technique("plain-sequential", "Plain JSON, sequential two-source baseline", baseline = true),
        Technique("gzip-sequential", "Gzip response, sequential two-source"),
        Technique("plain-parallel", "Plain JSON, bounded two-source parallel"),
        Technique("staged-sequential", "Plain JSON, validate source A before requesting source B")
    )

    internal data class Mode(val gzip: Boolean, val parallel: Boolean, val staged: Boolean = false)
    private data class Fetch(val source: String, val encoded: ByteArray, val decoded: ByteArray,
                             val logicalRequests: Int, val attempts: Int, val receivedBytes: Long)
    internal data class Check(val accepted: Boolean, val digest: String, val stalenessMs: Long,
                              val logicalRequests: Int, val attempts: Int,
                              val sent: Long, val received: Long, val reason: String?)

    override fun runTechnique(techniqueId: String, input: ExperimentInput): TechniqueResult {
        require(techniques.any { it.id == techniqueId }) { "TECHNIQUE_UNKNOWN:$techniqueId" }
        val mode = when (techniqueId) {
            "plain-sequential" -> Mode(false, false)
            "gzip-sequential" -> Mode(true, false)
            "plain-parallel" -> Mode(false, true)
            "staged-sequential" -> Mode(false, false, staged = true)
            else -> error("TECHNIQUE_UNKNOWN:$techniqueId")
        }
        val fixtures = loadFixtures(input.fixtureRoot)
        val rt = Runtime.getRuntime()
        val heapBefore = rt.totalMemory() - rt.freeMemory()
        val wallStart = System.nanoTime()
        val cpuStart = currentThreadCpuNanos()
        val checks = ArrayList<Check>(input.trials * fixtures.size)
        repeat(input.trials) { trial ->
            fixtures.forEachIndexed { index, original ->
                checks += verifyOne(original, trial, index, input, mode)
            }
        }
        val cpuEnd = currentThreadCpuNanos()
        val wall = System.nanoTime() - wallStart
        val heapAfter = rt.totalMemory() - rt.freeMemory()
        val accepted = checks.count { it.accepted }.toLong()
        val rejected = checks.size.toLong() - accepted
        val digestMaterial = checks.joinToString("|") { "${it.accepted}:${it.digest}:${it.reason ?: "OK"}" }
        val errorList = buildList {
            add("network_model=SIMULATED; bytes_sent/received are mock wire bytes")
            add("retry_count=${checks.sumOf { (it.attempts - 1).coerceAtLeast(0) }}")
            add("proof_outcome_basis=canonical fixture response SHA-256 equality; production BLS proof not rerun here")
            checks.mapNotNull { it.reason }.distinct().forEach { add("rejection=$it") }
        }
        return TechniqueResult(
            techniqueId = techniqueId,
            verificationChecks = checks.size.toLong(),
            acceptedChecks = accepted,
            rejectedChecks = rejected,
            outcomeDigest = sha256(digestMaterial.toByteArray()),
            proofOperations = 0,
            logicalRequests = checks.sumOf { it.logicalRequests.toLong() },
            physicalAttempts = checks.sumOf { it.attempts.toLong() },
            bytesSent = checks.sumOf { it.sent },
            bytesReceived = checks.sumOf { it.received },
            cpuTimeNanos = if (cpuStart != null && cpuEnd != null) (cpuEnd - cpuStart).coerceAtLeast(0) else null,
            wallTimeNanos = wall.coerceAtLeast(0),
            peakHeapBytes = maxOf(heapBefore, heapAfter),
            maxObservedStalenessMillis = checks.maxOfOrNull { it.stalenessMs } ?: 0L,
            errors = errorList
        )
    }

    override fun compare(input: ExperimentInput): ExperimentReport {
        val results = techniques.map { runTechnique(it.id, input) }
        val base = results.first { it.techniqueId == "plain-sequential" }
        val same = results.all {
            it.acceptedChecks == base.acceptedChecks && it.rejectedChecks == base.rejectedChecks &&
                it.outcomeDigest == base.outcomeDigest
        }
        val fresh = results.all { it.maxObservedStalenessMillis <= input.maxFreshnessMillis }
        return ExperimentReport(
            experimentId = id,
            title = title,
            baselineTechniqueId = "plain-sequential",
            input = input,
            results = results,
            exactOutcomeEquality = same,
            freshnessWithinLimit = fresh,
            measurementNotes = listOf(
                "All response bodies are the same three stored Ethereum mainnet light-client update fixtures; no live API request was made.",
                "Two distinct mock operators are required for every accepted check. Source mismatch, tamper, timeout, 429, and 503 fail closed.",
                "Mock source latency is networkDelayMillis plus deterministic 0-2ms jitter derived from seed, trial, fixture, and source index.",
                "Wire-byte counts include mock HTTP request and encoded response bodies; they are simulated estimates, not observed network traffic.",
                "Wall/CPU/heap measurements are host JVM measurements; CPU is null if the runtime does not expose thread CPU time.",
                "This suite checks exact canonical fixture bytes and response equality; BLS proof validation remains covered by the preserved adapter tests, not rerun by this transport module.",
                "retry_count is recorded in each result's errors metadata because the shared TechniqueResult schema has no dedicated retry field."
            )
        )
    }

    internal fun verifyOne(bytes: ByteArray, trial: Int, index: Int, input: ExperimentInput, mode: Mode): Check {
        val endpoint = "/eth/v1/beacon/light_client/updates?start_period=1931&count=1"
        val request = "GET $endpoint\nAccept: application/json\n".toByteArray()
        val payloads = when (input.failureMode) {
            "source-mismatch" -> listOf(bytes, bytes + " ".toByteArray())
            "tamper" -> listOf(bytes, mutateFixture(bytes))
            else -> listOf(bytes, bytes)
        }
        var sent = 0L
        var received = 0L
        var attempts = 0
        var stagedFirst: Fetch? = null
        val logicalCalls = AtomicInteger(0)
        val fetches = try {
            if (mode.parallel) {
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val futures = payloads.mapIndexed { sourceIndex, payload ->
                        pool.submit(Callable { logicalCalls.incrementAndGet(); mockFetch(sourceIndex, payload, request, input, mode.gzip, trial, index) })
                    }
                    var firstFailure: Throwable? = null
                    val completed = futures.map { future ->
                        try { future.get(10, TimeUnit.SECONDS) }
                        catch (t: Throwable) { if (firstFailure == null) firstFailure = t; null }
                    }
                    firstFailure?.let { throw it }
                    completed.filterNotNull()
                } finally { pool.shutdownNow() }
            } else if (mode.staged) {
                logicalCalls.incrementAndGet()
                val first = mockFetch(0, payloads[0], request, input, mode.gzip, trial, index)
                stagedFirst = first
                // A malformed/unsupported first response cannot yield VERIFIED and avoids
                // spending bytes on source B. Valid responses still require source B quorum.
                canonicalDigest(first.decoded)
                logicalCalls.incrementAndGet()
                val second = mockFetch(1, payloads[1], request, input, mode.gzip, trial, index)
                listOf(first, second)
            } else {
                payloads.mapIndexed { sourceIndex, payload ->
                    logicalCalls.incrementAndGet(); mockFetch(sourceIndex, payload, request, input, mode.gzip, trial, index)
                }
            }
        } catch (e: Exception) {
            val calls = logicalCalls.get()
            val first = stagedFirst
            return Check(false, sha256(("UNAVAILABLE:${rootCause(e).message}").toByteArray()), input.networkDelayMillis,
                calls, first?.attempts ?: calls, request.size.toLong() * (first?.attempts ?: calls),
                first?.receivedBytes ?: 0L, "UNAVAILABLE")
        }
        attempts = fetches.sumOf { it.attempts }
        sent += fetches.sumOf { request.size.toLong() * it.attempts }
        received += fetches.sumOf { it.receivedBytes }
        val digestA = canonicalDigest(fetches[0].decoded)
        val digestB = canonicalDigest(fetches[1].decoded)
        // Deterministic freshness model: fixture age is the configured observation period.
        // It is not a wall-clock age measurement from a live endpoint.
        val stale = if (input.failureMode == "timeout") input.maxFreshnessMillis + 1 else input.periodMillis
        if (stale > input.maxFreshnessMillis) return Check(false, sha256("STALE:$digestA:$digestB".toByteArray()), stale,
            fetches.sumOf { it.logicalRequests }, attempts, sent, received, "STALE")
        if (!fetches[0].decoded.contentEquals(fetches[1].decoded) || digestA != digestB) {
            return Check(false, sha256("MISMATCH:$digestA:$digestB".toByteArray()), stale,
                fetches.sumOf { it.logicalRequests }, attempts, sent, received, "SOURCE_MISMATCH")
        }
        return Check(true, digestA, stale, fetches.sumOf { it.logicalRequests }, attempts, sent, received, null)
    }

    private fun mockFetch(sourceIndex: Int, payload: ByteArray, request: ByteArray, input: ExperimentInput,
                          gzip: Boolean, trial: Int, fixtureIndex: Int): Fetch {
        val maxRetries = 2
        var attempt = 0
        while (true) {
            attempt++
            val jitter = Math.floorMod(input.seed + trial.toLong() + fixtureIndex.toLong() + sourceIndex.toLong(), 3L)
            val delay = input.networkDelayMillis + jitter
            if (delay > 0) Thread.sleep(delay)
            when (input.failureMode) {
                "timeout" -> throw IllegalStateException("MOCK_TIMEOUT")
                "429", "503" -> if (attempt == 1) continue
            }
            val maybeGzip = if (gzip) gzip(payload) else payload
            val decoded = if (gzip) ungzip(maybeGzip) else maybeGzip
            val transientErrorBytes = (attempt - 1) * 32L
            return Fetch("operator-${if (sourceIndex == 0) "a" else "b"}", maybeGzip, decoded,
                logicalRequests = 1, attempts = attempt, receivedBytes = maybeGzip.size.toLong() + transientErrorBytes)
        }
    }

    private fun loadFixtures(root: String): List<ByteArray> {
        val dir = File(root, "test-vectors/ethereum")
        return (1929..1931).map { period ->
            val f = File(dir, "mainnet-light-client-period-$period.json")
            require(f.isFile) { "FIXTURE_MISSING:${f.absolutePath}" }
            f.readBytes().also { canonicalDigest(it) }
        }
    }

    /** Parse then re-serialize to compare semantic JSON without whitespace/order artifacts. */
    private fun canonicalDigest(bytes: ByteArray): String = sha256(JsonParser.parseString(bytes.toString(Charsets.UTF_8)).toString().toByteArray())
    private fun mutateFixture(bytes: ByteArray): ByteArray {
        val s = bytes.toString(Charsets.UTF_8)
        val marker = "sync_committee_signature"
        val pos = s.indexOf(marker)
        if (pos < 0) return bytes + "x".toByteArray()
        val quote = s.indexOf('"', s.indexOf(':', pos) + 1)
        val altered = StringBuilder(s).also { b -> b.setCharAt(quote + 1, if (b[quote + 1] == '0') '1' else '0') }
        return altered.toString().toByteArray()
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
        out.toByteArray()
    }
    private fun ungzip(bytes: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    // Reflective so the class has no hard java.lang.management reference on Android API 26.
    private fun currentThreadCpuNanos(): Long? = try {
        val management = Class.forName("java.lang.management.ManagementFactory")
        val bean = management.getMethod("getThreadMXBean").invoke(null)
        val supported = bean.javaClass.getMethod("isCurrentThreadCpuTimeSupported").invoke(bean) as Boolean
        if (supported) bean.javaClass.getMethod("getCurrentThreadCpuTime").invoke(bean) as Long else null
    } catch (_: Throwable) { null }
    private fun rootCause(t: Throwable): Throwable = generateSequence(t) { it.cause }.last()
}
