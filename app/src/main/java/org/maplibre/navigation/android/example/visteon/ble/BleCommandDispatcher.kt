package org.maplibre.navigation.android.example.visteon.ble

import org.maplibre.navigation.android.example.visteon.bridge.NavCommandExecutionResult
import org.maplibre.navigation.android.example.visteon.model.VisteonNavigationState

/**
 * Abstraction for navigation operations triggered by remote BLE commands.
 * Allows clean unit testing without Android UI / NavigationView dependencies.
 */
interface NavigationCommandHandler {
    fun currentNavigationState(): VisteonNavigationState
    fun onGetNavRequested(state: VisteonNavigationState) {}
    fun setMuted(muted: Boolean): NavCommandExecutionResult
    fun stopNavigation(): NavCommandExecutionResult
}

/**
 * Dispatches validated BLE commands, rejects unauthorized or duplicate requests,
 * reserves future media/call commands safely, and produces explicit result payloads.
 */
class BleCommandDispatcher(
    private val navHandler: NavigationCommandHandler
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
                message = "Command rejected from unauthorized BLE device"
            )
        }

        val envelopeResult = BleProtocolCodec.decodeCommandEnvelope(rawPayload)
        val envelope = envelopeResult.getOrElse { error ->
            return BleCommandResultPayload(
                requestId = 0,
                command = "UNKNOWN",
                ok = false,
                code = BleStatusCode.MALFORMED_REQUEST,
                message = error.message ?: "Malformed BLE command payload"
            )
        }

        val reqId = envelope.messageId
        val cmdName = envelope.payload.command.trim().uppercase()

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
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = true,
                    code = BleStatusCode.OK,
                    message = "pong",
                    data = mapOf(
                        "proto_v" to VisteonBleConstants.PROTOCOL_VERSION.toString(),
                        "nav_active" to navState.isNavigating.toString()
                    )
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

            in BleCommandName.RESERVED_MEDIA_COMMANDS -> {
                BleCommandResultPayload(
                    requestId = reqId,
                    command = cmdName,
                    ok = false,
                    code = BleStatusCode.UNSUPPORTED_COMMAND,
                    message = "Media command '$cmdName' is reserved for future phase"
                )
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

    private fun recordProcessedId(requestId: Int) {
        processedCommandIds.addLast(requestId)
        while (processedCommandIds.size > VisteonBleConstants.DUPLICATE_CMD_WINDOW) {
            processedCommandIds.removeFirst()
        }
    }
}
