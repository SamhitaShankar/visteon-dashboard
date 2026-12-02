package org.maplibre.navigation.android.example.visteon.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.DeveloperDiagnosticsCategory

class VisteonAppPreferencesTest {

    @Test
    fun `default settings keep Developer Mode OFF and Dark appearance primary`() {
        val defaults = VisteonAppSettings()
        assertFalse(defaults.developerModeEnabled)
        assertFalse(defaults.simulateNavigationEnabled)
        assertFalse(defaults.effectiveSimulateNavigation)
        assertEquals(VisteonAppearanceMode.DARK, defaults.appearanceMode)
    }

    @Test
    fun `simulation mode is gated strictly behind Developer Mode`() {
        val blockedWhenDevOff = VisteonAppSettings(
            developerModeEnabled = false,
            simulateNavigationEnabled = true
        )
        assertFalse(blockedWhenDevOff.effectiveSimulateNavigation)

        val allowedWhenDevOn = VisteonAppSettings(
            developerModeEnabled = true,
            simulateNavigationEnabled = true
        )
        assertTrue(allowedWhenDevOn.effectiveSimulateNavigation)
    }

    @Test
    fun `all 4 Developer Tools diagnostic categories plus ALL are defined cleanly`() {
        val categories = DeveloperDiagnosticsCategory.entries
        assertEquals(5, categories.size)
        assertTrue(categories.contains(DeveloperDiagnosticsCategory.NAVIGATION))
        assertTrue(categories.contains(DeveloperDiagnosticsCategory.BLUETOOTH))
        assertTrue(categories.contains(DeveloperDiagnosticsCategory.MUSIC))
        assertTrue(categories.contains(DeveloperDiagnosticsCategory.NOTIFICATION))
    }
}
