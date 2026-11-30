package works.resolve.key.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** What the app remembers between launches: which host, and where the last trajectory ran. */
data class KeySettings(val hostUrl: String? = null, val lastCwd: String? = null)

/** The two preferences, kept as strings; blank is unset. */
class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    private object Keys {
        val HOST_URL = stringPreferencesKey("host_url")
        val LAST_CWD = stringPreferencesKey("last_cwd")
    }

    val settings: Flow<KeySettings> = dataStore.data.map { prefs ->
        KeySettings(
            hostUrl = prefs[Keys.HOST_URL]?.takeIf { it.isNotBlank() },
            lastCwd = prefs[Keys.LAST_CWD]?.takeIf { it.isNotBlank() }
        )
    }

    suspend fun currentSettings(): KeySettings = settings.first()

    suspend fun setHostUrl(url: String) {
        dataStore.edit { it[Keys.HOST_URL] = url }
    }

    suspend fun setLastCwd(cwd: String) {
        dataStore.edit { it[Keys.LAST_CWD] = cwd }
    }
}
