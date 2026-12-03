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

    // Day 4 Media & Bounded Artwork Transfer types
    const val MEDIA_STATE = "media_state"
    const val ARTWORK_META = "artwork_meta"
    const val ARTWORK_CHUNK = "artwork_chunk"
    const val ARTWORK_END = "artwork_end"

    // Day 5A Notification & Call Alert types
    const val NOTIF_EVENT = "notif_event"
    const val NOTIF_STATE = "notif_state"

    // Raspberry Pi -> Android 2-channel ADC telemetry (Channel 1: Battery, Channel 2: Fuel)
    const val ANALOG_TELEMETRY = "analog_telemetry"

    // Backward-compatible alias + reserved call command types
    const val MEDIA_STATE_RESERVED = MEDIA_STATE
    const val CALL_STATE_RESERVED = NOTIF_STATE
    const val MEDIA_CMD_RESERVED = "media_cmd"
    const val CALL_CMD_RESERVED = "call_cmd"
}

/**
 * Supported & reserved Dashboard -> Phone command names.
 */
object BleCommandName {
    const val PING = "PING"
    const val GET_NAV = "GET_NAV"
    const val MUTE_NAV = "MUTE_NAV"
    const val UNMUTE_NAV = "UNMUTE_NAV"
    const val STOP_NAV = "STOP_NAV"

    // Day 4 Media commands
    const val MEDIA_PLAY = "MEDIA_PLAY"
    const val MEDIA_PAUSE = "MEDIA_PAUSE"
    const val MEDIA_NEXT = "MEDIA_NEXT"
    const val MEDIA_PREV = "MEDIA_PREV"
    const val MEDIA_SEEK = "MEDIA_SEEK"
    const val MEDIA_GET_STATE = "MEDIA_GET_STATE"
    const val MEDIA_VOLUME_UP = "MEDIA_VOLUME_UP"
    const val MEDIA_VOLUME_DOWN = "MEDIA_VOLUME_DOWN"
    const val MEDIA_SET_VOLUME = "MEDIA_SET_VOLUME"

    // Reserved future call commands
    val RESERVED_MEDIA_COMMANDS: Set<String> = emptySet()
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
    @SerialName("media") val mediaState: BleMediaStatePayload? = null,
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

@Serializable
data class BleMediaActionsPayload(
    @SerialName("play") val canPlay: Boolean = false,
    @SerialName("pause") val canPause: Boolean = false,
    @SerialName("next") val canNext: Boolean = false,
    @SerialName("prev") val canPrevious: Boolean = false,
    @SerialName("seek") val canSeek: Boolean = false
)

@Serializable
data class BleMediaStatePayload(
    @SerialName("perm") val hasNotificationAccess: Boolean,
    @SerialName("act") val isSessionActive: Boolean,
    @SerialName("pkg") val sourcePackage: String? = null,
    @SerialName("app") val appName: String? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("artist") val artist: String? = null,
    @SerialName("album") val album: String? = null,
    @SerialName("state") val playbackState: String,
    @SerialName("pos_ms") val positionMs: Long? = null,
    @SerialName("dur_ms") val durationMs: Long? = null,
    @SerialName("spd") val playbackSpeed: Float? = null,
    @SerialName("pos_ts") val positionTimestampMs: Long? = null,
    @SerialName("acts") val supportedActions: BleMediaActionsPayload = BleMediaActionsPayload(),
    @SerialName("vol") val currentVolume: Int = 0,
    @SerialName("max_vol") val maxVolume: Int = 0,
    @SerialName("art") val artworkAvailable: Boolean = false,
    @SerialName("art_id") val artworkId: String? = null,
    @SerialName("ts_ms") val timestampMs: Long
)

@Serializable
data class BleArtworkMetaPayload(
    @SerialName("art_id") val artworkId: String,
    @SerialName("mime") val mimeType: String,
    @SerialName("bytes") val totalBytes: Int,
    @SerialName("w") val width: Int,
    @SerialName("h") val height: Int,
    @SerialName("chunks") val totalChunks: Int,
    @SerialName("chunk_bytes") val maxChunkBytes: Int,
    @SerialName("sha256") val sha256Full: String
)

@Serializable
data class BleArtworkChunkPayload(
    @SerialName("art_id") val artworkId: String,
    @SerialName("seq") val sequence: Int,
    @SerialName("tot") val totalChunks: Int,
    @SerialName("d") val dataBase64: String
)

@Serializable
data class BleArtworkEndPayload(
    @SerialName("art_id") val artworkId: String,
    @SerialName("status") val status: String,
    @SerialName("chunks_sent") val chunksSent: Int
)

@Serializable
data class BleMediaEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.MEDIA_STATE,
    @SerialName("p") val payload: BleMediaStatePayload
)

@Serializable
data class BleArtworkMetaEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.ARTWORK_META,
    @SerialName("p") val payload: BleArtworkMetaPayload
)

@Serializable
data class BleArtworkChunkEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.ARTWORK_CHUNK,
    @SerialName("p") val payload: BleArtworkChunkPayload
)

@Serializable
data class BleArtworkEndEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.ARTWORK_END,
    @SerialName("p") val payload: BleArtworkEndPayload
)

@Serializable
data class BleNotificationEventPayload(
    @SerialName("eid") val eventId: String,
    @SerialName("op") val operation: String,
    @SerialName("type") val eventType: String,
    @SerialName("prio") val priority: String,
    @SerialName("cat") val appCategory: String,
    @SerialName("pkg") val packageName: String,
    @SerialName("app") val appName: String,
    @SerialName("sender") val sender: String? = null,
    @SerialName("preview") val preview: String? = null,
    @SerialName("grp") val groupName: String? = null,
    @SerialName("call_state") val callState: String? = null,
    @SerialName("snd") val soundMode: String,
    @SerialName("priv") val privacyMode: String,
    @SerialName("sim") val isSimulated: Boolean = false,
    @SerialName("ts_ms") val timestampMs: Long,
    @SerialName("exp_ms") val expiresAtMs: Long? = null,
    @SerialName("ttl_ms") val remainingTtlMs: Long? = null
)

@Serializable
data class BleNotificationStatePayload(
    @SerialName("perm") val hasNotificationAccess: Boolean,
    @SerialName("dnd") val isPhoneSilentOrDnd: Boolean = false,
    @SerialName("snd") val soundMode: String,
    @SerialName("priv") val privacyMode: String,
    @SerialName("call") val activeCall: BleNotificationEventPayload? = null,
    @SerialName("msg") val activeMessage: BleNotificationEventPayload? = null,
    @SerialName("ts_ms") val timestampMs: Long
)

@Serializable
data class BleNotificationEventEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.NOTIF_EVENT,
    @SerialName("p") val payload: BleNotificationEventPayload
)

@Serializable
data class BleNotificationStateEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.NOTIF_STATE,
    @SerialName("p") val payload: BleNotificationStatePayload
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
data class BleAnalogTelemetryPayload(
    @SerialName("adc_max") val adcMaxCount: Int? = null,
    @SerialName("vref") val vRefVolts: Double? = null,
    @SerialName("ch1_raw") val ch1RawAdc: Int? = null,
    @SerialName("ch1_v") val ch1AdcVolts: Double? = null,
    @SerialName("batt_v") val batteryVolts: Double? = null,
    @SerialName("ch2_raw") val ch2RawAdc: Int? = null,
    @SerialName("ch2_v") val ch2AdcVolts: Double? = null,
    @SerialName("ts_ms") val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class BleAnalogTelemetryEnvelope(
    @SerialName("v") val version: Int = VisteonBleConstants.PROTOCOL_VERSION,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String = BleMessageType.ANALOG_TELEMETRY,
    @SerialName("p") val payload: BleAnalogTelemetryPayload
)

@Serializable
data class BleGenericHeader(
    @SerialName("v") val version: Int,
    @SerialName("id") val messageId: Int,
    @SerialName("t") val type: String
)
