package org.maplibre.navigation.android.example.visteon.ble

/**
 * Pure-Kotlin state machine & guards for Android BLE GATT invalid-handle (status=1)
 * and Service Changed cache recovery, unit-testable on JVM.
 */
object BleGattRecoveryPolicy {

    const val GATT_INVALID_HANDLE = 1
    const val GATT_WRITE_NOT_PERMITTED = 3
    const val GATT_UNLIKELY_ERROR = 14
    const val MAX_RECOVERY_ATTEMPTS = 2
    const val MAX_DEVICE_INFO_READ_RETRIES = 1

    enum class RecoveryAction {
        REDISCOVER_SERVICES,
        RECONNECT_CLEAN,
        EXHAUSTED,
        CANCELLED
    }

    enum class DeviceInfoFailureAction {
        COMPLETE_READY,
        RETRY_READ,
        RECOVER_INVALID_HANDLE,
        FAIL_DISCONNECT,
        IGNORE
    }

    fun isInvalidHandleStatus(status: Int): Boolean = status == GATT_INVALID_HANDLE

    fun isStaleCccdWriteStatus(status: Int): Boolean =
        status == GATT_INVALID_HANDLE || status == GATT_UNLIKELY_ERROR || status == GATT_WRITE_NOT_PERMITTED

    fun nextRecoveryAction(
        attemptCountSoFar: Int,
        manualDisconnectRequested: Boolean
    ): RecoveryAction {
        if (manualDisconnectRequested) return RecoveryAction.CANCELLED
        return when {
            attemptCountSoFar <= 0 -> RecoveryAction.REDISCOVER_SERVICES
            attemptCountSoFar < MAX_RECOVERY_ATTEMPTS -> RecoveryAction.RECONNECT_CLEAN
            else -> RecoveryAction.EXHAUSTED
        }
    }

    fun shouldAcceptCallback(callbackGattId: Any?, activeGattId: Any?): Boolean {
        return activeGattId != null && callbackGattId === activeGattId
    }

    fun shouldDispatchTransportReady(alreadyDispatchedForConnection: Boolean): Boolean {
        return !alreadyDispatchedForConnection
    }

    fun shouldCompleteReadyOnReadDone(
        readSuccess: Boolean,
        callbackGattId: Any?,
        activeGattId: Any?,
        manualDisconnectRequested: Boolean
    ): Boolean {
        return readSuccess &&
            !manualDisconnectRequested &&
            shouldAcceptCallback(callbackGattId, activeGattId)
    }

    fun resolveDeviceInfoReadOutcome(
        readStatus: Int?,
        retriesSoFar: Int,
        callbackGattId: Any?,
        activeGattId: Any?,
        manualDisconnectRequested: Boolean
    ): DeviceInfoFailureAction {
        if (manualDisconnectRequested || !shouldAcceptCallback(callbackGattId, activeGattId)) {
            return DeviceInfoFailureAction.IGNORE
        }
        if (readStatus == 0) {
            return DeviceInfoFailureAction.COMPLETE_READY
        }
        if (readStatus == GATT_INVALID_HANDLE) {
            return DeviceInfoFailureAction.RECOVER_INVALID_HANDLE
        }
        return if (retriesSoFar < MAX_DEVICE_INFO_READ_RETRIES) {
            DeviceInfoFailureAction.RETRY_READ
        } else {
            DeviceInfoFailureAction.FAIL_DISCONNECT
        }
    }

    enum class CommandChannelVerifyAction {
        MARK_READY,
        RESUBSCRIBE_CCCD,
        RECONNECT_CLEAN,
        FAIL_DISCONNECT
    }

    fun shouldAutoReconnect(manualDisconnectRequested: Boolean, isDeviceBonded: Boolean): Boolean {
        return !manualDisconnectRequested && isDeviceBonded
    }

    fun resolveCommandChannelVerifyOutcome(
        pingReceived: Boolean,
        verifyAttemptsSoFar: Int,
        manualDisconnectRequested: Boolean
    ): CommandChannelVerifyAction {
        if (manualDisconnectRequested) return CommandChannelVerifyAction.FAIL_DISCONNECT
        if (pingReceived) return CommandChannelVerifyAction.MARK_READY
        return when (verifyAttemptsSoFar) {
            0 -> CommandChannelVerifyAction.RESUBSCRIBE_CCCD
            1 -> CommandChannelVerifyAction.RECONNECT_CLEAN
            else -> CommandChannelVerifyAction.FAIL_DISCONNECT
        }
    }
}
