package com.example.feature.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.queue.TransferQueueItem
import com.example.core.queue.TransferQueueManager
import com.example.core.queue.TransferQueueStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class QueueFilter {
    ALL,
    ACTIVE,
    WAITING,
    RESUMABLE,
    COMPLETED,
    FAILED
}

data class TransferQueueUiState(
    val allItems: List<TransferQueueItem> = emptyList(),
    val filteredItems: List<TransferQueueItem> = emptyList(),
    val selectedFilter: QueueFilter = QueueFilter.ALL,
    val activeCount: Int = 0,
    val waitingCount: Int = 0,
    val completedCount: Int = 0,
    val corruptionRecovered: Boolean = false,
    val pendingDeleteItem: TransferQueueItem? = null,
    val feedbackMessage: String? = null
)

class TransferQueueViewModel(
    private val queueManager: TransferQueueManager
) : ViewModel() {

    private val selectedFilter = MutableStateFlow(QueueFilter.ALL)
    private val pendingDeleteItem = MutableStateFlow<TransferQueueItem?>(null)
    private val feedbackMessage = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            queueManager.ensureLoaded()
        }
    }

    val uiState: StateFlow<TransferQueueUiState> = combine(
        queueManager.items,
        queueManager.corruptionRecovered,
        selectedFilter,
        pendingDeleteItem,
        feedbackMessage
    ) { items, corrupted, filter, pendingDel, feedback ->
        val sorted = items.sortedByDescending { it.updatedAtMillis }
        val filtered = when (filter) {
            QueueFilter.ALL -> sorted
            QueueFilter.ACTIVE -> sorted.filter { it.status.isActive }
            QueueFilter.WAITING -> sorted.filter {
                it.status == TransferQueueStatus.QUEUED || it.status == TransferQueueStatus.PAUSED
            }
            QueueFilter.RESUMABLE -> sorted.filter { it.status == TransferQueueStatus.RESUMABLE }
            QueueFilter.COMPLETED -> sorted.filter { it.status == TransferQueueStatus.COMPLETED }
            QueueFilter.FAILED -> sorted.filter {
                it.status == TransferQueueStatus.FAILED || it.status == TransferQueueStatus.CANCELLED
            }
        }
        TransferQueueUiState(
            allItems = sorted,
            filteredItems = filtered,
            selectedFilter = filter,
            activeCount = items.count { it.status.isActive },
            waitingCount = items.count { it.status == TransferQueueStatus.QUEUED },
            completedCount = items.count { it.status == TransferQueueStatus.COMPLETED },
            corruptionRecovered = corrupted,
            pendingDeleteItem = pendingDel,
            feedbackMessage = feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TransferQueueUiState()
    )

    fun selectFilter(filter: QueueFilter) {
        selectedFilter.value = filter
    }

    fun pauseJob(transferId: String) {
        viewModelScope.launch {
            queueManager.requestPauseAfterCurrentFile(transferId)
        }
    }

    fun resumeJob(transferId: String) {
        viewModelScope.launch {
            queueManager.resumeJob(transferId)
        }
    }

    fun retryJob(transferId: String) {
        viewModelScope.launch {
            queueManager.retryJob(transferId)
        }
    }

    fun cancelJob(transferId: String) {
        viewModelScope.launch {
            queueManager.cancelJob(transferId)
        }
    }

    fun requestDelete(item: TransferQueueItem) {
        pendingDeleteItem.value = item
    }

    fun dismissDeleteDialog() {
        pendingDeleteItem.value = null
    }

    fun confirmDelete() {
        val target = pendingDeleteItem.value ?: return
        pendingDeleteItem.value = null
        viewModelScope.launch {
            val removed = queueManager.removeJob(target.transferId)
            if (!removed) {
                feedbackMessage.value = "Pekerjaan aktif harus dibatalkan terlebih dahulu sebelum dihapus."
            }
        }
    }

    fun clearCompleted() {
        viewModelScope.launch {
            queueManager.clearCompleted()
        }
    }

    fun consumeFeedback() {
        feedbackMessage.value = null
    }

    companion object {
        fun factory(queueManager: TransferQueueManager): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return TransferQueueViewModel(queueManager) as T
                }
            }
    }
}
