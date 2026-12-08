package org.maplibre.navigation.android.example.visteon.ble

/**
 * Pure-Kotlin state machine & guards for Android BLE GATT invalid-handle (status=1)
 * and Service Changed cache recovery, unit-testable on JVM.
 */
object BleGattRecoveryPolicy {

    const val GATT_INVALID_HANDLE = 1
    const val MAX_RECOVERY_ATTEMPTS = 2

    enum class RecoveryAction {
        REDISCOVER_SERVICES,
        RECONNECT_CLEAN,
        EXHAUSTED,
        CANCELLED
    }

    fun isInvalidHandleStatus(status: Int): Boolean = status == GATT_INVALID_HANDLE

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
}
