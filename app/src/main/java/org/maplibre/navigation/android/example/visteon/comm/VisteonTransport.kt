package org.maplibre.navigation.android.example.visteon.comm

import android.content.Context
import org.maplibre.navigation.android.example.visteon.ble.BleCommandResultPayload

enum class VisteonTransportType(val displayName: String) {
    BLUETOOTH_CLASSIC_RFCOMM("Bluetooth Classic (Primary)"),
    BLE_GATT("BLE GATT (Alt)")
}

enum class DashboardConnectionState {
    DISCONNECTED,
    DISCOVERING,
    PAIRING,
    CONNECTING,
    DISCOVERING_SERVICES,
    READY,
    RECONNECTING,
    ERROR
}

interface VisteonTransportCallbacks {
    fun onTransportReady(transport: VisteonTransportType, deviceName: String)
    fun onTransportDisconnected(transport: VisteonTransportType, reason: String)
    fun onInboundCommandPayload(
        transport: VisteonTransportType,
        rawJsonPayload: ByteArray,
        isAuthorizedSource: Boolean,
        sourceAddress: String?
    ): BleCommandResultPayload
    fun onDiagnosticEvent(source: String, message: String)
    fun onCommandLog(source: String, entry: String)
}

interface VisteonDashboardTransport {
    val transportType: VisteonTransportType
    val isReady: Boolean
    fun maxArtworkRawChunkBytes(): Int
    fun maxRouteRawChunkBytes(): Int
    fun init(context: Context, callbacks: VisteonTransportCallbacks)
    fun refreshEnvironmentStatus()
    fun onBluetoothAdapterStateChanged(state: Int)
    fun sendTelemetryFrame(messageId: Int, jsonBytes: ByteArray): Boolean
    fun sendMediaStateFrame(messageId: Int, jsonBytes: ByteArray): Boolean
    fun sendNotificationFrame(messageId: Int, jsonBytes: ByteArray): Boolean
    fun sendArtworkFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean
    fun sendRouteFrame(messageId: Int, jsonBytes: ByteArray, onComplete: (Boolean) -> Unit): Boolean
    fun sendDeviceInfoFrame(messageId: Int, jsonBytes: ByteArray): Boolean = false
    fun sendCommandResultFrame(messageId: Int, resultJsonBytes: ByteArray, requestId: Int): Boolean
    fun disconnect(manual: Boolean)
    fun release()
}
