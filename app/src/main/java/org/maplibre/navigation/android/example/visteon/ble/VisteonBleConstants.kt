package org.maplibre.navigation.android.example.visteon.ble

import java.util.UUID

/**
 * Central BLE UUIDs, MTU parameters, framing bounds, and timing constants
 * shared across Android Central client and future ESP32 Peripheral firmware.
 */
object VisteonBleConstants {
    const val PROTOCOL_VERSION: Int = 1

    // Custom 128-bit UUIDs ("VISTEONBLE" ASCII suffix)
    val SERVICE_UUID: UUID = UUID.fromString("7a540001-5649-5354-454f-4e424c450001")
    val CHAR_TELEMETRY_WRITE_UUID: UUID = UUID.fromString("7a540002-5649-5354-454f-4e424c450001")
    val CHAR_COMMAND_NOTIFY_UUID: UUID = UUID.fromString("7a540003-5649-5354-454f-4e424c450001")
    val CHAR_COMMAND_RESULT_WRITE_UUID: UUID = UUID.fromString("7a540004-5649-5354-454f-4e424c450001")
    val CHAR_DEVICE_INFO_READ_UUID: UUID = UUID.fromString("7a540005-5649-5354-454f-4e424c450001")

    // Standard Client Characteristic Configuration Descriptor (CCCD)
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // ATT & MTU sizing
    const val DEFAULT_MTU: Int = 23
    const val TARGET_MTU: Int = 247
    const val ATT_OVERHEAD_BYTES: Int = 3
    const val MIN_ATT_PAYLOAD_BYTES: Int = 20
    const val MAX_ATT_PAYLOAD_BYTES: Int = 512

    // 6-byte binary header: [version:1][msgIdBE:2][chunkIdx:1][chunkCount:1][flags:1]
    const val FRAME_HEADER_BYTES: Int = 6
    const val FRAME_FLAG_START: Int = 0x01
    const val FRAME_FLAG_END: Int = 0x02

    // Bounded protocol & buffer limits (sized for ESP32 DevKit SRAM safety)
    const val MAX_MESSAGE_BYTES: Int = 1024
    const val MAX_CHUNKS: Int = 128
    const val MAX_INFLIGHT_ASSEMBLIES: Int = 4
    const val DUPLICATE_MSG_WINDOW: Int = 64
    const val DUPLICATE_CMD_WINDOW: Int = 64
    const val REASSEMBLY_TIMEOUT_MS: Long = 5000L

    // Scan, queue, telemetry coalescing, & reconnection limits
    const val SCAN_TIMEOUT_MS: Long = 12_000L
    const val GATT_OP_TIMEOUT_MS: Long = 5_000L
    const val GATT_PAIRING_CCCD_TIMEOUT_MS: Long = 30_000L + GATT_OP_TIMEOUT_MS
    const val MAX_GATT_QUEUE_SIZE: Int = 256
    const val TELEMETRY_MIN_INTERVAL_MS: Long = 250L
    const val MAX_RECONNECT_ATTEMPTS: Int = 3
    const val RECONNECT_BASE_DELAY_MS: Long = 2_000L
    const val MAX_DIAGNOSTIC_LOG_ENTRIES: Int = 60
}
