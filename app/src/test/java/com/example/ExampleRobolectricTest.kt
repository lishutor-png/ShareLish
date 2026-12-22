package com.example

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import com.example.core.security.PermissionPolicy
import com.example.data.local.DataStorePreferencesDataSource
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `app name matches ShareLish`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("ShareLish", appName)
    }

    @Test
    fun `permission policy requests no runtime permissions and no location access`() {
        assertTrue(PermissionPolicy.requiredRuntimePermissionsForStage1().isEmpty())
        assertFalse(
            PermissionPolicy.stage1DeclaredPermissions.any { it.contains("LOCATION", ignoreCase = true) }
        )
        assertEquals(
            listOf(PermissionPolicy.NEARBY_WIFI_DEVICES_PERMISSION),
            PermissionPolicy.plannedDiscoveryRuntimePermissions(sdkInt = 33)
        )
        assertTrue(PermissionPolicy.plannedDiscoveryRuntimePermissions(sdkInt = 31).isEmpty())
    }

    @Test
    fun `DataStore persists custom device name across data source recreation`() = runTest {
        val file = File(tempFolder.newFolder(), "sharelish_test.preferences_pb")
        val testScope = TestScope(UnconfinedTestDispatcher(testScheduler))
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            scope = testScope.backgroundScope,
            produceFile = { file }
        )

        val firstSource = DataStorePreferencesDataSource(dataStore)
        firstSource.setCustomDeviceName("ShareLish Lab")
        firstSource.setThemeModeKey("dark")
        firstSource.setStorageFolderKey("documents")
        firstSource.setAnonymousDeviceId("0f1e2d3c4b5a6978")

        // Re-wrap same backing file to verify persisted read
        val secondSource = DataStorePreferencesDataSource(dataStore)
        val stored = secondSource.preferencesFlow.first()
        assertEquals("ShareLish Lab", stored.customDeviceName)
        assertEquals("dark", stored.themeModeKey)
        assertEquals("documents", stored.storageFolderKey)
        assertEquals("0f1e2d3c4b5a6978", stored.anonymousDeviceId)
    }
}
