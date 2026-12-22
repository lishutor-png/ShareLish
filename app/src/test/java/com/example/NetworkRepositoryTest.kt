package com.example

import com.example.core.network.ConnectivityStatus
import com.example.core.network.NetworkMonitor
import com.example.core.network.NetworkStatus
import com.example.data.repository.DefaultNetworkRepository
import com.example.domain.usecase.ObserveNetworkStatusUseCase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkRepositoryTest {

    private class FakeNetworkMonitor(
        initial: NetworkStatus = NetworkStatus.Disconnected
    ) : NetworkMonitor {
        private val statusFlow = MutableStateFlow(initial)

        override fun observeNetworkStatus(): Flow<NetworkStatus> = statusFlow

        override fun getCurrentNetworkStatus(): NetworkStatus = statusFlow.value

        fun emit(status: NetworkStatus) {
            statusFlow.value = status
        }
    }

    @Test
    fun `reports disconnected state clearly when offline`() {
        val monitor = FakeNetworkMonitor(NetworkStatus.Disconnected)
        val repository = DefaultNetworkRepository(monitor)
        val useCase = ObserveNetworkStatusUseCase(repository)

        val current = useCase.currentStatus()
        assertEquals(ConnectivityStatus.DISCONNECTED, current.connectivityStatus)
        assertFalse(current.isWifiConnected)
        assertFalse(current.isLocalNetworkAvailable)
        assertFalse(current.isReadyForLocalSharing)
    }

    @Test
    fun `reactively emits transitions between disconnected, non-wifi, and wifi connected`() = runTest {
        val monitor = FakeNetworkMonitor(NetworkStatus.Disconnected)
        val repository = DefaultNetworkRepository(monitor)

        val emitted = mutableListOf<NetworkStatus>()
        val job = launch {
            repository.networkStatus.take(3).toList(emitted)
        }
        advanceUntilIdle()

        val cellularOnly = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_OTHER,
            isWifiConnected = false,
            isLocalNetworkAvailable = false,
            isValidated = true
        )
        monitor.emit(cellularOnly)
        advanceUntilIdle()

        val wifiConnected = NetworkStatus(
            connectivityStatus = ConnectivityStatus.CONNECTED_WIFI,
            isWifiConnected = true,
            isLocalNetworkAvailable = true,
            isValidated = true
        )
        monitor.emit(wifiConnected)
        advanceUntilIdle()
        job.join()

        assertEquals(3, emitted.size)
        assertFalse(emitted[0].isReadyForLocalSharing)
        assertEquals(ConnectivityStatus.CONNECTED_OTHER, emitted[1].connectivityStatus)
        assertFalse(emitted[1].isReadyForLocalSharing)
        assertEquals(ConnectivityStatus.CONNECTED_WIFI, emitted[2].connectivityStatus)
        assertTrue(emitted[2].isReadyForLocalSharing)
    }
}
