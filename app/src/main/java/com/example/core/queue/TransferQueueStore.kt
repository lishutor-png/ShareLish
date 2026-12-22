package com.example.core.queue

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

val Context.shareLishTransferQueueDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "sharelish_transfer_queue"
)

data class TransferQueueSnapshot(
    val items: List<TransferQueueItem>,
    val recoveredFromCorruption: Boolean = false
)

/**
 * Durable storage contract for the Stage 5B transfer queue.
 * Implementations persist strictly non-secret metadata using [TransferQueueCodec]
 * (magic "SLQT" + version + SHA-256 trailer).
 */
interface TransferQueueStore {
    suspend fun load(): TransferQueueSnapshot
    suspend fun save(items: List<TransferQueueItem>)
    suspend fun clear()
}

/**
 * Thread-safe in-memory queue store used by unit tests and previews.
 */
class InMemoryTransferQueueStore(
    initialEncoded: String? = null
) : TransferQueueStore {
    private val mutex = Mutex()
    private var encodedSnapshot: String = initialEncoded.orEmpty()

    override suspend fun load(): TransferQueueSnapshot = mutex.withLock {
        if (encodedSnapshot.isBlank()) {
            return@withLock TransferQueueSnapshot(emptyList(), recoveredFromCorruption = false)
        }
        val decoded = TransferQueueCodec.decodeFromBase64(encodedSnapshot)
        if (decoded == null) {
            encodedSnapshot = ""
            TransferQueueSnapshot(emptyList(), recoveredFromCorruption = true)
        } else {
            TransferQueueSnapshot(decoded, recoveredFromCorruption = false)
        }
    }

    override suspend fun save(items: List<TransferQueueItem>) = mutex.withLock {
        encodedSnapshot = TransferQueueCodec.encodeToBase64(items)
    }

    override suspend fun clear() = mutex.withLock {
        encodedSnapshot = ""
    }

    suspend fun rawEncoded(): String = mutex.withLock { encodedSnapshot }
}

/**
 * DataStore-backed queue persistence with corruption detection and atomic DataStore writes.
 * Excluded from Android backup / device-transfer rules.
 */
class DataStoreTransferQueueStore(
    private val dataStore: DataStore<Preferences>
) : TransferQueueStore {
    override suspend fun load(): TransferQueueSnapshot {
        val prefs = dataStore.data.first()
        val encoded = prefs[KEY_QUEUE_SNAPSHOT].orEmpty()
        if (encoded.isBlank()) {
            return TransferQueueSnapshot(emptyList(), recoveredFromCorruption = false)
        }
        val decoded = TransferQueueCodec.decodeFromBase64(encoded)
        return if (decoded == null) {
            // Quarantine corrupted snapshot instead of guessing job states
            dataStore.edit { it.remove(KEY_QUEUE_SNAPSHOT) }
            TransferQueueSnapshot(emptyList(), recoveredFromCorruption = true)
        } else {
            TransferQueueSnapshot(decoded, recoveredFromCorruption = false)
        }
    }

    override suspend fun save(items: List<TransferQueueItem>) {
        val encoded = TransferQueueCodec.encodeToBase64(items)
        dataStore.edit { prefs ->
            prefs[KEY_QUEUE_SNAPSHOT] = encoded
        }
    }

    override suspend fun clear() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_QUEUE_SNAPSHOT)
        }
    }

    private companion object {
        val KEY_QUEUE_SNAPSHOT = stringPreferencesKey("queue_snapshot_slqt_v1")
    }
}
