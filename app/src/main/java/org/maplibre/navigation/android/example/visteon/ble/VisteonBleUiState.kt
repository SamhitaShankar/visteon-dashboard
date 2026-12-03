package org.maplibre.navigation.android.example.visteon.ble

/**
 * Physical BLE GATT connection lifecycle states.
 * Loopback tests NEVER transition this state into CONNECTED or READY.
 */
enum class BleConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    READY,
    RECONNECTING,
    ERROR
}

data class BleScanDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val hasVisteonService: Boolean,
    val isAuthorized: Boolean,
    val lastSeenMs: Long,
    val isBonded: Boolean = false
)

data class BleCounters(
    val txMessages: Long = 0L,
    val txPackets: Long = 0L,
    val rxCommands: Long = 0L,
    val rxPackets: Long = 0L,
    val txErrors: Long = 0L,
    val rxMalformedOrRejected: Long = 0L,
    val duplicateOrUnauthorizedDropped: Long = 0L,
    val reconnectCount: Long = 0L,
    val loopbackRuns: Long = 0L,
    val queueDepth: Int = 0,
    val droppedOrShedOperations: Long = 0L
)

data class VisteonBleUiState(
    val connectionState: BleConnectionState = BleConnectionState.DISCONNECTED,
    val isScanning: Boolean = false,
    val isBluetoothAdapterAvailable: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val hasBlePermissions: Boolean = false,
    val connectedDeviceAddress: String? = null,
    val connectedDeviceName: String? = null,
    val deviceInfo: BleDeviceInfoPayload? = null,
    val negotiatedMtu: Int = VisteonBleConstants.DEFAULT_MTU,
    val attPayloadSize: Int = VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES,
    val scanResults: List<BleScanDevice> = emptyList(),
    val bondedDevices: List<BleScanDevice> = emptyList(),
    val authorizedAddresses: Set<String> = emptySet(),
    val counters: BleCounters = BleCounters(),
    val latestOutgoingTelemetryJson: String? = null,
    val latestOutgoingPacketCount: Int = 0,
    val lastStatusBanner: String = "BLE idle (hardware optional)",
    val lastErrorMessage: String? = null,
    val lastAttemptedAddress: String? = null,
    val lastAttemptedName: String? = null,
    val commandLogs: List<String> = emptyList(),
    val diagnosticLogs: List<String> = emptyList(),
    val loopbackLastSummary: String? = null,
    val protocolVerificationReport: BleDualMtuVerificationReport? = null,
    val liveTelemetryInspectionEnabled: Boolean = org.maplibre.navigation.android.example.BuildConfig.DEBUG
)
