package org.maplibre.navigation.android.example.visteon.ble

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Versioned message type identifiers for the Visteon ESP32 BLE protocol.
 */
object BleMessageType {
    const val NAV_STATE = "nav_state"
    const val COMMAND = "cmd"
    const val COMMAND_RESULT = "cmd_res"
    const val DEVICE_INFO = "dev_info"

    // Reserved for future Day 4+ phases (schema placeholder only; not implemented in Day 3)
    const val MEDIA_STATE_RESERVED = "media_state"
    const val CALL_STATE_RESERVED = "call_state"
    const val MEDIA_CMD_RESERVED = "media_cmd"
    const val CALL_CMD_RESERVED = "call_cmd"
}

/**
 * Supported & reserved ESP32 -> Phone command names.
 */
object BleCommandName {
    const val PING = "PING"
    const val GET_NAV = "GET_NAV"
    const val MUTE_NAV = "MUTE_NAV"
    const val UNMUTE_NAV = "UNMUTE_NAV"
    const val STOP_NAV = "STOP_NAV"

    // Reserved future music & call commands
    val RESERVED_MEDIA_COMMANDS = setOf("MEDIA_PLAY", "MEDIA_PAUSE", "MEDIA_NEXT", "MEDIA_PREV")
    val RESERVED_CALL_COMMANDS = setOf("CALL_ANSWER", "CALL_DECLINE", "CALL_END")
}

object BleStatusCode {
    const val OK = "OK"
    const val INVALID_STATE = "INVALID_STATE"
    const val UNSUPPORTED_COMMAND = "UNSUPPORTED_COMMAND"
    const val UNKNOWN_COMMAND = "UNKNOWN_COMMAND"
    const val DUPLICATE_COMMAND = "DUPLICATE_COMMAND"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val MALFORMED_REQUEST = "MALFORMED_REQUEST"
}

@Serializable
data class BleLanePayload(
    @SerialName("ind") val indications: List<String> = emptyList(),
    @SerialName("valid") val valid: Boolean? = null,
    @SerialName("act") val active: Boolean? = null,
    @SerialName("v_ind") val validIndication: String? = null
)

@Serializable
data class BleNavTelemetryPayload(
    @SerialName("act") val isNavigating: Boolean,
    @SerialName("sim") val isSimulated: Boolean,
    @SerialName("dst") val destinationName: String? = null,
    @SerialName("dlat") val destinationLatitude: Double? = null,
    @SerialName("dlon") val destinationLongitude: Double? = null,
    @SerialName("mt") val maneuverType: String? = null,
    @SerialName("mm") val maneuverModifier: String? = null,
    @SerialName("rext") val roundaboutExitNumber: Int? = null,
    @SerialName("lanes") val laneGuidance: List<BleLanePayload>? = null,
    @SerialName("rd") val currentStreetName: String? = null,
    @SerialName("ins") val instructionText: String? = null,
    @SerialName("rrt") val isRerouting: Boolean = false,
    @SerialName("arr") val hasArrived: Boolean = false,
    @SerialName("mute") val isVoiceMuted: Boolean? = null,
    @SerialName("sdist_m") val stepDistanceRemainingMeters: Double? = null,
    @SerialName("sdist_txt") val formattedStepDistance: String? = null,
    @SerialName("rdist_m") val routeDistanceRemainingMeters: Double? = null,
    @SerialName("rdist_txt") val formattedRouteDistance: String? = null,
    @SerialName("rdur_s") val routeDurationRemainingSeconds: Double? = null,
    @SerialName("rdur_txt") val formattedRouteDuration: String? = null,
    @SerialName("eta_ms") val estimatedArrivalTimestampMs: Long? = null,
    @SerialName("eta_txt") val formattedEta: String? = null,
    @SerialName("lat") val currentLatitude: Double? = null,
    @SerialName("lon") val currentLongitude: Double? = null,
    @SerialName("brg") val currentBearing: Float? = null,
    @SerialName("spd_kmh") val currentSpeedKmh: Float? = null,
    @SerialName("ts_ms") val timestampMs: Long
)

@Serializable
data class BleCommandPayload(
    @SerialName("cmd") val command: String,
    @SerialName("args") val args: Map<String, String> = emptyMap()
)

@Serializable
data class BleCommandResultPayload(
    @SerialName("req_id") val requestId: Int,
    @SerialName("cmd") val command: String,
    @SerialName("ok") val ok: Boolean,
    @SerialName("code") val code: String,
    @SerialName("msg") val message: String,
    @SerialName("nav") val navState: BleNavTelemetryPayload? = null,
    @SerialName("data") val data: Map<String, String> = emptyMap()
)

@Serializable
data class BleDeviceInfoPayload(
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("model") val model: String? = null,
    @SerialName("fw") val firmwareVersion: String? = null,
    @SerialName("max_mtu") val maxMtu: Int? = null,
    @SerialName("max_msg") val maxMessageBytes: Int? = null,
    @SerialName("caps") val capabilities: List<String> = emptyList()
)

/**
 * Reserved schema placeholder for future media integration. Not actively transmitted in Day 3.
 */
@Serializable
data class BleReservedMediaPayload(
    @SerialName("title") val title: String? = null,
    @SerialName("artist") val artist: String? = null,
    @SerialName("playing") val playing: Boolean = false
)

/**
 * Reserved schema placeholder for future call integration. Not actively transmitted in Day 3.
 */
@Serializable
data class BleReservedCallPayload(
    @SerialName("state") val callState: String? = null,
    @SerialName("caller") val callerLabel: String? = null
)

@Serializable
data class BleNavEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.NAV_STATE,
    @SerialName("p") val payload: BleNavTelemetryPayload
)

@Serializable
data class BleCommandEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.COMMAND,
    @SerialName("p") val payload: BleCommandPayload
)

@Serializable
data class BleCommandResultEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.COMMAND_RESULT,
    @SerialName("p") val payload: BleCommandResultPayload
)

@Serializable
data class BleDeviceInfoEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int = 1,
    @SerialName("t") val type: String = BleMessageType.DEVICE_INFO,
    @SerialName("p") val payload: BleDeviceInfoPayload
)

@Serializable
data class BleGenericHeader(
    @SerialName("v") val version: Int,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String
)
