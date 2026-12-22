package com.example.core.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

val Context.shareLishTrustedPeersDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sharelish_trusted_peers"
)

enum class PeerTrustStatus {
    TRUSTED,
    UNKNOWN,
    FINGERPRINT_CHANGED
}

/**
 * Persisted trust status displayed in the Trusted Devices registry.
 * A peer marked [NEEDS_REVERIFICATION] is never trusted automatically until fresh SAS verification succeeds.
 */
enum class StoredPeerTrustStatus {
    TRUSTED,
    NEEDS_REVERIFICATION
}

/**
 * Monotonic snapshot version preventing an in-flight connection/re-verification handshake
 * from re-introducing a trust entry after the user revoked that peer or cleared all peers.
 */
data class TrustSnapshotVersion(
    val globalClearEpoch: Long,
    val peerRevokeVersion: Long
)

/**
 * Safe, non-sensitive record describing a peer device pinned by X.509 SHA-256 fingerprint.
 *
 * Strictly NEVER stores private keys, session tokens, passwords, IP addresses, or ports.
 * [localLabel] is purely a local display alias and is NEVER used for cryptographic authentication.
 */
data class TrustedPeerRecord(
    val peerDeviceId: String,
    val displayName: String,
    val certificateFingerprintSha256: String,
    val trustedAtMillis: Long,
    val localLabel: String = "",
    val lastConnectedAtMillis: Long = trustedAtMillis,
    val status: StoredPeerTrustStatus = StoredPeerTrustStatus.TRUSTED,
    val pendingFingerprintSha256: String? = null
) {
    val hasCustomLabel: Boolean
        get() = localLabel.isNotBlank()

    val effectiveDisplayName: String
        get() = localLabel.ifBlank { displayName.ifBlank { DEFAULT_PEER_NAME } }

    val shortFingerprint: String
        get() = CertificateValidator.formatShortFingerprint(certificateFingerprintSha256)

    val formattedFullFingerprint: String
        get() = certificateFingerprintSha256.lowercase().chunked(4).joinToString(" ").uppercase()

    val pendingShortFingerprint: String?
        get() = pendingFingerprintSha256?.let { CertificateValidator.formatShortFingerprint(it) }

    val formattedPendingFullFingerprint: String?
        get() = pendingFingerprintSha256?.lowercase()?.chunked(4)?.joinToString(" ")?.uppercase()

    val shortDeviceId: String
        get() = if (peerDeviceId.length > 16) peerDeviceId.take(8) + "…" + peerDeviceId.takeLast(6) else peerDeviceId

    companion object {
        const val DEFAULT_PEER_NAME = "Perangkat ShareLish"
        const val MAX_LABEL_LENGTH = 60

        fun sanitizeLabel(raw: String): String =
            raw.replace("|", " ")
                .filter { ch -> ch >= ' ' && ch != '\u007F' }
                .trim()
                .take(MAX_LABEL_LENGTH)

        fun sanitizeDeviceId(id: String): String =
            id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64)

        fun isValidSha256Hex(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        fun sortRecords(records: Collection<TrustedPeerRecord>): List<TrustedPeerRecord> =
            records.sortedWith(
                compareBy<TrustedPeerRecord> {
                    if (it.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION) 0 else 1
                }.thenByDescending { it.lastConnectedAtMillis }
                    .thenBy { it.effectiveDisplayName.lowercase() }
                    .thenBy { it.peerDeviceId }
            )
    }
}

/**
 * Persistent trust relationship store pinning verified peer X.509 SHA-256 fingerprints.
 * Keyed exclusively by [TrustedPeerRecord.peerDeviceId] — display names are never used for auth.
 * Never stores private keys, session tokens, passwords, raw IP addresses, or ports.
 */
interface TrustedPeerStore {
    fun checkTrust(peerDeviceId: String, fingerprintSha256: String): PeerTrustStatus
    fun getRecord(peerDeviceId: String): TrustedPeerRecord?

    fun getAllRecords(): List<TrustedPeerRecord> = emptyList()
    fun observeRecords(): Flow<List<TrustedPeerRecord>> =
        MutableStateFlow(getAllRecords()).asStateFlow()

    fun getTrustSnapshotVersion(peerDeviceId: String): TrustSnapshotVersion =
        TrustSnapshotVersion(globalClearEpoch = 0L, peerRevokeVersion = 0L)

    suspend fun trustPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        trustedAtMillis: Long = System.currentTimeMillis()
    )

    /**
     * Atomically commits a verified first-time or changed-certificate pin ONLY if neither
     * [revokePeer] nor [clearAll] occurred since [expectedVersion] was captured.
     * Returns true if committed, false if aborted due to concurrent revocation/clear.
     */
    suspend fun commitVerifiedPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        expectedVersion: TrustSnapshotVersion,
        verifiedAtMillis: Long = System.currentTimeMillis()
    ): Boolean {
        trustPeer(peerDeviceId, displayName, fingerprintSha256, verifiedAtMillis)
        return true
    }

    /**
     * Marks an existing trusted device as requiring fresh SAS verification because its presented
     * certificate fingerprint changed. NEVER replaces the pinned fingerprint automatically.
     */
    suspend fun markFingerprintChanged(
        peerDeviceId: String,
        newFingerprintSha256: String,
        observedAtMillis: Long = System.currentTimeMillis()
    ): Boolean = false

    /**
     * Updates the peer-reported display name and last-connected timestamp ONLY while the peer
     * remains actively [StoredPeerTrustStatus.TRUSTED]. Preserves [TrustedPeerRecord.localLabel]
     * and [TrustedPeerRecord.trustedAtMillis].
     */
    suspend fun updateLastConnected(
        peerDeviceId: String,
        displayName: String,
        timestampMillis: Long = System.currentTimeMillis()
    ): Boolean = false

    /**
     * Sets or clears a user-chosen local display alias without modifying cryptographic identity,
     * fingerprint, trust status, or first-trusted date.
     */
    suspend fun updateLocalLabel(
        peerDeviceId: String,
        localLabel: String
    ): Boolean = false

    suspend fun revokePeer(peerDeviceId: String)
    suspend fun clearAll()
}

class InMemoryTrustedPeerStore : TrustedPeerStore {
    private val lock = Any()
    private val records = LinkedHashMap<String, TrustedPeerRecord>()
    private val recordsFlow = MutableStateFlow<List<TrustedPeerRecord>>(emptyList())
    private val globalClearEpoch = AtomicLong(0L)
    private val peerRevokeVersions = ConcurrentHashMap<String, Long>()

    override fun checkTrust(peerDeviceId: String, fingerprintSha256: String): PeerTrustStatus {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val existing = synchronized(lock) { records[safeId] } ?: return PeerTrustStatus.UNKNOWN
        if (existing.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION) {
            return PeerTrustStatus.FINGERPRINT_CHANGED
        }
        return if (CertificateValidator.fingerprintsEqual(
                existing.certificateFingerprintSha256,
                fingerprintSha256
            )
        ) {
            PeerTrustStatus.TRUSTED
        } else {
            PeerTrustStatus.FINGERPRINT_CHANGED
        }
    }

    override fun getRecord(peerDeviceId: String): TrustedPeerRecord? {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        return synchronized(lock) { records[safeId] }
    }

    override fun getAllRecords(): List<TrustedPeerRecord> =
        synchronized(lock) { TrustedPeerRecord.sortRecords(records.values) }

    override fun observeRecords(): Flow<List<TrustedPeerRecord>> = recordsFlow.asStateFlow()

    override fun getTrustSnapshotVersion(peerDeviceId: String): TrustSnapshotVersion {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        return synchronized(lock) {
            TrustSnapshotVersion(
                globalClearEpoch = globalClearEpoch.get(),
                peerRevokeVersion = peerRevokeVersions[safeId] ?: 0L
            )
        }
    }

    override suspend fun trustPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        trustedAtMillis: Long
    ) {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (safeId.isBlank() || !TrustedPeerRecord.isValidSha256Hex(fingerprintSha256)) return
        val safeFp = fingerprintSha256.lowercase()
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName).ifBlank {
            TrustedPeerRecord.DEFAULT_PEER_NAME
        }
        synchronized(lock) {
            val existing = records[safeId]
            val isSameFingerprint = existing != null &&
                CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeFp)
            records[safeId] = TrustedPeerRecord(
                peerDeviceId = safeId,
                displayName = safeName,
                certificateFingerprintSha256 = safeFp,
                trustedAtMillis = if (isSameFingerprint) existing.trustedAtMillis else trustedAtMillis,
                localLabel = existing?.localLabel.orEmpty(),
                lastConnectedAtMillis = trustedAtMillis,
                status = StoredPeerTrustStatus.TRUSTED,
                pendingFingerprintSha256 = null
            )
            emitLocked()
        }
    }

    override suspend fun commitVerifiedPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        expectedVersion: TrustSnapshotVersion,
        verifiedAtMillis: Long
    ): Boolean {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (safeId.isBlank() || !TrustedPeerRecord.isValidSha256Hex(fingerprintSha256)) return false
        val safeFp = fingerprintSha256.lowercase()
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName).ifBlank {
            TrustedPeerRecord.DEFAULT_PEER_NAME
        }
        synchronized(lock) {
            val currentGlobal = globalClearEpoch.get()
            val currentPeerVer = peerRevokeVersions[safeId] ?: 0L
            if (currentGlobal != expectedVersion.globalClearEpoch ||
                currentPeerVer != expectedVersion.peerRevokeVersion
            ) {
                return false
            }
            val existing = records[safeId]
            val isSameFingerprint = existing != null &&
                CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeFp)
            records[safeId] = TrustedPeerRecord(
                peerDeviceId = safeId,
                displayName = safeName,
                certificateFingerprintSha256 = safeFp,
                trustedAtMillis = if (isSameFingerprint) existing.trustedAtMillis else verifiedAtMillis,
                localLabel = existing?.localLabel.orEmpty(),
                lastConnectedAtMillis = verifiedAtMillis,
                status = StoredPeerTrustStatus.TRUSTED,
                pendingFingerprintSha256 = null
            )
            emitLocked()
            return true
        }
    }

    override suspend fun markFingerprintChanged(
        peerDeviceId: String,
        newFingerprintSha256: String,
        observedAtMillis: Long
    ): Boolean {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (!TrustedPeerRecord.isValidSha256Hex(newFingerprintSha256)) return false
        val safeNewFp = newFingerprintSha256.lowercase()
        synchronized(lock) {
            val existing = records[safeId] ?: return false
            if (CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeNewFp) &&
                existing.status == StoredPeerTrustStatus.TRUSTED
            ) {
                return false
            }
            records[safeId] = existing.copy(
                status = StoredPeerTrustStatus.NEEDS_REVERIFICATION,
                pendingFingerprintSha256 = safeNewFp
            )
            emitLocked()
            return true
        }
    }

    override suspend fun updateLastConnected(
        peerDeviceId: String,
        displayName: String,
        timestampMillis: Long
    ): Boolean {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName)
        synchronized(lock) {
            val existing = records[safeId] ?: return false
            if (existing.status != StoredPeerTrustStatus.TRUSTED) return false
            records[safeId] = existing.copy(
                displayName = safeName.ifBlank { existing.displayName },
                lastConnectedAtMillis = maxOf(existing.lastConnectedAtMillis, timestampMillis)
            )
            emitLocked()
            return true
        }
    }

    override suspend fun updateLocalLabel(peerDeviceId: String, localLabel: String): Boolean {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val cleanLabel = TrustedPeerRecord.sanitizeLabel(localLabel)
        synchronized(lock) {
            val existing = records[safeId] ?: return false
            records[safeId] = existing.copy(localLabel = cleanLabel)
            emitLocked()
            return true
        }
    }

    override suspend fun revokePeer(peerDeviceId: String) {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        synchronized(lock) {
            peerRevokeVersions[safeId] = (peerRevokeVersions[safeId] ?: 0L) + 1L
            records.remove(safeId)
            emitLocked()
        }
    }

    override suspend fun clearAll() {
        synchronized(lock) {
            globalClearEpoch.incrementAndGet()
            records.clear()
            emitLocked()
        }
    }

    private fun emitLocked() {
        recordsFlow.value = TrustedPeerRecord.sortRecords(records.values)
    }
}

/**
 * DataStore-backed trust registry keeping verified peer certificate pins across app restarts.
 * Format v2: `v2|<fp>|<trustedAt>|<lastConnected>|<status>|<pendingFp>|<peerName>|<localLabel>`
 * Legacy format v1 (`<fp>|<trustedAt>|<peerName>`) is migrated safely on read.
 * Zero private keys, session tokens, passwords, IP addresses, or ports are ever stored.
 */
class DataStoreTrustedPeerStore(
    private val dataStore: DataStore<Preferences>
) : TrustedPeerStore {

    private val lock = Any()
    private val cache = LinkedHashMap<String, TrustedPeerRecord>()
    private val recordsFlow = MutableStateFlow<List<TrustedPeerRecord>>(emptyList())
    private val globalClearEpoch = AtomicLong(0L)
    private val peerRevokeVersions = ConcurrentHashMap<String, Long>()

    @Volatile
    private var loaded: Boolean = false

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val prefs = runCatching { runBlocking { dataStore.data.first() } }.getOrNull()
            prefs?.asMap()?.forEach { (key, value) ->
                if (key.name.startsWith(KEY_PREFIX) && value is String) {
                    val deviceId = TrustedPeerRecord.sanitizeDeviceId(key.name.removePrefix(KEY_PREFIX))
                    if (deviceId.isNotBlank()) {
                        parseRecord(deviceId, value)?.let { cache[deviceId] = it }
                    }
                }
            }
            recordsFlow.value = TrustedPeerRecord.sortRecords(cache.values)
            loaded = true
        }
    }

    override fun checkTrust(peerDeviceId: String, fingerprintSha256: String): PeerTrustStatus {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val existing = synchronized(lock) { cache[safeId] } ?: return PeerTrustStatus.UNKNOWN
        if (existing.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION) {
            return PeerTrustStatus.FINGERPRINT_CHANGED
        }
        return if (CertificateValidator.fingerprintsEqual(
                existing.certificateFingerprintSha256,
                fingerprintSha256
            )
        ) {
            PeerTrustStatus.TRUSTED
        } else {
            PeerTrustStatus.FINGERPRINT_CHANGED
        }
    }

    override fun getRecord(peerDeviceId: String): TrustedPeerRecord? {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        return synchronized(lock) { cache[safeId] }
    }

    override fun getAllRecords(): List<TrustedPeerRecord> {
        ensureLoaded()
        return synchronized(lock) { TrustedPeerRecord.sortRecords(cache.values) }
    }

    override fun observeRecords(): Flow<List<TrustedPeerRecord>> {
        ensureLoaded()
        return recordsFlow.asStateFlow()
    }

    override fun getTrustSnapshotVersion(peerDeviceId: String): TrustSnapshotVersion {
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        return synchronized(lock) {
            TrustSnapshotVersion(
                globalClearEpoch = globalClearEpoch.get(),
                peerRevokeVersion = peerRevokeVersions[safeId] ?: 0L
            )
        }
    }

    override suspend fun trustPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        trustedAtMillis: Long
    ) {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (safeId.isBlank() || !TrustedPeerRecord.isValidSha256Hex(fingerprintSha256)) return
        val safeFp = fingerprintSha256.lowercase()
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName).ifBlank {
            TrustedPeerRecord.DEFAULT_PEER_NAME
        }
        val record = synchronized(lock) {
            val existing = cache[safeId]
            val isSameFingerprint = existing != null &&
                CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeFp)
            TrustedPeerRecord(
                peerDeviceId = safeId,
                displayName = safeName,
                certificateFingerprintSha256 = safeFp,
                trustedAtMillis = if (isSameFingerprint) existing.trustedAtMillis else trustedAtMillis,
                localLabel = existing?.localLabel.orEmpty(),
                lastConnectedAtMillis = trustedAtMillis,
                status = StoredPeerTrustStatus.TRUSTED,
                pendingFingerprintSha256 = null
            ).also {
                cache[safeId] = it
                emitLocked()
            }
        }
        persistRecord(record)
    }

    override suspend fun commitVerifiedPeer(
        peerDeviceId: String,
        displayName: String,
        fingerprintSha256: String,
        expectedVersion: TrustSnapshotVersion,
        verifiedAtMillis: Long
    ): Boolean {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (safeId.isBlank() || !TrustedPeerRecord.isValidSha256Hex(fingerprintSha256)) return false
        val safeFp = fingerprintSha256.lowercase()
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName).ifBlank {
            TrustedPeerRecord.DEFAULT_PEER_NAME
        }
        val record = synchronized(lock) {
            val currentGlobal = globalClearEpoch.get()
            val currentPeerVer = peerRevokeVersions[safeId] ?: 0L
            if (currentGlobal != expectedVersion.globalClearEpoch ||
                currentPeerVer != expectedVersion.peerRevokeVersion
            ) {
                return false
            }
            val existing = cache[safeId]
            val isSameFingerprint = existing != null &&
                CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeFp)
            TrustedPeerRecord(
                peerDeviceId = safeId,
                displayName = safeName,
                certificateFingerprintSha256 = safeFp,
                trustedAtMillis = if (isSameFingerprint) existing.trustedAtMillis else verifiedAtMillis,
                localLabel = existing?.localLabel.orEmpty(),
                lastConnectedAtMillis = verifiedAtMillis,
                status = StoredPeerTrustStatus.TRUSTED,
                pendingFingerprintSha256 = null
            ).also {
                cache[safeId] = it
                emitLocked()
            }
        }
        // Re-check revocation version before persisting to disk so concurrent revoke wins.
        val postCheckOk = synchronized(lock) {
            globalClearEpoch.get() == expectedVersion.globalClearEpoch &&
                (peerRevokeVersions[safeId] ?: 0L) == expectedVersion.peerRevokeVersion &&
                cache[safeId] == record
        }
        if (!postCheckOk) return false
        persistRecord(record)
        return true
    }

    override suspend fun markFingerprintChanged(
        peerDeviceId: String,
        newFingerprintSha256: String,
        observedAtMillis: Long
    ): Boolean {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        if (!TrustedPeerRecord.isValidSha256Hex(newFingerprintSha256)) return false
        val safeNewFp = newFingerprintSha256.lowercase()
        val updated = synchronized(lock) {
            val existing = cache[safeId] ?: return false
            if (CertificateValidator.fingerprintsEqual(existing.certificateFingerprintSha256, safeNewFp) &&
                existing.status == StoredPeerTrustStatus.TRUSTED
            ) {
                return false
            }
            existing.copy(
                status = StoredPeerTrustStatus.NEEDS_REVERIFICATION,
                pendingFingerprintSha256 = safeNewFp
            ).also {
                cache[safeId] = it
                emitLocked()
            }
        }
        persistRecord(updated)
        return true
    }

    override suspend fun updateLastConnected(
        peerDeviceId: String,
        displayName: String,
        timestampMillis: Long
    ): Boolean {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val safeName = TrustedPeerRecord.sanitizeLabel(displayName)
        val updated = synchronized(lock) {
            val existing = cache[safeId] ?: return false
            if (existing.status != StoredPeerTrustStatus.TRUSTED) return false
            existing.copy(
                displayName = safeName.ifBlank { existing.displayName },
                lastConnectedAtMillis = maxOf(existing.lastConnectedAtMillis, timestampMillis)
            ).also {
                cache[safeId] = it
                emitLocked()
            }
        }
        persistRecord(updated)
        return true
    }

    override suspend fun updateLocalLabel(peerDeviceId: String, localLabel: String): Boolean {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        val cleanLabel = TrustedPeerRecord.sanitizeLabel(localLabel)
        val updated = synchronized(lock) {
            val existing = cache[safeId] ?: return false
            existing.copy(localLabel = cleanLabel).also {
                cache[safeId] = it
                emitLocked()
            }
        }
        persistRecord(updated)
        return true
    }

    override suspend fun revokePeer(peerDeviceId: String) {
        ensureLoaded()
        val safeId = TrustedPeerRecord.sanitizeDeviceId(peerDeviceId)
        synchronized(lock) {
            peerRevokeVersions[safeId] = (peerRevokeVersions[safeId] ?: 0L) + 1L
            cache.remove(safeId)
            emitLocked()
        }
        dataStore.edit { prefs ->
            prefs.remove(stringPreferencesKey("$KEY_PREFIX$safeId"))
        }
    }

    override suspend fun clearAll() {
        ensureLoaded()
        synchronized(lock) {
            globalClearEpoch.incrementAndGet()
            cache.clear()
            emitLocked()
        }
        dataStore.edit { prefs ->
            prefs.clear()
        }
    }

    private suspend fun persistRecord(record: TrustedPeerRecord) {
        dataStore.edit { prefs ->
            val current = synchronized(lock) { cache[record.peerDeviceId] } ?: return@edit
            prefs[stringPreferencesKey("$KEY_PREFIX${current.peerDeviceId}")] = serializeRecord(current)
        }
    }

    private fun serializeRecord(record: TrustedPeerRecord): String {
        val pendingFp = record.pendingFingerprintSha256.orEmpty().lowercase()
        val safeName = TrustedPeerRecord.sanitizeLabel(record.displayName)
        val safeLabel = TrustedPeerRecord.sanitizeLabel(record.localLabel)
        return listOf(
            RECORD_VERSION_V2,
            record.certificateFingerprintSha256.lowercase(),
            record.trustedAtMillis.toString(),
            record.lastConnectedAtMillis.toString(),
            record.status.name,
            pendingFp,
            safeName,
            safeLabel
        ).joinToString("|")
    }

    internal fun parseRecord(deviceId: String, raw: String): TrustedPeerRecord? {
        if (raw.startsWith("$RECORD_VERSION_V2|")) {
            val parts = raw.split("|", limit = 8)
            if (parts.size < 7) return null
            val fp = parts[1].lowercase()
            if (!TrustedPeerRecord.isValidSha256Hex(fp)) return null
            val trustedAt = parts[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val lastConnected = parts[3].toLongOrNull()?.coerceAtLeast(trustedAt) ?: trustedAt
            val status = runCatching { StoredPeerTrustStatus.valueOf(parts[4]) }
                .getOrDefault(StoredPeerTrustStatus.NEEDS_REVERIFICATION)
            val pendingRaw = parts[5].lowercase()
            val pendingFp = pendingRaw.takeIf { TrustedPeerRecord.isValidSha256Hex(it) }
            val peerName = TrustedPeerRecord.sanitizeLabel(parts[6]).ifBlank {
                TrustedPeerRecord.DEFAULT_PEER_NAME
            }
            val localLabel = TrustedPeerRecord.sanitizeLabel(parts.getOrNull(7).orEmpty())
            return TrustedPeerRecord(
                peerDeviceId = deviceId,
                displayName = peerName,
                certificateFingerprintSha256 = fp,
                trustedAtMillis = trustedAt,
                localLabel = localLabel,
                lastConnectedAtMillis = lastConnected,
                status = status,
                pendingFingerprintSha256 = pendingFp
            )
        }
        // Safe migration path for legacy v1 records: <fp>|<trustedAt>|<displayName>
        val parts = raw.split("|", limit = 3)
        if (parts.size < 2) return null
        val fp = parts[0].lowercase()
        if (!TrustedPeerRecord.isValidSha256Hex(fp)) return null
        val ts = parts[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val name = TrustedPeerRecord.sanitizeLabel(parts.getOrNull(2).orEmpty()).ifBlank {
            TrustedPeerRecord.DEFAULT_PEER_NAME
        }
        return TrustedPeerRecord(
            peerDeviceId = deviceId,
            displayName = name,
            certificateFingerprintSha256 = fp,
            trustedAtMillis = ts,
            localLabel = "",
            lastConnectedAtMillis = ts,
            status = StoredPeerTrustStatus.TRUSTED,
            pendingFingerprintSha256 = null
        )
    }

    private fun emitLocked() {
        recordsFlow.value = TrustedPeerRecord.sortRecords(cache.values)
    }

    companion object {
        private const val KEY_PREFIX = "peer_"
        private const val RECORD_VERSION_V2 = "v2"
    }
}
