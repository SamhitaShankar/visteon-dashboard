package org.maplibre.navigation.android.example.visteon.ble

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.maplibre.navigation.android.example.visteon.location.VehicleTelemetryState
import org.maplibre.navigation.android.example.visteon.media.MediaPlaybackState
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState
import org.maplibre.navigation.android.example.visteon.notifications.NotificationPrivacyFilter
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationEvent
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationPreferences
import org.maplibre.navigation.android.example.visteon.notifications.VisteonNotificationState
import kotlin.math.ceil

/**
 * Encodes/decodes versioned UTF-8 JSON payloads and converts [VisteonNavigationState]
 * without altering raw metric units or fabricating missing nullable fields.
 */
object BleProtocolCodec {

    val json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
    }

    fun toNavTelemetryPayload(
        state: VisteonNavigationState,
        vehicle: VehicleTelemetryState? = null
    ): BleNavTelemetryPayload {
        val mappedLanes = state.laneGuidance?.map { lane ->
            BleLanePayload(
                indications = lane.indications,
                valid = lane.valid,
                active = lane.active,
                validIndication = lane.validIndication
            )
        }
        val activeVehicle = vehicle?.takeIf { it.isLocationValid }
        val resolvedSpeedMps = activeVehicle?.speedMps ?: state.currentSpeedKmh?.div(3.6f)
        val resolvedSpeedKmh = activeVehicle?.speedKmh ?: state.currentSpeedKmh
        return BleNavTelemetryPayload(
            isNavigating = state.isNavigating,
            isSimulated = state.isSimulated,
            sessionId = state.sessionId,
            routeId = state.routeId,
            routeRevision = state.routeRevision.takeIf { it > 0 },
            destinationName = state.destinationName,
            destinationLatitude = state.destinationLatitude,
            destinationLongitude = state.destinationLongitude,
            maneuverId = state.maneuverId,
            maneuverType = state.maneuverTypeRaw ?: state.maneuverType?.text,
            maneuverModifier = state.maneuverModifierRaw ?: state.maneuverModifier?.text,
            roundaboutExitNumber = state.roundaboutExitNumber,
            laneGuidance = mappedLanes,
            currentStreetName = state.upcomingStreetName,
            instructionText = state.instructionText,
            isRerouting = state.isRerouting,
            hasArrived = state.hasArrived,
            isVoiceMuted = state.isVoiceMuted,
            stepDistanceRemainingMeters = state.stepDistanceRemainingMeters,
            formattedStepDistance = state.formattedStepDistance,
            routeTotalDistanceMeters = state.routeTotalDistanceMeters,
            routeDistanceTraveledMeters = state.routeDistanceTraveledMeters,
            routeProgressFraction = state.routeProgressFraction,
            routeDistanceRemainingMeters = state.routeDistanceRemainingMeters,
            formattedRouteDistance = state.formattedRouteDistance,
            routeDurationRemainingSeconds = state.routeDurationRemainingSeconds,
            formattedRouteDuration = state.formattedRouteDuration,
            estimatedArrivalTimestampMs = state.estimatedArrivalTimestampMs,
            formattedEta = state.formattedEstimatedArrivalTime,
            currentLatitude = activeVehicle?.latitude ?: state.currentLatitude,
            currentLongitude = activeVehicle?.longitude ?: state.currentLongitude,
            currentBearing = activeVehicle?.bearingDegrees ?: state.currentBearing,
            currentSpeedKmh = resolvedSpeedKmh,
            currentSpeedMps = resolvedSpeedMps,
            longitudinalAccelerationMps2 = activeVehicle?.longitudinalAccelerationMps2,
            horizontalAccuracyMeters = activeVehicle?.horizontalAccuracyMeters,
            locationSource = vehicle?.locationSource?.wireValue,
            isMoving = vehicle?.isMoving,
            locationStatus = vehicle?.status?.wireValue,
            fixTimestampMs = activeVehicle?.fixTimestampMs,
            speedLimitKmh = state.speedLimitKmh ?: vehicle?.speedLimitKmh,
            speedLimitSource = (if (state.speedLimitSource.wireValue != "UNKNOWN") state.speedLimitSource else vehicle?.speedLimitSource ?: state.speedLimitSource).wireValue,
            isSpeedLimitValid = if (state.speedLimitKmh != null) state.isSpeedLimitValid else vehicle?.isSpeedLimitValid,
            timestampMs = state.timestampMs
        )
    }

    /**
     * Fingerprint excluding volatile timestampMs so identical telemetry states are coalesced.
     */
    fun changeSignature(state: VisteonNavigationState): String {
        val roundedStep = state.stepDistanceRemainingMeters?.let { Math.round(it * 10.0) }
        val roundedRoute = state.routeDistanceRemainingMeters?.let { Math.round(it) }
        val roundedTraveled = state.routeDistanceTraveledMeters?.let { Math.round(it) }
        val roundedDur = state.routeDurationRemainingSeconds?.let { Math.round(it) }
        return listOf(
            state.isNavigating,
            state.isSimulated,
            state.sessionId,
            state.routeId,
            state.routeRevision,
            state.destinationName,
            state.maneuverId,
            state.maneuverTypeRaw ?: state.maneuverType?.text,
            state.maneuverModifierRaw ?: state.maneuverModifier?.text,
            state.roundaboutExitNumber,
            state.laneGuidance,
            state.upcomingStreetName,
            state.instructionText,
            state.isRerouting,
            state.hasArrived,
            state.isVoiceMuted,
            roundedStep,
            roundedTraveled,
            roundedRoute,
            roundedDur,
            state.formattedEstimatedArrivalTime,
            state.currentLatitude?.let { Math.round(it * 100000.0) },
            state.currentLongitude?.let { Math.round(it * 100000.0) },
            state.currentBearing?.let { Math.round(it) },
            state.currentSpeedKmh?.let { Math.round(it * 10f) },
            state.speedLimitKmh?.let { Math.round(it) },
            state.speedLimitSource.wireValue,
            state.isSpeedLimitValid
        ).joinToString("|")
    }

    fun encodeNavStateEnvelope(
        messageId: Int,
        state: VisteonNavigationState,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES,
        vehicle: VehicleTelemetryState? = null
    ): ByteArray {
        val envelope = BleNavEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.NAV_STATE,
            payload = toNavTelemetryPayload(state, vehicle)
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun toVehicleTelemetryPayload(state: VehicleTelemetryState): BleVehicleTelemetryPayload {
        return BleVehicleTelemetryPayload(
            trackingMode = state.trackingMode.wireValue,
            status = state.status.wireValue,
            locationSource = state.locationSource.wireValue,
            hasLocationPermission = state.hasLocationPermission,
            isGpsAvailable = state.isGpsAvailable,
            isLocationValid = state.isLocationValid,
            isLocationFresh = state.isLocationFresh,
            isMoving = state.isMoving,
            isNavigating = state.isNavigating,
            sessionId = state.sessionId,
            routeId = state.routeId,
            routeRevision = state.routeRevision.takeIf { it > 0 },
            routeTotalDistanceMeters = state.routeTotalDistanceMeters,
            routeDistanceTraveledMeters = state.routeDistanceTraveledMeters,
            routeDistanceRemainingMeters = state.routeDistanceRemainingMeters,
            routeProgressFraction = state.routeProgressFraction,
            latitude = state.latitude,
            longitude = state.longitude,
            speedMps = state.speedMps,
            speedKmh = state.speedKmh,
            longitudinalAccelerationMps2 = state.longitudinalAccelerationMps2,
            bearingDegrees = state.bearingDegrees,
            horizontalAccuracyMeters = state.horizontalAccuracyMeters,
            speedAccuracyMps = state.speedAccuracyMps,
            bearingAccuracyDegrees = state.bearingAccuracyDegrees,
            fixTimestampMs = state.fixTimestampMs,
            sampleAgeMs = state.sampleAgeMs,
            speedLimitKmh = state.speedLimitKmh,
            speedLimitSource = state.speedLimitSource.wireValue,
            isSpeedLimitValid = state.isSpeedLimitValid,
            updateTimestampMs = state.updateTimestampMs
        )
    }

    fun vehicleChangeSignature(state: VehicleTelemetryState): String {
        return listOf(
            state.trackingMode.name,
            state.status.name,
            state.locationSource.name,
            state.hasLocationPermission,
            state.isGpsAvailable,
            state.isLocationValid,
            state.isLocationFresh,
            state.isMoving,
            state.isNavigating,
            state.sessionId,
            state.routeId,
            state.routeRevision,
            state.latitude?.let { Math.round(it * 1_000_000.0) },
            state.longitude?.let { Math.round(it * 1_000_000.0) },
            state.speedMps?.let { Math.round(it * 10f) },
            state.longitudinalAccelerationMps2?.let { Math.round(it * 10f) },
            state.bearingDegrees?.let { Math.round(it) },
            state.horizontalAccuracyMeters?.let { Math.round(it) },
            state.speedLimitKmh?.let { Math.round(it) },
            state.speedLimitSource.wireValue,
            state.isSpeedLimitValid
        ).joinToString("|")
    }

    fun encodeVehicleStateEnvelope(
        messageId: Int,
        state: VehicleTelemetryState,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleVehicleTelemetryEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.VEHICLE_STATE,
            payload = toVehicleTelemetryPayload(state)
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeDeviceInfoEnvelope(
        messageId: Int,
        payload: BleDeviceInfoPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleDeviceInfoEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.DEVICE_INFO,
            payload = payload
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun buildAndroidCapabilitiesPayload(
        deviceId: String? = null,
        model: String = "VisteonAndroidHost",
        firmwareVersion: String = "6C.4",
        activeTransport: String? = null,
        maxMtu: Int? = null,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES,
        maxRfcommMessageBytes: Int = 4096,
        maxArtworkBytes: Int = 24 * 1024,
        maxRouteRawChunkBytes: Int = 450,
        maxArtworkRawChunkBytes: Int = 450,
        availability: BleAvailabilityPayload = BleAvailabilityPayload(),
        timestampMs: Long = System.currentTimeMillis()
    ): BleDeviceInfoPayload {
        return BleDeviceInfoPayload(
            deviceId = deviceId,
            model = model,
            firmwareVersion = firmwareVersion,
            protocolVersion = VisteonBleConstants.PROTOCOL_VERSION,
            activeTransport = activeTransport,
            maxMtu = maxMtu,
            maxMessageBytes = maxMessageBytes,
            maxRfcommMessageBytes = maxRfcommMessageBytes,
            maxArtworkBytes = maxArtworkBytes,
            maxRouteRawChunkBytes = maxRouteRawChunkBytes,
            maxArtworkRawChunkBytes = maxArtworkRawChunkBytes,
            telemetryIntervalMs = VisteonBleConstants.TELEMETRY_MIN_INTERVAL_MS,
            capabilities = listOf(
                "nav",
                "route",
                "veh",
                "sim",
                "sim_scenarios",
                "media",
                "art",
                "notif",
                "call_alert"
            ),
            supportedMessageTypes = listOf(
                BleMessageType.DEVICE_INFO,
                BleMessageType.NAV_STATE,
                BleMessageType.VEHICLE_STATE,
                BleMessageType.ROUTE_META,
                BleMessageType.ROUTE_CHUNK,
                BleMessageType.ROUTE_END,
                BleMessageType.ROUTE_CLEAR,
                BleMessageType.MEDIA_STATE,
                BleMessageType.ARTWORK_META,
                BleMessageType.ARTWORK_CHUNK,
                BleMessageType.ARTWORK_END,
                BleMessageType.NOTIF_EVENT,
                BleMessageType.NOTIF_STATE,
                BleMessageType.COMMAND_RESULT
            ),
            supportedCommands = listOf(
                BleCommandName.PING,
                BleCommandName.GET_CAPABILITIES,
                BleCommandName.GET_SYNC,
                BleCommandName.GET_NAV,
                BleCommandName.GET_ROUTE,
                BleCommandName.GET_VEHICLE,
                BleCommandName.MUTE_NAV,
                BleCommandName.UNMUTE_NAV,
                BleCommandName.STOP_NAV,
                BleCommandName.MEDIA_PLAY,
                BleCommandName.MEDIA_PAUSE,
                BleCommandName.MEDIA_NEXT,
                BleCommandName.MEDIA_PREV,
                BleCommandName.MEDIA_SEEK,
                BleCommandName.MEDIA_GET_STATE,
                BleCommandName.MEDIA_VOLUME_UP,
                BleCommandName.MEDIA_VOLUME_DOWN,
                BleCommandName.MEDIA_SET_VOLUME
            ),
            reservedCommands = BleCommandName.RESERVED_CALL_COMMANDS.toList(),
            availability = availability,
            timestampMs = timestampMs
        )
    }

    fun encodeCommandEnvelope(
        messageId: Int,
        command: String,
        args: Map<String, String> = emptyMap(),
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleCommandEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.COMMAND,
            payload = BleCommandPayload(command = command, args = args)
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeCommandResultEnvelope(
        messageId: Int,
        result: BleCommandResultPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleCommandResultEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.COMMAND_RESULT,
            payload = result
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun toMediaStatePayload(state: VisteonMediaState): BleMediaStatePayload {
        return BleMediaStatePayload(
            hasNotificationAccess = state.hasNotificationAccess,
            isSessionActive = state.isSessionActive,
            sourcePackage = state.sourcePackage,
            appName = state.appName,
            title = state.title,
            artist = state.artist,
            album = state.album,
            playbackState = state.playbackState.name,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            playbackSpeed = state.playbackSpeed,
            positionTimestampMs = state.positionTimestampMs,
            supportedActions = BleMediaActionsPayload(
                canPlay = state.supportedActions.canPlay,
                canPause = state.supportedActions.canPause,
                canNext = state.supportedActions.canNext,
                canPrevious = state.supportedActions.canPrevious,
                canSeek = state.supportedActions.canSeek
            ),
            currentVolume = state.currentVolume,
            maxVolume = state.maxVolume,
            artworkAvailable = state.artworkAvailable,
            artworkId = state.artworkId,
            timestampMs = state.timestampMs
        )
    }

    /**
     * Coalesces volatile timestamps and linear playback clock progression:
     * When PLAYING at steady speed, (positionTimestampMs - positionMs) stays constant unless user seeks.
     */
    fun mediaChangeSignature(state: VisteonMediaState): String {
        val posAnchorKey = when {
            state.playbackState == MediaPlaybackState.PLAYING &&
                state.positionMs != null &&
                state.positionTimestampMs != null ->
                (state.positionTimestampMs - state.positionMs) / 1500L
            else -> state.positionMs
        }
        return listOf(
            state.hasNotificationAccess,
            state.isSessionActive,
            state.sourcePackage,
            state.title,
            state.artist,
            state.album,
            state.playbackState.name,
            posAnchorKey,
            state.durationMs,
            state.playbackSpeed,
            state.supportedActions,
            state.currentVolume,
            state.maxVolume,
            state.artworkAvailable,
            state.artworkId
        ).joinToString("|")
    }

    fun encodeMediaStateEnvelope(
        messageId: Int,
        state: VisteonMediaState,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleMediaEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.MEDIA_STATE,
            payload = toMediaStatePayload(state)
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeArtworkMetaEnvelope(
        messageId: Int,
        meta: BleArtworkMetaPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleArtworkMetaEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ARTWORK_META,
            payload = meta
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeArtworkChunkEnvelope(
        messageId: Int,
        chunk: BleArtworkChunkPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleArtworkChunkEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ARTWORK_CHUNK,
            payload = chunk
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeArtworkEndEnvelope(
        messageId: Int,
        end: BleArtworkEndPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleArtworkEndEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ARTWORK_END,
            payload = end
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeRouteMetaEnvelope(
        messageId: Int,
        meta: BleRouteMetaPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleRouteMetaEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ROUTE_META,
            payload = meta
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeRouteChunkEnvelope(
        messageId: Int,
        chunk: BleRouteChunkPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleRouteChunkEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ROUTE_CHUNK,
            payload = chunk
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeRouteEndEnvelope(
        messageId: Int,
        end: BleRouteEndPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleRouteEndEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ROUTE_END,
            payload = end
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun encodeRouteClearEnvelope(
        messageId: Int,
        clear: BleRouteClearPayload,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES
    ): ByteArray {
        val envelope = BleRouteClearEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.ROUTE_CLEAR,
            payload = clear
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun toNotificationEventPayload(
        event: VisteonNotificationEvent,
        op: String,
        prefs: VisteonNotificationPreferences,
        nowMs: Long = System.currentTimeMillis()
    ): BleNotificationEventPayload {
        val clean = NotificationPrivacyFilter.apply(event, prefs.privacyMode)
        val remainingTtl = clean.expiresAtMs?.let { (it - nowMs).coerceAtLeast(0L) }
        return BleNotificationEventPayload(
            eventId = clean.eventId,
            operation = op,
            eventType = clean.eventType.name,
            priority = clean.priority.name,
            appCategory = clean.appCategory.name,
            packageName = clean.packageName,
            appName = clean.appName,
            sender = clean.sender,
            preview = clean.preview,
            groupName = clean.groupName,
            callState = clean.callState,
            soundMode = prefs.soundMode.name,
            privacyMode = prefs.privacyMode.name,
            isSimulated = clean.isSimulated,
            timestampMs = clean.timestampMs,
            expiresAtMs = clean.expiresAtMs,
            remainingTtlMs = remainingTtl
        )
    }

    fun toNotificationStatePayload(
        state: VisteonNotificationState,
        nowMs: Long = System.currentTimeMillis()
    ): BleNotificationStatePayload {
        val validCall = state.activeCall?.takeUnless { it.isExpiredAt(nowMs) }
            ?.let { toNotificationEventPayload(it, "SYNC", state.preferences, nowMs) }
        val validMsg = state.activeMessage?.takeUnless { it.isExpiredAt(nowMs) }
            ?.let { toNotificationEventPayload(it, "SYNC", state.preferences, nowMs) }
        return BleNotificationStatePayload(
            hasNotificationAccess = state.hasNotificationAccess,
            isPhoneSilentOrDnd = state.isPhoneSilentOrDnd,
            soundMode = state.preferences.soundMode.name,
            privacyMode = state.preferences.privacyMode.name,
            activeCall = validCall,
            activeMessage = validMsg,
            timestampMs = nowMs
        )
    }

    fun encodeNotificationEventEnvelope(
        messageId: Int,
        event: VisteonNotificationEvent,
        op: String,
        prefs: VisteonNotificationPreferences,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES,
        nowMs: Long = System.currentTimeMillis()
    ): ByteArray {
        var payload = toNotificationEventPayload(event, op, prefs, nowMs)
        var encoded = json.encodeToString(
            BleNotificationEventEnvelope(
                version = VisteonBleConstants.PROTOCOL_VERSION,
                messageId = messageId,
                type = BleMessageType.NOTIF_EVENT,
                payload = payload
            )
        ).encodeToByteArray()

        // Gracefully shrink preview if multi-byte UTF-8 approaches transport limit
        var previewLimit = payload.preview?.length ?: 0
        while (encoded.size > maxMessageBytes && previewLimit > 0) {
            previewLimit = (previewLimit * 2) / 3
            val trimmed = payload.preview?.take(previewLimit)?.let { if (it.isEmpty()) null else "$it…" }
            payload = payload.copy(preview = trimmed)
            encoded = json.encodeToString(
                BleNotificationEventEnvelope(
                    version = VisteonBleConstants.PROTOCOL_VERSION,
                    messageId = messageId,
                    type = BleMessageType.NOTIF_EVENT,
                    payload = payload
                )
            ).encodeToByteArray()
        }
        require(encoded.size <= maxMessageBytes) {
            "Serialized notif_event (${encoded.size} B) exceeds max $maxMessageBytes B"
        }
        return encoded
    }

    fun encodeNotificationStateEnvelope(
        messageId: Int,
        state: VisteonNotificationState,
        maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES,
        nowMs: Long = System.currentTimeMillis()
    ): ByteArray {
        val payload = toNotificationStatePayload(state, nowMs)
        val envelope = BleNotificationStateEnvelope(
            version = VisteonBleConstants.PROTOCOL_VERSION,
            messageId = messageId,
            type = BleMessageType.NOTIF_STATE,
            payload = payload
        )
        return encodeBoundedJson(json.encodeToString(envelope), maxMessageBytes)
    }

    fun decodeHeader(bytes: ByteArray, maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES): Result<BleGenericHeader> {
        if (bytes.isEmpty() || bytes.size > maxMessageBytes) {
            return Result.failure(IllegalArgumentException("Payload size out of bounds: ${bytes.size}"))
        }
        return runCatching {
            val header = json.decodeFromString<BleGenericHeader>(bytes.decodeToString())
            require(header.version == VisteonBleConstants.PROTOCOL_VERSION) {
                "Unsupported protocol version: ${header.version}"
            }
            require(header.messageId > 0) {
                "Invalid messageId: ${header.messageId}"
            }
            require(header.type.isNotBlank()) {
                "Blank message type"
            }
            header
        }
    }

    fun decodeCommandEnvelope(bytes: ByteArray, maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES): Result<BleCommandEnvelope> {
        return runCatching {
            val header = decodeHeader(bytes, maxMessageBytes).getOrThrow()
            require(header.type == BleMessageType.COMMAND) {
                "Expected type '${BleMessageType.COMMAND}', got '${header.type}'"
            }
            json.decodeFromString<BleCommandEnvelope>(bytes.decodeToString())
        }
    }

    fun decodeCommandResultEnvelope(bytes: ByteArray, maxMessageBytes: Int = VisteonBleConstants.MAX_MESSAGE_BYTES): Result<BleCommandResultEnvelope> {
        return runCatching {
            val header = decodeHeader(bytes, maxMessageBytes).getOrThrow()
            require(header.type == BleMessageType.COMMAND_RESULT) {
                "Expected type '${BleMessageType.COMMAND_RESULT}', got '${header.type}'"
            }
            json.decodeFromString<BleCommandResultEnvelope>(bytes.decodeToString())
        }
    }

    fun decodeDeviceInfo(bytes: ByteArray): Result<BleDeviceInfoPayload> {
        if (bytes.isEmpty() || bytes.size > VisteonBleConstants.MAX_MESSAGE_BYTES) {
            return Result.failure(IllegalArgumentException("DeviceInfo size out of bounds: ${bytes.size}"))
        }
        return runCatching {
            val text = bytes.decodeToString()
            if (text.contains("\"t\"") && text.contains("\"dev_info\"")) {
                json.decodeFromString<BleDeviceInfoEnvelope>(text).payload
            } else {
                json.decodeFromString<BleDeviceInfoPayload>(text)
            }
        }
    }

    private fun encodeBoundedJson(jsonText: String, maxMessageBytes: Int): ByteArray {
        val bytes = jsonText.encodeToByteArray()
        require(bytes.size <= maxMessageBytes) {
            "Serialized message (${bytes.size} B) exceeds max $maxMessageBytes B"
        }
        return bytes
    }
}

/**
 * Fragments UTF-8 payloads into 6-byte binary-framed BLE packets fitted to the negotiated ATT payload.
 */
object BlePacketFramer {

    fun computeAttPayloadSize(negotiatedMtu: Int): Int {
        val clampedMtu = negotiatedMtu.coerceAtLeast(VisteonBleConstants.DEFAULT_MTU)
        return (clampedMtu - VisteonBleConstants.ATT_OVERHEAD_BYTES)
            .coerceIn(VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES, VisteonBleConstants.MAX_ATT_PAYLOAD_BYTES)
    }

    fun fragment(
        messageId: Int,
        payload: ByteArray,
        attPayloadSize: Int = VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES
    ): List<ByteArray> {
        require(messageId in 1..0xFFFF) { "messageId must be uint16 1..65535, got $messageId" }
        require(payload.isNotEmpty() && payload.size <= VisteonBleConstants.MAX_MESSAGE_BYTES) {
            "Payload size ${payload.size} out of bounds (1..${VisteonBleConstants.MAX_MESSAGE_BYTES})"
        }
        val effectiveAtt = attPayloadSize.coerceIn(
            VisteonBleConstants.MIN_ATT_PAYLOAD_BYTES,
            VisteonBleConstants.MAX_ATT_PAYLOAD_BYTES
        )
        val maxChunkData = effectiveAtt - VisteonBleConstants.FRAME_HEADER_BYTES
        require(maxChunkData > 0) { "ATT payload size too small for header" }

        val chunkCount = ceil(payload.size.toDouble() / maxChunkData).toInt()
        require(chunkCount in 1..VisteonBleConstants.MAX_CHUNKS) {
            "Chunk count $chunkCount exceeds limit ${VisteonBleConstants.MAX_CHUNKS}"
        }

        val packets = ArrayList<ByteArray>(chunkCount)
        var offset = 0
        for (chunkIndex in 0 until chunkCount) {
            val end = minOf(offset + maxChunkData, payload.size)
            val sliceLen = end - offset
            var flags = 0
            if (chunkIndex == 0) flags = flags or VisteonBleConstants.FRAME_FLAG_START
            if (chunkIndex == chunkCount - 1) flags = flags or VisteonBleConstants.FRAME_FLAG_END

            val packet = ByteArray(VisteonBleConstants.FRAME_HEADER_BYTES + sliceLen)
            packet[0] = VisteonBleConstants.PROTOCOL_VERSION.toByte()
            packet[1] = ((messageId ushr 8) and 0xFF).toByte()
            packet[2] = (messageId and 0xFF).toByte()
            packet[3] = chunkIndex.toByte()
            packet[4] = chunkCount.toByte()
            packet[5] = flags.toByte()
            payload.copyInto(packet, destinationOffset = VisteonBleConstants.FRAME_HEADER_BYTES, startIndex = offset, endIndex = end)
            packets.add(packet)
            offset = end
        }
        return packets
    }
}

/**
 * Bounded, timeout-guarded packet reassembler supporting out-of-bounds, incomplete,
 * malformed, and duplicate/stale frame rejection.
 */
class BlePacketReassembler(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    sealed class ReassemblyResult {
        data class Complete(val messageId: Int, val payload: ByteArray) : ReassemblyResult()
        object Pending : ReassemblyResult()
        data class Rejected(val reason: String) : ReassemblyResult()
    }

    private class PendingMessage(
        val chunkCount: Int,
        val createdAtMs: Long,
        val chunks: Array<ByteArray?> = arrayOfNulls(chunkCount)
    ) {
        var receivedCount: Int = 0
        var totalBytes: Int = 0
    }

    private val pending = LinkedHashMap<Int, PendingMessage>()
    private val completedIds = ArrayDeque<Int>()

    @Synchronized
    fun onPacketReceived(packet: ByteArray): ReassemblyResult {
        val now = clockMs()
        pruneExpired(now)

        if (packet.size <= VisteonBleConstants.FRAME_HEADER_BYTES) {
            return ReassemblyResult.Rejected("Packet too short (${packet.size} B)")
        }

        val version = packet[0].toInt() and 0xFF
        if (version != VisteonBleConstants.PROTOCOL_VERSION) {
            return ReassemblyResult.Rejected("Unsupported frame version $version")
        }

        val messageId = ((packet[1].toInt() and 0xFF) shl 8) or (packet[2].toInt() and 0xFF)
        if (messageId == 0) {
            return ReassemblyResult.Rejected("Invalid messageId=0")
        }

        val chunkIndex = packet[3].toInt() and 0xFF
        val chunkCount = packet[4].toInt() and 0xFF
        val flags = packet[5].toInt() and 0xFF

        if (chunkCount == 0 || chunkCount > VisteonBleConstants.MAX_CHUNKS) {
            return ReassemblyResult.Rejected("Invalid chunkCount=$chunkCount")
        }
        if (chunkIndex >= chunkCount) {
            return ReassemblyResult.Rejected("chunkIndex $chunkIndex >= chunkCount $chunkCount")
        }

        val expectStart = chunkIndex == 0
        val expectEnd = chunkIndex == chunkCount - 1
        val hasStart = (flags and VisteonBleConstants.FRAME_FLAG_START) != 0
        val hasEnd = (flags and VisteonBleConstants.FRAME_FLAG_END) != 0
        if (expectStart != hasStart || expectEnd != hasEnd) {
            return ReassemblyResult.Rejected("Frame boundary flags mismatch at idx=$chunkIndex/$chunkCount")
        }

        if (completedIds.contains(messageId)) {
            return ReassemblyResult.Rejected("Duplicate/stale messageId=$messageId")
        }

        val slice = packet.copyOfRange(VisteonBleConstants.FRAME_HEADER_BYTES, packet.size)
        if (slice.isEmpty() || slice.size > VisteonBleConstants.MAX_MESSAGE_BYTES) {
            return ReassemblyResult.Rejected("Invalid fragment size ${slice.size}")
        }

        // Fast-path single packet message
        if (chunkCount == 1) {
            recordCompleted(messageId)
            return ReassemblyResult.Complete(messageId, slice)
        }

        val existing = pending[messageId]
        val entry = if (existing == null) {
            if (pending.size >= VisteonBleConstants.MAX_INFLIGHT_ASSEMBLIES) {
                val oldestKey = pending.keys.firstOrNull()
                if (oldestKey != null) {
                    pending.remove(oldestKey)
                }
            }
            PendingMessage(chunkCount = chunkCount, createdAtMs = now).also { pending[messageId] = it }
        } else {
            if (existing.chunkCount != chunkCount) {
                pending.remove(messageId)
                return ReassemblyResult.Rejected("Conflicting chunkCount for msg=$messageId")
            }
            existing
        }

        if (entry.chunks[chunkIndex] != null) {
            return ReassemblyResult.Rejected("Duplicate chunk index=$chunkIndex for msg=$messageId")
        }

        val projectedSize = entry.totalBytes + slice.size
        if (projectedSize > VisteonBleConstants.MAX_MESSAGE_BYTES) {
            pending.remove(messageId)
            return ReassemblyResult.Rejected("Reassembled message exceeds max ${VisteonBleConstants.MAX_MESSAGE_BYTES} B")
        }

        entry.chunks[chunkIndex] = slice
        entry.receivedCount++
        entry.totalBytes = projectedSize

        if (entry.receivedCount < entry.chunkCount) {
            return ReassemblyResult.Pending
        }

        pending.remove(messageId)
        val combined = ByteArray(entry.totalBytes)
        var cursor = 0
        for (chunk in entry.chunks) {
            val data = chunk ?: return ReassemblyResult.Rejected("Missing chunk during assembly for msg=$messageId")
            data.copyInto(combined, destinationOffset = cursor)
            cursor += data.size
        }
        recordCompleted(messageId)
        return ReassemblyResult.Complete(messageId, combined)
    }

    @Synchronized
    fun reset() {
        pending.clear()
        completedIds.clear()
    }

    private fun pruneExpired(nowMs: Long) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.createdAtMs > VisteonBleConstants.REASSEMBLY_TIMEOUT_MS) {
                iterator.remove()
            }
        }
    }

    private fun recordCompleted(messageId: Int) {
        completedIds.addLast(messageId)
        while (completedIds.size > VisteonBleConstants.DUPLICATE_MSG_WINDOW) {
            completedIds.removeFirst()
        }
    }
}
