package org.publicphoneverifier.android

import core.RunControl
import core.RunUsage
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Propagates WorkManager cancellation to an in-flight blocking HTTP connection. */
internal interface ConnectionCancellation {
    fun register(connection: HttpURLConnection): AutoCloseable
    fun registerShared(connection: HttpURLConnection, disconnectWhenCancelled: () -> Boolean): AutoCloseable = register(connection)
}

internal class CancellationAwareRunControl(private val delegate: RunControl) : RunControl, ConnectionCancellation {
    private val cancelled = AtomicBoolean(false)
    private val ids = AtomicLong()
    private data class Registration(val connection: HttpURLConnection, val disconnectWhenCancelled: () -> Boolean)
    private val active = ConcurrentHashMap<Long, Registration>()

    override fun register(connection: HttpURLConnection): AutoCloseable = registerShared(connection) { true }

    override fun registerShared(connection: HttpURLConnection, disconnectWhenCancelled: () -> Boolean): AutoCloseable {
        val id = ids.incrementAndGet()
        if (cancelled.get()) {
            if (runCatching(disconnectWhenCancelled).getOrDefault(true)) connection.disconnect()
            return AutoCloseable {}
        }
        active[id] = Registration(connection, disconnectWhenCancelled)
        if (cancelled.get() && active.remove(id) != null && runCatching(disconnectWhenCancelled).getOrDefault(true)) connection.disconnect()
        return AutoCloseable { active.remove(id) }
    }

    override fun checkActive() = delegate.checkActive()
    override fun reserveRequest() = delegate.reserveRequest()
    override fun reserveAttempt(sentBytes: Long) = delegate.reserveAttempt(sentBytes)
    override fun recordReceived(bytes: Long) = delegate.recordReceived(bytes)
    override fun remainingMillis(): Long = delegate.remainingMillis()
    override fun usage(): RunUsage = delegate.usage()
    override fun cancel(reason: String) {
        delegate.cancel(reason)
        if (cancelled.compareAndSet(false, true)) active.values.filter { runCatching(it.disconnectWhenCancelled).getOrDefault(true) }
            .forEach { runCatching { it.connection.disconnect() } }
    }
}
