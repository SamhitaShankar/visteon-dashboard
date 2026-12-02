package org.maplibre.navigation.android.example.visteon.ui

import android.app.Activity
import android.content.res.Configuration
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import org.maplibre.navigation.android.example.R
import org.maplibre.navigation.android.example.visteon.settings.VisteonAppPreferences

/**
 * Ensures consistent status bar and navigation bar background and icon contrast
 * in both Light and Dark appearance modes across API levels.
 */
object VisteonSystemBars {

    @Suppress("DEPRECATION")
    fun apply(activity: Activity) {
        val window = activity.window ?: return
        val isSysDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = VisteonAppPreferences.isDarkEffective(isSysDark)

        window.statusBarColor = ContextCompat.getColor(activity, R.color.visteon_bg_primary)
        window.navigationBarColor = ContextCompat.getColor(activity, R.color.visteon_bg_nav_bar)

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }
}
