package com.example.data.repository

import com.example.core.diagnostics.DiagnosticCategory
import com.example.core.diagnostics.DiagnosticLevel
import com.example.core.diagnostics.ShareLishDiagnostics
import com.example.core.network.tcp.ConnectionSessionManager
import com.example.core.security.TrustedPeerRecord
import com.example.core.security.TrustedPeerStore
import com.example.domain.repository.TrustedPeersRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates [TrustedPeerStore] mutations with [ConnectionSessionManager] under a mutex so
 * trust revocation immediately closes active sessions without racing new connections.
 *
 * Strictly NEVER deletes completed/verified user files or unrelated transfer history.
 */
class DefaultTrustedPeersRepository(
    private val trustedPeerStore: TrustedPeerStore,
    private val sessionManager: ConnectionSessionManager,
    private val onActivePeerRevoked: (suspend (peerDeviceId: String?) -> Unit)? = null
) : TrustedPeersRepository {

    private val mutationMutex = Mutex()

    override val trustedPeers: Flow<List<TrustedPeerRecord>> = trustedPeerStore.observeRecords()

    override fun getTrustedPeer(peerDeviceId: String): TrustedPeerRecord? =
        trustedPeerStore.getRecord(peerDeviceId)

    override suspend fun updateLocalLabel(peerDeviceId: String, localLabel: String): Boolean =
        mutationMutex.withLock {
            trustedPeerStore.updateLocalLabel(peerDeviceId, localLabel)
        }

    override suspend fun revokePeer(peerDeviceId: String): Boolean = mutationMutex.withLock {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (safeId.isBlank()) return@withLock false
        // Bump revocation epoch & delete trust pin BEFORE closing the socket so an in-flight
        // handshake cannot re-commit trust during disconnect.
        trustedPeerStore.revokePeer(safeId)
        val disconnected = sessionManager.disconnectIfPeer(
            peerDeviceId = safeId,
            reason = "Kepercayaan perangkat dicabut. Sesi dihentikan."
        )
        if (disconnected) {
            runCatching { onActivePeerRevoked?.invoke(safeId) }
        }
        ShareLishDiagnostics.record(
            DiagnosticCategory.TRUST,
            DiagnosticLevel.WARN,
            "PEER_REVOKED",
            "Kepercayaan perangkat dicabut (disconnected=$disconnected)."
        )
        disconnected
    }

    override suspend fun clearAllPeers(): Boolean = mutationMutex.withLock {
        // Bump global clear epoch & wipe store BEFORE closing active sessions.
        trustedPeerStore.clearAll()
        val disconnected = sessionManager.disconnectAllActiveSessions(
            reason = "Semua perangkat tepercaya dihapus. Sesi dihentikan."
        )
        if (disconnected) {
            runCatching { onActivePeerRevoked?.invoke(null) }
        }
        ShareLishDiagnostics.record(
            DiagnosticCategory.TRUST,
            DiagnosticLevel.WARN,
            "ALL_PEERS_CLEARED",
            "Seluruh perangkat tepercaya dihapus (disconnected=$disconnected)."
        )
        disconnected
    }
}
