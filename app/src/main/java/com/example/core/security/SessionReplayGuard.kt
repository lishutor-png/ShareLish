package com.example.core.security

import java.util.LinkedHashMap

/**
 * Guards against session ID replay, nonce reuse, and cross-session proof replay.
 */
class SessionReplayGuard(
    private val maxRememberedSessions: Int = DEFAULT_MAX_REMEMBERED,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    private val seenSessionKeys = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean {
            return size > maxRememberedSessions
        }
    }

    @Synchronized
    fun registerAndVerifyFresh(
        sessionId: String,
        clientNonce: String,
        serverNonce: String
    ): Boolean {
        if (sessionId.isBlank() || clientNonce.isBlank() || serverNonce.isBlank()) {
            return false
        }
        pruneExpiredLocked()
        val sessionKey = "sess:$sessionId"
        val noncePairKey = "nonce:$clientNonce:$serverNonce"
        val now = clock()
        if (seenSessionKeys.containsKey(sessionKey) || seenSessionKeys.containsKey(noncePairKey)) {
            return false
        }
        seenSessionKeys[sessionKey] = now
        seenSessionKeys[noncePairKey] = now
        return true
    }

    @Synchronized
    fun validateSequence(
        lastSequence: Long,
        incomingSequence: Long
    ): Boolean = incomingSequence == lastSequence + 1L

    private fun pruneExpiredLocked() {
        val now = clock()
        val iterator = seenSessionKeys.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value > ttlMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        private const val DEFAULT_MAX_REMEMBERED = 256
        private const val DEFAULT_TTL_MS = 10 * 60_000L
    }
}
