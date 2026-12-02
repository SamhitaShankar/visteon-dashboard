package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType

class DiagnosticEntryPolicyTest {

    @Test
    fun `entry mode defaults cleanly when opened from single category all button or overlay`() {
        assertEquals(
            DiagnosticEntryMode.ALL_CATEGORIES,
            DiagnosticEntryPolicy.resolveEntryMode(null, DeveloperDiagnosticsCategory.ALL)
        )
        assertEquals(
            DiagnosticEntryMode.SINGLE_CATEGORY,
            DiagnosticEntryPolicy.resolveEntryMode(null, DeveloperDiagnosticsCategory.NAVIGATION)
        )
        assertEquals(
            DiagnosticEntryMode.SINGLE_CATEGORY,
            DiagnosticEntryPolicy.resolveEntryMode(null, DeveloperDiagnosticsCategory.NOTIFICATION)
        )
        assertEquals(
            DiagnosticEntryMode.IN_NAVIGATION_OVERLAY,
            DiagnosticEntryPolicy.resolveEntryMode(
                DiagnosticEntryMode.IN_NAVIGATION_OVERLAY.name,
                DeveloperDiagnosticsCategory.ALL
            )
        )
    }

    @Test
    fun `single category mode hides category selector shows category title and isolates cards`() {
        val navPlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.SINGLE_CATEGORY,
            selectedCategory = DeveloperDiagnosticsCategory.NAVIGATION,
            transport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            isDebug = true
        )
        assertEquals("Navigation Diagnostics", navPlan.headerTitle)
        assertFalse(navPlan.showCategorySelector)
        assertTrue(navPlan.showBackButton)
        assertFalse(navPlan.showCloseButton)
        assertTrue(navPlan.showNavDiagnostics)
        assertTrue(navPlan.showNavTelemetryJson)
        assertFalse(navPlan.showBluetoothConnection)
        assertFalse(navPlan.showMediaDiagnostics)
        assertFalse(navPlan.showNotificationsDiagnostics)

        val btPlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.SINGLE_CATEGORY,
            selectedCategory = DeveloperDiagnosticsCategory.BLUETOOTH,
            transport = VisteonTransportType.BLE_GATT,
            isDebug = true
        )
        assertEquals("Bluetooth Diagnostics", btPlan.headerTitle)
        assertFalse(btPlan.showCategorySelector)
        assertTrue(btPlan.showBackButton)
        assertFalse(btPlan.showCloseButton)
        assertFalse(btPlan.showNavDiagnostics)
        assertTrue(btPlan.showBluetoothConnection)
        assertFalse(btPlan.showClassicDevices)
        assertTrue(btPlan.showBleDevices)
        assertTrue(btPlan.showLoopbackTest)
        assertTrue(btPlan.showCounters)
        assertTrue(btPlan.showCommandLogs)
        assertTrue(btPlan.showDiagnosticLogs)

        val musicPlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.SINGLE_CATEGORY,
            selectedCategory = DeveloperDiagnosticsCategory.MUSIC,
            transport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            isDebug = true
        )
        assertEquals("Music Diagnostics", musicPlan.headerTitle)
        assertFalse(musicPlan.showCategorySelector)
        assertTrue(musicPlan.showMediaDiagnostics)
        assertFalse(musicPlan.showBluetoothConnection)
        assertFalse(musicPlan.showNotificationsDiagnostics)

        val notifPlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.SINGLE_CATEGORY,
            selectedCategory = DeveloperDiagnosticsCategory.NOTIFICATION,
            transport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            isDebug = true
        )
        assertEquals("Notification Diagnostics", notifPlan.headerTitle)
        assertFalse(notifPlan.showCategorySelector)
        assertTrue(notifPlan.showNotificationsDiagnostics)
        assertFalse(notifPlan.showMediaDiagnostics)
        assertFalse(notifPlan.showNavDiagnostics)
    }

    @Test
    fun `all diagnostics and in navigation overlay modes retain selector and proper navigation button`() {
        val allModePlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.ALL_CATEGORIES,
            selectedCategory = DeveloperDiagnosticsCategory.ALL,
            transport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            isDebug = true
        )
        assertEquals("All Diagnostics", allModePlan.headerTitle)
        assertTrue(allModePlan.showCategorySelector)
        assertTrue(allModePlan.showBackButton)
        assertFalse(allModePlan.showCloseButton)
        assertTrue(allModePlan.showNavDiagnostics)
        assertTrue(allModePlan.showBluetoothConnection)
        assertTrue(allModePlan.showClassicDevices)
        assertFalse(allModePlan.showBleDevices)
        assertTrue(allModePlan.showMediaDiagnostics)
        assertTrue(allModePlan.showNotificationsDiagnostics)

        val overlayPlan = DiagnosticEntryPolicy.resolveVisibility(
            entryMode = DiagnosticEntryMode.IN_NAVIGATION_OVERLAY,
            selectedCategory = DeveloperDiagnosticsCategory.ALL,
            transport = VisteonTransportType.BLE_GATT,
            isDebug = false
        )
        assertEquals("All Diagnostics", overlayPlan.headerTitle)
        assertTrue(overlayPlan.showCategorySelector)
        assertFalse(overlayPlan.showBackButton)
        assertTrue(overlayPlan.showCloseButton)
        assertTrue(overlayPlan.showNavDiagnostics)
        assertTrue(overlayPlan.showNotificationsDiagnostics)
        assertFalse(overlayPlan.showLoopbackTest)
    }
}
