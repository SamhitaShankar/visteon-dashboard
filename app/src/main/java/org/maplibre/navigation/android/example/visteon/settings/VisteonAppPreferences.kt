package org.maplibre.navigation.android.example.visteon.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

enum class VisteonAppearanceMode(val displayName: String, val nightMode: Int) {
    DARK("Dark", AppCompatDelegate.MODE_NIGHT_YES),
    LIGHT("Light", AppCompatDelegate.MODE_NIGHT_NO),
    SYSTEM("System Default", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
}

data class VisteonAppSettings(
    val appearanceMode: VisteonAppearanceMode = VisteonAppearanceMode.DARK,
    val developerModeEnabled: Boolean = false,
    val simulateNavigationEnabled: Boolean = false
) {
    val effectiveSimulateNavigation: Boolean
        get() = developerModeEnabled && simulateNavigationEnabled
}

/**
 * Local persistent settings for Day 6A Visteon Companion App UI appearance,
 * Developer Mode gating (OFF by default), and navigation simulation developer option.
 */
object VisteonAppPreferences {

    private const val PREFS_NAME = "visteon_app_preferences"
    private const val KEY_APPEARANCE = "appearance_mode"
    private const val KEY_DEV_MODE = "developer_mode_enabled"
    private const val KEY_SIMULATE_NAV = "simulate_navigation_enabled"

    private val _settings = MutableStateFlow(VisteonAppSettings())
    val settings: StateFlow<VisteonAppSettings> = _settings.asStateFlow()

    private val initialized = AtomicBoolean(false)
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val app = context.applicationContext
        if (prefs == null) {
            prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        if (initialized.compareAndSet(false, true)) {
            val loaded = loadFromPrefs(prefs!!)
            _settings.value = loaded
            applyNightMode(loaded.appearanceMode)
        }
    }

    fun setAppearanceMode(mode: VisteonAppearanceMode) {
        val next = _settings.value.copy(appearanceMode = mode)
        _settings.value = next
        prefs?.edit()?.putString(KEY_APPEARANCE, mode.name)?.apply()
        applyNightMode(mode)
    }

    fun setDeveloperModeEnabled(enabled: Boolean) {
        val next = _settings.value.copy(
            developerModeEnabled = enabled,
            simulateNavigationEnabled = if (enabled) _settings.value.simulateNavigationEnabled else false
        )
        _settings.value = next
        prefs?.edit()
            ?.putBoolean(KEY_DEV_MODE, enabled)
            ?.putBoolean(KEY_SIMULATE_NAV, next.simulateNavigationEnabled)
            ?.apply()
    }

    fun setSimulateNavigationEnabled(enabled: Boolean) {
        val sanitized = _settings.value.developerModeEnabled && enabled
        val next = _settings.value.copy(simulateNavigationEnabled = sanitized)
        _settings.value = next
        prefs?.edit()?.putBoolean(KEY_SIMULATE_NAV, sanitized)?.apply()
    }

    fun isDarkEffective(isSystemInDark: Boolean): Boolean {
        return when (_settings.value.appearanceMode) {
            VisteonAppearanceMode.DARK -> true
            VisteonAppearanceMode.LIGHT -> false
            VisteonAppearanceMode.SYSTEM -> isSystemInDark
        }
    }

    private fun loadFromPrefs(store: SharedPreferences): VisteonAppSettings {
        val mode = runCatching {
            VisteonAppearanceMode.valueOf(
                store.getString(KEY_APPEARANCE, VisteonAppearanceMode.DARK.name)
                    ?: VisteonAppearanceMode.DARK.name
            )
        }.getOrDefault(VisteonAppearanceMode.DARK)
        val devEnabled = store.getBoolean(KEY_DEV_MODE, false)
        val simNav = devEnabled && store.getBoolean(KEY_SIMULATE_NAV, false)
        return VisteonAppSettings(
            appearanceMode = mode,
            developerModeEnabled = devEnabled,
            simulateNavigationEnabled = simNav
        )
    }

    private fun applyNightMode(mode: VisteonAppearanceMode) {
        if (AppCompatDelegate.getDefaultNightMode() != mode.nightMode) {
            AppCompatDelegate.setDefaultNightMode(mode.nightMode)
        }
    }
}
