package org.maplibre.navigation.android.example.visteon.ble

import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.media.MediaCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.media.VisteonMediaState
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

/**
 * Abstraction for navigation operations triggered by remote Dashboard commands.
 */
interface NavigationCommandHandler {
    fun currentNavigationState(): VisteonNavigationState
    fun onGetNavRequested(state: VisteonNavigationState) {}
    fun onGetRouteRequested(): Boolean = false
    fun onGetVehicleRequested(): Boolean = false
    fun onGetCapabilitiesRequested(): BleDeviceInfoPayload? = null
    fun onGetSyncRequested(): Boolean = false
    fun setMuted(muted: Boolean): NavCommandExecutionResult
    fun stopNavigation(): NavCommandExecutionResult
}

/**
 * Abstraction for Android media session & volume operations triggered by remote Dashboard commands.
 */
interface MediaCommandHandler {
    fun currentMediaState(): VisteonMediaState
    fun onGetMediaStateRequested(state: VisteonMediaState) {}
    fun play(): MediaCommandExecutionResult
    fun pause(): MediaCommandExecutionResult
    fun next(): MediaCommandExecutionResult
    fun previous(): MediaCommandExecutionResult
    fun seekTo(positionMs: Long): MediaCommandExecutionResult
    fun volumeUp(): MediaCommandExecutionResult
    fun volumeDown(): MediaCommandExecutionResult
    fun setVolume(volume: Int): MediaCommandExecutionResult
}

/**
 * Dispatches validated BLE/RFCOMM commands, rejects unauthorized or duplicate requests,
 * executes navigation & media controls cleanly, reserves call commands safely,
 * and produces explicit result payloads.
 */
class BleCommandDispatcher(
    private val navHandler: NavigationCommandHandler,
    private val mediaHandler: MediaCommandHandler? = null
) {
    private val processedCommandIds = ArrayDeque<Int>()

    @Synchronized
    fun resetSession() {
        processedCommandIds.clear()
    }

    @Synchronized
    fun dispatch(
        rawPayload: ByteArray,
        isAuthorizedSource: Boolean
    ): BleCommandResultPayload {
        if (!isAuthorizedSource) {
            val reqId = BleProtocolCodec.decodeCommandEnvelope(rawPayload).getOrNull()?.messageId ?: 0
            val cmdName = BleProtocolCodec.decodeCommandEnvelope(rawPayload).getOrNull()?.payload?.command ?: "UNKNOWN"
            return BleCommandResultPayload(
                requestId = reqId,
                command = cmdName,
                ok = false,
                code = BleStatusCode.UNAUTHORIZED,
                message = "Command rejected from unauthorized device"
            )
        }

        val envelopeResult = BleProtocolCodec.decodeCommandEnvelope(rawPayload)
        val envelope = envelopeResult.getOrElse { error ->
            return BleCommandResultPayload(
                requestId = 0,
                command = "UNKNOWN",
                ok = false,
                code = BleStatusCode.MALFORMED_REQUEST,
                message = error.message ?: "Malformed command payload"
            )
        }

        val reqId = envelope.messageId
        val cmdName = envelope.payload.command.trim().uppercase()
        val args = envelope.payload.args

        if (cmdName.isEmpty()) {
            return BleCommandResultPayload(
                requestId = reqId,
                command = "UNKNOWN",
                ok = false,
                code = BleStatusCode.MALFORMED_REQUEST,
                message = "Command name cannot be blank"
            )
        }

        if (processedCommandIds.contains(reqId)) {
            return BleCommandResultPayload(
                requestId = reqId,
                command = cmdName,
                ok = false,
                code = BleStatusCode.DUPLICATE_COMMAND,
                message = "Duplicate command request id=$reqId rejected"
            )
        }
        recordProcessedId(reqId)

        return when (cmdName) {
            BleCommandName.PING -> {
                val navState = navHandler.currentNavigationState()
                val echoT0 = args["t0"] ?: args["ts_ms"]
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = true,
                    code = BleStatusCode.OK,
                    message = "pong",
                    data = buildMap {
                        put("proto_v", VisteonBleConstants.PROTOCOL_VERSION.toString())
                        put("nav_active", navState.isNavigating.toString())
                        put("host_ts_ms", System.currentTimeMillis().toString())
                        if (!echoT0.isNullOrBlank()) put("echo_t0", echoT0)
                    }
                )
            }

            BleCommandName.GET_CAPABILITIES -> {
                val info = navHandler.onGetCapabilitiesRequested()
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = info != null,
                    code = if (info != null) BleStatusCode.OK else BleStatusCode.INVALID_STATE,
                    message = if (info != null) "Device capabilities and availability synchronized" else "Capabilities unavailable",
                    deviceInfo = info,
                    data = buildMap {
                        put("proto_v", VisteonBleConstants.PROTOCOL_VERSION.toString())
                        info?.activeTransport?.let { put("tx", it) }
                        info?.availability?.let { av ->
                            put("perm_loc", av.hasLocationPermission.toString())
                            put("perm_notif", av.hasNotificationAccess.toString())
                            put("gps_avail", av.isGpsAvailable.toString())
                        }
                    }
                )
            }

            BleCommandName.GET_SYNC -> {
                val synced = navHandler.onGetSyncRequested()
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = synced,
                    code = if (synced) BleStatusCode.OK else BleStatusCode.INVALID_STATE,
                    message = if (synced) "Full state synchronization triggered" else "No active transport session"
                )
            }

            BleCommandName.GET_NAV -> {
                val navState = navHandler.currentNavigationState()
                navHandler.onGetNavRequested(navState)
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = true,
                    code = BleStatusCode.OK,
                    message = if (navState.isNavigating) "Active navigation snapshot" else "Navigation idle",
                    navState = BleProtocolCodec.toNavTelemetryPayload(navState)
                )
            }

            BleCommandName.GET_ROUTE -> {
                val navState = navHandler.currentNavigationState()
                val triggered = navHandler.onGetRouteRequested()
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = triggered || !navState.isNavigating,
                    code = BleStatusCode.OK,
                    message = when {
                        triggered -> "Route synchronization started"
                        !navState.isNavigating -> "No active route"
                        else -> "Route geometry unavailable"
                    },
                    data = buildMap {
                        navState.sessionId?.let { put("sid", it) }
                        navState.routeId?.let { put("rid", it) }
                        if (navState.routeRevision > 0) put("rev", navState.routeRevision.toString())
                    }
                )
            }

            BleCommandName.GET_VEHICLE -> {
                val pushed = navHandler.onGetVehicleRequested()
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = true,
                    code = BleStatusCode.OK,
                    message = if (pushed) "Vehicle telemetry synchronized" else "Vehicle telemetry snapshot cached"
                )
            }

            BleCommandName.MUTE_NAV -> {
                val res = navHandler.setMuted(true)
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = res.success,
                    code = res.code,
                    message = res.message
                )
            }

            BleCommandName.UNMUTE_NAV -> {
                val res = navHandler.setMuted(false)
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = res.success,
                    code = res.code,
                    message = res.message
                )
            }

            BleCommandName.STOP_NAV -> {
                val res = navHandler.stopNavigation()
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = res.success,
                    code = res.code,
                    message = res.message
                )
            }

            BleCommandName.MEDIA_GET_STATE -> {
                val mh = mediaHandler ?: return mediaHandlerUnavailable(reqId, cmdName)
                val state = mh.currentMediaState()
                mh.onGetMediaStateRequested(state)
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = true,
                    code = BleStatusCode.OK,
                    message = if (state.isSessionActive) "Active media snapshot" else "No active media session",
                    mediaState = BleProtocolCodec.toMediaStatePayload(state),
                    data = mapOf(
                        "perm" to state.hasNotificationAccess.toString(),
                        "state" to state.playbackState.name
                    )
                )
            }

            BleCommandName.MEDIA_PLAY -> executeMediaCommand(reqId, cmdName) { it.play() }
            BleCommandName.MEDIA_PAUSE -> executeMediaCommand(reqId, cmdName) { it.pause() }
            BleCommandName.MEDIA_NEXT -> executeMediaCommand(reqId, cmdName) { it.next() }
            BleCommandName.MEDIA_PREV -> executeMediaCommand(reqId, cmdName) { it.previous() }

            BleCommandName.MEDIA_SEEK -> {
                val rawPos = args["pos_ms"] ?: args["position_ms"] ?: args["ms"]
                val posMs = rawPos?.toLongOrNull()
                if (posMs == null || posMs < 0L) {
                    BleCommandResultPayload(
                        requestId = reqId,
                        command = cmdName,
                        ok = false,
                        code = BleStatusCode.MALFORMED_REQUEST,
                        message = "MEDIA_SEEK requires non-negative integer argument 'pos_ms'"
                    )
                } else {
                    executeMediaCommand(reqId, cmdName) { it.seekTo(posMs) }
                }
            }

            BleCommandName.MEDIA_VOLUME_UP -> executeMediaCommand(reqId, cmdName) { it.volumeUp() }
            BleCommandName.MEDIA_VOLUME_DOWN -> executeMediaCommand(reqId, cmdName) { it.volumeDown() }

            BleCommandName.MEDIA_SET_VOLUME -> {
                val rawVol = args["vol"] ?: args["volume"] ?: args["level"]
                val targetVol = rawVol?.toIntOrNull()
                if (targetVol == null) {
                    BleCommandResultPayload(
                        requestId = reqId,
                        command = cmdName,
                        ok = false,
                        code = BleStatusCode.MALFORMED_REQUEST,
                        message = "MEDIA_SET_VOLUME requires integer argument 'vol'"
                    )
                } else {
                    executeMediaCommand(reqId, cmdName) { it.setVolume(targetVol) }
                }
            }

            in BleCommandName.RESERVED_CALL_COMMANDS -> {
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = false,
                    code = BleStatusCode.UNSUPPORTED_COMMAND,
                    message = "Call command '$cmdName' is reserved for future phase"
                )
            }

            else -> {
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = false,
                    code = BleStatusCode.UNKNOWN_COMMAND,
                    message = "Unknown command '$cmdName'"
                )
            }
        }
    }

    private fun executeMediaCommand(
        reqId: Int,
        cmdName: String,
        block: (MediaCommandHandler) -> MediaCommandExecutionResult
    ): BleCommandResultPayload {
        val mh = mediaHandler ?: return mediaHandlerUnavailable(reqId, cmdName)
        val res = block(mh)
        val extra = buildMap {
            put("dispatched", res.dispatched.toString())
            put("confirmed_state_changed", res.confirmedStateChanged.toString())
            put("playback_state", res.playbackState.name)
            res.currentVolume?.let { put("vol", it.toString()) }
            res.maxVolume?.let { put("max_vol", it.toString()) }
        }
        return BleCommandResultPayload(
            requestId = reqId,
            command = cmdName,
            ok = res.dispatched,
            code = res.code,
            message = res.message,
            data = extra
        )
    }

    private fun mediaHandlerUnavailable(reqId: Int, cmdName: String): BleCommandResultPayload {
        return BleCommandResultPayload(
            requestId = reqId,
            command = cmdName,
            ok = false,
            code = BleStatusCode.UNSUPPORTED_COMMAND,
            message = "Media handler unavailable"
        )
    }

    private fun recordProcessedId(requestId: Int) {
        processedCommandIds.addLast(requestId)
        while (processedCommandIds.size > VisteonBleConstants.DUPLICATE_CMD_WINDOW) {
            processedCommandIds.removeFirst()
        }
    }
}
