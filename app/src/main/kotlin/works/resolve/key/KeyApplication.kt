package works.resolve.key

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import okhttp3.OkHttpClient
import works.resolve.key.data.SettingsRepository
import works.resolve.key.net.KeyClient
import works.resolve.key.ui.KeyViewModel

/**
 * Application-level manual composition root: one HTTP client, the app's preferences, and the
 * client factory view models build hosts from (no DI framework).
 */
class KeyApplication : Application() {

    private val http: OkHttpClient by lazy { OkHttpClient() }

    val settings: SettingsRepository by lazy { SettingsRepository(settingsDataStore) }

    /** One host client at a time: the view model holds the one the saved URL names. */
    val clientFor: (String) -> KeyClient = { baseUrl -> KeyClient(baseUrl, http) }

    val viewModelFactory = viewModelFactory {
        initializer { KeyViewModel(settings, clientFor) }
    }
}

private val Context.settingsDataStore by preferencesDataStore(name = "settings")
