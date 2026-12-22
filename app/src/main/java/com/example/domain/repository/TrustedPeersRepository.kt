package com.example.domain.repository

import com.example.core.security.TrustedPeerRecord
import kotlinx.coroutines.flow.Flow

/**
 * Domain contract for managing the user's trusted peer device registry (Stage 4D).
 *
 * Implementations MUST:
 * - Never expose private keys, session tokens, passwords, raw IPs, or ports.
 * - Never treat display names / local labels as cryptographic authentication identity.
 * - Terminate active sessions belonging to a revoked peer without deleting validated files
 *   or unrelated transfer history.
 */
interface TrustedPeersRepository {
    val trustedPeers: Flow<List<TrustedPeerRecord>>

    fun getTrustedPeer(peerDeviceId: String): TrustedPeerRecord?

    suspend fun updateLocalLabel(peerDeviceId: String, localLabel: String): Boolean

    /**
     * Revokes trust for [peerDeviceId] and terminates any live session with that peer.
     * Returns true if an active session for that peer was disconnected.
     */
    suspend fun revokePeer(peerDeviceId: String): Boolean

    /**
     * Clears all trusted peer entries and terminates any active session.
     * Returns true if an active session was disconnected.
     */
    suspend fun clearAllPeers(): Boolean
}
