import core.RequestKey
import core.SharedRequestManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class SharedRequestManagerTest {
    private fun key(provider: String = "provider-a", op: String = "height/10") = RequestKey(
        chainId = "chain-x", networkId = "mainnet", providerId = provider,
        requestKind = "GET", blockIdOrHeight = "10", normalizedParameters = op
    )

    @Test fun oneHundredConcurrentIdenticalRequestsExecuteOnce() {
        val manager = SharedRequestManager<String>()
        val leases = List(100) { manager.acquire(key()) }
        val calls = AtomicInteger()
        val gate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(32)
        try {
            val jobs = leases.map { lease -> pool.submit<String> {
                gate.await()
                lease.execute({}, { 5_000 }) { calls.incrementAndGet(); Thread.sleep(30); "same" }
            } }
            gate.countDown()
            assertEquals(List(100) { "same" }, jobs.map { it.get(10, TimeUnit.SECONDS) })
            assertEquals(1, calls.get())
        } finally { leases.forEach { it.close() }; pool.shutdownNow() }
        assertEquals(0, manager.activeRequestCount())
    }

    @Test fun providerAndParametersArePartOfIdentity() {
        val manager = SharedRequestManager<String>(maxConcurrentRequests = 128)
        val keys = (0 until 100).map { key(if (it % 2 == 0) "provider-a" else "provider-b", "height/$it") }
        val leases = keys.map { manager.acquire(it) }
        val calls = AtomicInteger()
        try {
            leases.zip(keys).forEach { (lease, requestKey) ->
                assertEquals(requestKey.normalizedParameters, lease.execute({}, { 1000 }) { calls.incrementAndGet(); requestKey.normalizedParameters })
            }
            assertEquals(100, calls.get())
        } finally { leases.forEach { it.close() } }
    }

    @Test fun partialReleaseKeepsRequestAndLastReleaseCancelsAndReleasesBytes() {
        val manager = SharedRequestManager<ByteArray>(maxInFlightBytes = 16)
        val cancelled = AtomicInteger()
        val one = manager.acquire(key(), cancelUnderlying = { cancelled.incrementAndGet() })
        val two = manager.acquire(key(), cancelUnderlying = { error("existing request must retain original cancellation") })
        one.close()
        assertEquals(0, cancelled.get())
        val third = manager.acquire(key())
        assertEquals(2, third.execute({}, { 1000 }) { third.reserveBytes(8); byteArrayOf(1, 2) }.size)
        two.close(); third.close()
        assertEquals(0L, manager.reservedByteCount())

        val all = manager.acquire(key("provider-b"), cancelUnderlying = { cancelled.incrementAndGet() })
        all.close()
        assertEquals(0, cancelled.get())
        assertEquals(0, manager.activeRequestCount())
    }

    @Test fun failureIsNotReusedAndOversizedReservationFailsClosed() {
        val manager = SharedRequestManager<String>(maxInFlightBytes = 4)
        val first = manager.acquire(key())
        assertFails { first.execute({}, { 1000 }) { error("transport failed") } }
        first.close()
        val retry = manager.acquire(key())
        assertEquals("new", retry.execute({}, { 1000 }) { "new" })
        retry.close()
        val capped = manager.acquire(key("provider-b"))
        assertFails { capped.execute({}, { 1000 }) { capped.reserveBytes(5); "unreachable" } }
        capped.close()
        assertEquals(0L, manager.reservedByteCount())
        assertEquals(0, manager.activeRequestCount())
    }

    @Test fun explicitCancelStopsOneUnderlyingRequestAndRemovesItsEntry() {
        val manager = SharedRequestManager<String>()
        val cancelled = AtomicInteger()
        val one = manager.acquire(key(), cancelUnderlying = { cancelled.incrementAndGet() })
        val two = manager.acquire(key())
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val future = pool.submit<String> { one.execute({}, { 5_000 }) { started.countDown(); finish.await(); "late" } }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        manager.cancel(key())
        assertEquals(1, cancelled.get())
        assertEquals(0, manager.activeRequestCount())
        assertFails { two.execute({}, { 1000 }) { "must not run" } }
        finish.countDown()
        assertFails { future.get(2, TimeUnit.SECONDS) }
        one.close(); two.close()
        pool.shutdownNow()
        assertEquals(0L, manager.reservedByteCount())
    }

    @Test fun explicitCompletionPreventsStartingNetworkWork() {
        val manager = SharedRequestManager<String>()
        val lease = manager.acquire(key())
        manager.complete(key(), "already-completed")
        assertEquals("already-completed", lease.execute({}, { 1000 }) { error("completed request must not execute") })
        lease.close()
        assertEquals(0, manager.activeRequestCount())
    }

    @Test fun thousandCompletedRequestsLeaveNoRecords() {
        val manager = SharedRequestManager<Int>()
        repeat(1_000) { i ->
            val lease = manager.acquire(key(op = "height/$i"))
            assertEquals(i, lease.execute({}, { 1000 }) { i })
            lease.close()
        }
        manager.clear()
        assertEquals(0, manager.activeRequestCount())
        assertEquals(0, manager.activeParticipantCount())
        assertEquals(0L, manager.reservedByteCount())
    }
}
