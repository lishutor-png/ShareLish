package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private const val SHARELISH_PREFS_NAME = "sharelish_settings"

val Context.shareLishDataStore: DataStore<Preferences> by preferencesDataStore(
    name = SHARELISH_PREFS_NAME
)

class DataStorePreferencesDataSource(
    private val dataStore: DataStore<Preferences>
) : PreferencesDataSource {

    override val preferencesFlow: Flow<StoredPreferences> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            StoredPreferences(
                customDeviceName = prefs[KEY_CUSTOM_DEVICE_NAME],
                themeModeKey = prefs[KEY_THEME_MODE],
                storageFolderKey = prefs[KEY_STORAGE_FOLDER],
                anonymousDeviceId = prefs[KEY_ANONYMOUS_DEVICE_ID],
                filePickerModeKey = prefs[KEY_FILE_PICKER_MODE]
            )
        }

    override suspend fun setCustomDeviceName(name: String) {
        dataStore.edit { prefs ->
            prefs[KEY_CUSTOM_DEVICE_NAME] = name
        }
    }

    override suspend fun clearCustomDeviceName() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_CUSTOM_DEVICE_NAME)
        }
    }

    override suspend fun setThemeModeKey(key: String) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = key
        }
    }

    override suspend fun setStorageFolderKey(key: String) {
        dataStore.edit { prefs ->
            prefs[KEY_STORAGE_FOLDER] = key
        }
    }

    override suspend fun setAnonymousDeviceId(id: String) {
        dataStore.edit { prefs ->
            prefs[KEY_ANONYMOUS_DEVICE_ID] = id
        }
    }

    override suspend fun setFilePickerModeKey(key: String) {
        dataStore.edit { prefs ->
            prefs[KEY_FILE_PICKER_MODE] = key
        }
    }

    companion object {
        val KEY_CUSTOM_DEVICE_NAME = stringPreferencesKey("custom_device_name")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_STORAGE_FOLDER = stringPreferencesKey("storage_folder")
        val KEY_ANONYMOUS_DEVICE_ID = stringPreferencesKey("anonymous_device_id")
        val KEY_FILE_PICKER_MODE = stringPreferencesKey("file_picker_mode")
    }
}
