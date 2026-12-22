package com.example.feature.trusted

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.network.tcp.ConnectionState
import com.example.core.security.StoredPeerTrustStatus
import com.example.core.security.TrustedPeerRecord
import com.example.domain.repository.TrustedPeersRepository
import com.example.domain.usecase.ObserveConnectionStateUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface TrustedDevicesFeedback {
    data object LabelSaved : TrustedDevicesFeedback
    data object LabelCleared : TrustedDevicesFeedback
    data class PeerRevoked(val disconnectedActiveSession: Boolean) : TrustedDevicesFeedback
    data class AllCleared(val disconnectedActiveSession: Boolean) : TrustedDevicesFeedback
}

data class TrustedDevicesUiState(
    val peers: List<TrustedPeerRecord> = emptyList(),
    val activePeerDeviceId: String? = null,
    val selectedPeerId: String? = null,
    val renameTargetPeer: TrustedPeerRecord? = null,
    val draftLabel: String = "",
    val revokeTargetPeer: TrustedPeerRecord? = null,
    val showClearAllDialog: Boolean = false,
    val isBusy: Boolean = false,
    val feedback: TrustedDevicesFeedback? = null
) {
    val selectedPeer: TrustedPeerRecord?
        get() = selectedPeerId?.let { id -> peers.firstOrNull { it.peerDeviceId == id } }

    val needsReverificationCount: Int
        get() = peers.count { it.status == StoredPeerTrustStatus.NEEDS_REVERIFICATION }
}

private data class TrustedDialogState(
    val selectedPeerId: String? = null,
    val renameTargetPeer: TrustedPeerRecord? = null,
    val draftLabel: String = "",
    val revokeTargetPeer: TrustedPeerRecord? = null,
    val showClearAllDialog: Boolean = false,
    val isBusy: Boolean = false,
    val feedback: TrustedDevicesFeedback? = null
)

class TrustedDevicesViewModel(
    private val trustedPeersRepository: TrustedPeersRepository,
    observeConnectionStateUseCase: ObserveConnectionStateUseCase
) : ViewModel() {

    private val dialogState = MutableStateFlow(TrustedDialogState())

    val uiState: StateFlow<TrustedDevicesUiState> = combine(
        trustedPeersRepository.trustedPeers,
        observeConnectionStateUseCase(),
        dialogState
    ) { peers, connState, dialogs ->
        val activePeerId = when (connState) {
            is ConnectionState.Connected -> connState.session.peerDeviceId
            is ConnectionState.AwaitingApproval -> connState.peerDeviceId
            is ConnectionState.AwaitingCodeVerification -> connState.peerDeviceId
            is ConnectionState.Connecting -> connState.peerDeviceId
            is ConnectionState.SecuringTls -> connState.peerDeviceId
            else -> null
        }
        val validSelectedId = dialogs.selectedPeerId?.takeIf { id ->
            peers.any { it.peerDeviceId == id }
        }
        TrustedDevicesUiState(
            peers = peers,
            activePeerDeviceId = activePeerId,
            selectedPeerId = validSelectedId,
            renameTargetPeer = dialogs.renameTargetPeer,
            draftLabel = dialogs.draftLabel,
            revokeTargetPeer = dialogs.revokeTargetPeer,
            showClearAllDialog = dialogs.showClearAllDialog,
            isBusy = dialogs.isBusy,
            feedback = dialogs.feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TrustedDevicesUiState()
    )

    fun selectPeer(peer: TrustedPeerRecord) {
        dialogState.update { it.copy(selectedPeerId = peer.peerDeviceId) }
    }

    fun dismissDetail() {
        dialogState.update { it.copy(selectedPeerId = null) }
    }

    fun openRenameDialog(peer: TrustedPeerRecord) {
        dialogState.update {
            it.copy(
                renameTargetPeer = peer,
                draftLabel = peer.localLabel
            )
        }
    }

    fun onDraftLabelChanged(value: String) {
        val clipped = value.take(TrustedPeerRecord.MAX_LABEL_LENGTH)
        dialogState.update { it.copy(draftLabel = clipped) }
    }

    fun dismissRenameDialog() {
        dialogState.update { it.copy(renameTargetPeer = null, draftLabel = "") }
    }

    fun saveLocalLabel() {
        val target = dialogState.value.renameTargetPeer ?: return
        val sanitized = TrustedPeerRecord.sanitizeLabel(dialogState.value.draftLabel)
        viewModelScope.launch {
            dialogState.update { it.copy(isBusy = true) }
            val ok = trustedPeersRepository.updateLocalLabel(target.peerDeviceId, sanitized)
            dialogState.update {
                it.copy(
                    isBusy = false,
                    renameTargetPeer = null,
                    draftLabel = "",
                    feedback = if (ok) {
                        if (sanitized.isBlank()) TrustedDevicesFeedback.LabelCleared
                        else TrustedDevicesFeedback.LabelSaved
                    } else {
                        null
                    }
                )
            }
        }
    }

    fun requestRevokePeer(peer: TrustedPeerRecord) {
        dialogState.update { it.copy(revokeTargetPeer = peer) }
    }

    fun dismissRevokeDialog() {
        dialogState.update { it.copy(revokeTargetPeer = null) }
    }

    fun confirmRevokePeer() {
        val target = dialogState.value.revokeTargetPeer ?: return
        viewModelScope.launch {
            dialogState.update { it.copy(isBusy = true) }
            val disconnected = trustedPeersRepository.revokePeer(target.peerDeviceId)
            dialogState.update {
                it.copy(
                    isBusy = false,
                    revokeTargetPeer = null,
                    selectedPeerId = if (it.selectedPeerId == target.peerDeviceId) null else it.selectedPeerId,
                    feedback = TrustedDevicesFeedback.PeerRevoked(disconnected)
                )
            }
        }
    }

    fun requestClearAll() {
        dialogState.update { it.copy(showClearAllDialog = true) }
    }

    fun dismissClearAllDialog() {
        dialogState.update { it.copy(showClearAllDialog = false) }
    }

    fun confirmClearAll() {
        viewModelScope.launch {
            dialogState.update { it.copy(isBusy = true) }
            val disconnected = trustedPeersRepository.clearAllPeers()
            dialogState.update {
                it.copy(
                    isBusy = false,
                    showClearAllDialog = false,
                    selectedPeerId = null,
                    renameTargetPeer = null,
                    revokeTargetPeer = null,
                    feedback = TrustedDevicesFeedback.AllCleared(disconnected)
                )
            }
        }
    }

    fun consumeFeedback() {
        dialogState.update { it.copy(feedback = null) }
    }

    companion object {
        fun factory(
            trustedPeersRepository: TrustedPeersRepository,
            observeConnectionStateUseCase: ObserveConnectionStateUseCase
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return TrustedDevicesViewModel(
                    trustedPeersRepository = trustedPeersRepository,
                    observeConnectionStateUseCase = observeConnectionStateUseCase
                ) as T
            }
        }
    }
}
