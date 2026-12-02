package org.maplibre.navigation.android.example.visteon.classic

import org.maplibre.navigation.android.example.visteon.comm.DashboardConnectionState

data class ClassicBluetoothDevice(
    val address: String,
    val name: String,
    val rssi: Int? = null,
    val isBonded: Boolean,
    val isBonding: Boolean = false,
    val isAuthorized: Boolean
)

data class ClassicCounters(
    val txMessages: Long = 0L,
    val txBytes: Long = 0L,
    val rxMessages: Long = 0L,
    val rxBytes: Long = 0L,
    val queueDepth: Int = 0,
    val coalescedOrDroppedTelemetry: Long = 0L,
    val txErrors: Long = 0L,
    val rxErrors: Long = 0L,
    val malformedFrames: Long = 0L,
    val unauthorizedOrDupDropped: Long = 0L,
    val reconnectAttempts: Long = 0L,
    val loopbackRuns: Long = 0L
)

data class BluetoothClassicUiState(
    val connectionState: DashboardConnectionState = DashboardConnectionState.DISCONNECTED,
    val isDiscovering: Boolean = false,
    val pairedDevices: List<ClassicBluetoothDevice> = emptyList(),
    val discoveredDevices: List<ClassicBluetoothDevice> = emptyList(),
    val selectedDeviceAddress: String? = null,
    val selectedDeviceName: String? = null,
    val selectedDeviceBonded: Boolean = false,
    val selectedDeviceAuthorized: Boolean = false,
    val counters: ClassicCounters = ClassicCounters(),
    val lastStatusBanner: String = "Bluetooth Classic idle (hardware optional)",
    val lastErrorMessage: String? = null,
    val lastAttemptedAddress: String? = null,
    val lastAttemptedName: String? = null,
    val loopbackLastSummary: String? = null,
    val verificationReport: RfcommVerificationReport? = null
)
