package com.example.core.transfer

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe cancellation coordinator for active streaming transfers.
 * Checked inside every chunk loop iteration so cancellation stops I/O immediately.
 */
class TransferCancellationManager {
    private val cancelled = AtomicBoolean(false)
    private val generation = AtomicLong(0L)

    @Volatile
    var cancelReason: String = ""
        private set

    fun startNewTransfer(): Long {
        cancelled.set(false)
        cancelReason = ""
        return generation.incrementAndGet()
    }

    fun requestCancel(reason: String = "Transfer dibatalkan.") {
        cancelReason = reason
        cancelled.set(true)
    }

    fun isCancelled(expectedGeneration: Long? = null): Boolean {
        if (expectedGeneration != null && generation.get() != expectedGeneration) {
            return true
        }
        return cancelled.get()
    }

    fun reset() {
        generation.incrementAndGet()
        cancelled.set(false)
        cancelReason = ""
    }
}
