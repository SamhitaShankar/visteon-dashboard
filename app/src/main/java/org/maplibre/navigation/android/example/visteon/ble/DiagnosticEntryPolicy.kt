package org.maplibre.navigation.android.example.visteon.ble

import org.maplibre.navigation.android.example.visteon.comm.VisteonTransportType

/**
 * Presentation entry modes for the shared Developer Diagnostics screen.
 */
enum class DiagnosticEntryMode {
    /** Opened from one of the 4 specific Developer Tools cards; hides category selector. */
    SINGLE_CATEGORY,
    /** Opened from the Developer Tools "All" pill; keeps sticky category selector. */
    ALL_CATEGORIES,
    /** Opened inside active navigation; keeps sticky category selector and a single X close button. */
    IN_NAVIGATION_OVERLAY
}

/**
 * Resolved UI visibility state for header controls and category cards.
 */
data class DiagnosticVisibilityPlan(
    val headerTitle: String,
    val showCategorySelector: Boolean,
    val showBackButton: Boolean,
    val showCloseButton: Boolean,
    val showNavDiagnostics: Boolean,
    val showNavTelemetryJson: Boolean,
    val showBluetoothConnection: Boolean,
    val showClassicDevices: Boolean,
    val showBleDevices: Boolean,
    val showCounters: Boolean,
    val showCommandLogs: Boolean,
    val showDiagnosticLogs: Boolean,
    val showLoopbackTest: Boolean,
    val showMediaDiagnostics: Boolean,
    val showNotificationsDiagnostics: Boolean
)

object DiagnosticEntryPolicy {

    fun resolveEntryMode(
        explicitModeName: String?,
        initialCategory: DeveloperDiagnosticsCategory
    ): DiagnosticEntryMode {
        val parsed = explicitModeName?.let { raw ->
            runCatching { DiagnosticEntryMode.valueOf(raw) }.getOrNull()
        }
        if (parsed != null) return parsed
        return if (initialCategory == DeveloperDiagnosticsCategory.ALL) {
            DiagnosticEntryMode.ALL_CATEGORIES
        } else {
            DiagnosticEntryMode.SINGLE_CATEGORY
        }
    }

    fun resolveVisibility(
        entryMode: DiagnosticEntryMode,
        selectedCategory: DeveloperDiagnosticsCategory,
        transport: VisteonTransportType,
        isDebug: Boolean
    ): DiagnosticVisibilityPlan {
        val activeCategory = if (entryMode == DiagnosticEntryMode.SINGLE_CATEGORY &&
            selectedCategory == DeveloperDiagnosticsCategory.ALL
        ) {
            DeveloperDiagnosticsCategory.BLUETOOTH
        } else {
            selectedCategory
        }

        val showAll = activeCategory == DeveloperDiagnosticsCategory.ALL
        val showNav = showAll || activeCategory == DeveloperDiagnosticsCategory.NAVIGATION
        val showBt = showAll || activeCategory == DeveloperDiagnosticsCategory.BLUETOOTH
        val showMusic = showAll || activeCategory == DeveloperDiagnosticsCategory.MUSIC
        val showNotif = showAll || activeCategory == DeveloperDiagnosticsCategory.NOTIFICATION
        val isClassic = transport == VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM

        return DiagnosticVisibilityPlan(
            headerTitle = activeCategory.title,
            showCategorySelector = entryMode != DiagnosticEntryMode.SINGLE_CATEGORY,
            showBackButton = entryMode != DiagnosticEntryMode.IN_NAVIGATION_OVERLAY,
            showCloseButton = entryMode == DiagnosticEntryMode.IN_NAVIGATION_OVERLAY,
            showNavDiagnostics = showNav,
            showNavTelemetryJson = showNav,
            showBluetoothConnection = showBt,
            showClassicDevices = showBt && isClassic,
            showBleDevices = showBt && !isClassic,
            showCounters = showBt,
            showCommandLogs = showBt,
            showDiagnosticLogs = showBt,
            showLoopbackTest = isDebug && showBt,
            showMediaDiagnostics = showMusic,
            showNotificationsDiagnostics = showNotif
        )
    }
}
