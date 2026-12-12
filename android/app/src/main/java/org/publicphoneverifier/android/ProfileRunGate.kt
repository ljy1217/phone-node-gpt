package org.publicphoneverifier.android

import java.util.concurrent.atomic.AtomicBoolean

/** Process-local guard against overlapping profile verification workers. */
internal object ProfileRunGate {
    private val running = AtomicBoolean(false)

    fun tryAcquire(): Lease? = if (running.compareAndSet(false, true)) Lease() else null

    class Lease internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) running.set(false) }
    }
}
