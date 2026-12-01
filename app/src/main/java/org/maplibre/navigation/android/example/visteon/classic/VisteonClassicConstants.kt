package org.maplibre.navigation.android.example.visteon.classic

import java.util.UUID

/**
 * Constants and bounds for the Visteon Bluetooth Classic RFCOMM link
 * targeting Raspberry Pi 4 Model B running BlueZ.
 */
object VisteonClassicConstants {
    // Dedicated custom 128-bit UUID — not standard SPP 00001101
    val RFCOMM_SERVICE_UUID: UUID = UUID.fromString("7a541001-5649-5354-454f-4e5246430001")
    const val RFCOMM_SERVICE_NAME: String = "VisteonDashboardRFCOMM"

    // Wire framing: 4-byte unsigned big-endian uint32 payload length + UTF-8 JSON bytes
    const val LENGTH_PREFIX_BYTES: Int = 4
    const val MAX_FRAME_PAYLOAD_BYTES: Int = 4096
    const val READ_BUFFER_BYTES: Int = 4096

    // Write queue & reconnection bounds
    const val MAX_WRITE_QUEUE_SIZE: Int = 32
    const val TELEMETRY_MIN_INTERVAL_MS: Long = 250L
    const val MAX_RECONNECT_ATTEMPTS: Int = 3
    const val RECONNECT_BASE_DELAY_MS: Long = 2_000L
}
