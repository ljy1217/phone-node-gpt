package core

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** Complete identity for one in-flight public evidence fetch. */
data class RequestKey(
    val chainId: String,
    val networkId: String,
    val providerId: String,
    val requestKind: String,
    val blockIdOrHeight: String,
    val normalizedParameters: String
) {
    init {
        listOf(chainId, networkId, providerId, requestKind, blockIdOrHeight).forEach {
            require(it.isNotBlank() && it.length <= 256) { "SHARED_REQUEST_KEY_FIELD_INVALID" }
        }
        require(normalizedParameters.length <= 4096) { "SHARED_REQUEST_PARAMETERS_TOO_LARGE" }
    }
}

/** Coalesces concurrent fetches. The shared value must itself be immutable. */
class SharedRequestManager<T>(
    private val maxConcurrentRequests: Int = 64,
    private val maxInFlightBytes: Long = 8L * 1024 * 1024
) {
    internal class Entry<T>(val cancelUnderlying: () -> Unit) {
        val result = CompletableFuture<T>()
        val participants = linkedSetOf<Long>()
        val controls = linkedMapOf<Long, RunControl>()
        val networkAccountingParticipants = linkedSetOf<Long>()
        var started = false
        var reservedBytes = 0L
    }

    inner class Lease internal constructor(
        internal val key: RequestKey,
        internal val id: Long,
        internal val entryRef: Entry<T>,
        val isAccountedBySharedNetwork: Boolean
    ) : AutoCloseable {
        @Volatile var isProducer = false
            private set
        @Volatile internal var closed = false

        internal fun markProducer() { isProducer = true }

        /** Reserve bytes as they are read, before retaining each chunk. */
        fun reserveBytes(count: Long) = reserve(this, count)

        /** All callers receive the same immutable result object. */
        fun execute(
            checkActive: () -> Unit,
            remainingMillis: () -> Long,
            action: () -> T
        ): T = executeLease(this, checkActive, remainingMillis, action)

        override fun close() = release(this)
    }

    private val lock = Any()
    private val entries = HashMap<RequestKey, Entry<T>>()
    private val nextId = AtomicLong(1)
    private var bytesReserved = 0L

    init {
        require(maxConcurrentRequests in 1..1024) { "SHARED_REQUEST_CONCURRENCY_LIMIT_INVALID" }
        require(maxInFlightBytes in 1..(256L * 1024 * 1024)) { "SHARED_REQUEST_BYTE_LIMIT_INVALID" }
    }

    fun acquire(
        key: RequestKey,
        cancelUnderlying: () -> Unit = {},
        participantControl: RunControl? = null
    ): Lease = synchronized(lock) {
        val entry = entries[key] ?: run {
            if (entries.size >= maxConcurrentRequests) throw RunLimitException("SHARED_REQUEST_CONCURRENCY_LIMIT_EXCEEDED")
            Entry(cancelUnderlying).also { entries[key] = it }
        }
        val isAccountedBySharedNetwork = participantControl != null && !entry.started
        val lease = Lease(key, nextId.getAndIncrement(), entry, isAccountedBySharedNetwork)
        entry.participants.add(lease.id)
        participantControl?.let {
            entry.controls[lease.id] = it
            if (isAccountedBySharedNetwork) entry.networkAccountingParticipants.add(lease.id)
        }
        lease
    }

    /** Active caller controls for composing shared network accounting and cancellation. */
    fun activeControls(lease: Lease): List<RunControl> = synchronized(lock) {
        val entry = entries[lease.key] ?: return@synchronized emptyList()
        if (entry !== lease.entryRef) return@synchronized emptyList()
        entry.controls.values.toList()
    }

    fun networkAccountingControls(lease: Lease): List<RunControl> = synchronized(lock) {
        val entry = entries[lease.key] ?: return@synchronized emptyList()
        if (entry !== lease.entryRef) return@synchronized emptyList()
        entry.networkAccountingParticipants.mapNotNull(entry.controls::get)
    }

    /** Compatibility operation for explicit completion; failed results are never cached. */
    fun complete(key: RequestKey, result: T) = synchronized(lock) {
        val entry = entries[key] ?: return@synchronized
        if (!entry.result.isDone) entry.result.complete(result)
    }

    fun fail(key: RequestKey, failure: Throwable) = synchronized(lock) {
        entries[key]?.let { if (!it.result.isDone) it.result.completeExceptionally(failure) }
    }

    fun release(key: RequestKey, lease: Lease) {
        require(key == lease.key) { "SHARED_REQUEST_KEY_MISMATCH" }
        release(lease)
    }

    private fun reserve(lease: Lease, count: Long) = synchronized(lock) {
        require(count >= 0) { "SHARED_REQUEST_BYTE_COUNT_INVALID" }
        val entry = entries[lease.key] ?: throw CancellationException("SHARED_REQUEST_EXPIRED")
        check(entry === lease.entryRef && entry.participants.isNotEmpty()) { "SHARED_REQUEST_EXPIRED" }
        if (count > maxInFlightBytes - bytesReserved) throw RunLimitException("SHARED_REQUEST_BYTE_LIMIT_EXCEEDED")
        bytesReserved += count
        entry.reservedBytes += count
    }

    private fun executeLease(lease: Lease, checkActive: () -> Unit, remainingMillis: () -> Long, action: () -> T): T {
        val entry: Entry<T>
        synchronized(lock) {
            entry = activeEntry(lease)
            if (!entry.started) {
                entry.started = true
                lease.markProducer()
            }
        }
        if (lease.producer) {
            try {
                val value = action()
                entry.result.complete(value)
            } catch (t: Throwable) {
                entry.result.completeExceptionally(t)
            }
        }
        while (true) {
            checkActive()
            val remaining = remainingMillis().coerceAtLeast(1)
            try {
                return entry.result.get(minOf(remaining, 100L), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Poll cancellation/deadline without keeping per-waiter callbacks in the manager.
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("RUN_CANCELLED")
            }
        }
    }

    private fun activeEntry(lease: Lease): Entry<T> {
        check(!lease.closed) { "SHARED_REQUEST_LEASE_CLOSED" }
        val entry = entries[lease.key] ?: throw CancellationException("SHARED_REQUEST_EXPIRED")
        check(lease.id in entry.participants) { "SHARED_REQUEST_PARTICIPANT_MISSING" }
        return entry
    }

    private fun release(lease: Lease) {
        var cancel: (() -> Unit)? = null
        synchronized(lock) {
            if (lease.closed) return
            lease.closed = true
            val entry = entries[lease.key] ?: return
            entry.participants.remove(lease.id)
            entry.controls.remove(lease.id)
            entry.networkAccountingParticipants.remove(lease.id)
            if (entry.participants.isEmpty()) {
                if (!entry.result.isDone) {
                    entry.result.completeExceptionally(CancellationException("SHARED_REQUEST_CANCELLED"))
                    cancel = entry.cancelUnderlying
                }
                bytesReserved -= entry.reservedBytes
                entries.remove(lease.key)
            }
        }
        cancel?.let { runCatching(it) }
    }

    /** Cancel the underlying request and detach every current participant. */
    fun cancel(key: RequestKey) {
        val cancel: (() -> Unit)?
        synchronized(lock) {
            val entry = entries.remove(key) ?: return
            entry.result.completeExceptionally(CancellationException("SHARED_REQUEST_CANCELLED"))
            bytesReserved -= entry.reservedBytes
            cancel = if (entry.started) entry.cancelUnderlying else null
        }
        cancel?.let { runCatching(it) }
    }

    /** Remove completed, unreferenced records and release any accounted storage. */
    fun clear() = synchronized(lock) {
        val removable = entries.filterValues { it.result.isDone && it.participants.isEmpty() }.keys.toList()
        removable.forEach { key ->
            val entry = entries.remove(key) ?: return@forEach
            bytesReserved -= entry.reservedBytes
        }
    }

    fun activeRequestCount(): Int = synchronized(lock) { entries.size }
    fun activeParticipantCount(): Int = synchronized(lock) { entries.values.sumOf { it.participants.size } }
    fun reservedByteCount(): Long = synchronized(lock) { bytesReserved }
}
