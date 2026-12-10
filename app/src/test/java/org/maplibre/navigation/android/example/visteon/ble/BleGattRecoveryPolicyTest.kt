package org.maplibre.navigation.android.example.visteon.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleGattRecoveryPolicyTest {

    @Test
    fun `recognizes GATT invalid handle status 1`() {
        assertTrue(BleGattRecoveryPolicy.isInvalidHandleStatus(1))
        assertFalse(BleGattRecoveryPolicy.isInvalidHandleStatus(0))
        assertFalse(BleGattRecoveryPolicy.isInvalidHandleStatus(133))
    }

    @Test
    fun `bounded recovery transitions from rediscover to clean reconnect to exhausted`() {
        assertEquals(
            BleGattRecoveryPolicy.RecoveryAction.REDISCOVER_SERVICES,
            BleGattRecoveryPolicy.nextRecoveryAction(attemptCountSoFar = 0, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.RecoveryAction.RECONNECT_CLEAN,
            BleGattRecoveryPolicy.nextRecoveryAction(attemptCountSoFar = 1, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.RecoveryAction.EXHAUSTED,
            BleGattRecoveryPolicy.nextRecoveryAction(attemptCountSoFar = 2, manualDisconnectRequested = false)
        )
    }

    @Test
    fun `manual disconnect cancels pending recovery`() {
        assertEquals(
            BleGattRecoveryPolicy.RecoveryAction.CANCELLED,
            BleGattRecoveryPolicy.nextRecoveryAction(attemptCountSoFar = 0, manualDisconnectRequested = true)
        )
    }

    @Test
    fun `rejects callbacks from stale or obsolete GATT instances`() {
        val current = Any()
        val obsolete = Any()
        assertTrue(BleGattRecoveryPolicy.shouldAcceptCallback(current, current))
        assertFalse(BleGattRecoveryPolicy.shouldAcceptCallback(obsolete, current))
        assertFalse(BleGattRecoveryPolicy.shouldAcceptCallback(current, null))
    }

    @Test
    fun `prevents duplicate transport ready sync within same GATT connection`() {
        assertTrue(BleGattRecoveryPolicy.shouldDispatchTransportReady(alreadyDispatchedForConnection = false))
        assertFalse(BleGattRecoveryPolicy.shouldDispatchTransportReady(alreadyDispatchedForConnection = true))
    }

    @Test
    fun `cancelled or stale readDeviceInfo never marks connection ready`() {
        val current = Any()
        val stale = Any()
        assertTrue(BleGattRecoveryPolicy.shouldCompleteReadyOnReadDone(true, current, current, false))
        assertFalse(BleGattRecoveryPolicy.shouldCompleteReadyOnReadDone(false, current, current, false))
        assertFalse(BleGattRecoveryPolicy.shouldCompleteReadyOnReadDone(true, stale, current, false))
        assertFalse(BleGattRecoveryPolicy.shouldCompleteReadyOnReadDone(true, current, current, true))
    }

    @Test
    fun `resolves DeviceInfo read failure outcomes without hanging in DISCOVERING`() {
        val current = Any()
        val stale = Any()

        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.COMPLETE_READY,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(0, 0, current, current, false)
        )
        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.RETRY_READ,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(133, 0, current, current, false)
        )
        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.FAIL_DISCONNECT,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(133, 1, current, current, false)
        )
        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.RECOVER_INVALID_HANDLE,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(1, 0, current, current, false)
        )
        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.IGNORE,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(133, 0, stale, current, false)
        )
        assertEquals(
            BleGattRecoveryPolicy.DeviceInfoFailureAction.IGNORE,
            BleGattRecoveryPolicy.resolveDeviceInfoReadOutcome(133, 0, current, current, true)
        )
    }

    @Test
    fun `auto reconnect requires bonded device and respects explicit disconnect`() {
        assertTrue(BleGattRecoveryPolicy.shouldAutoReconnect(manualDisconnectRequested = false, isDeviceBonded = true))
        assertFalse(BleGattRecoveryPolicy.shouldAutoReconnect(manualDisconnectRequested = true, isDeviceBonded = true))
        assertFalse(BleGattRecoveryPolicy.shouldAutoReconnect(manualDisconnectRequested = false, isDeviceBonded = false))
    }

    @Test
    fun `command channel verification escalates cleanly from resubscribe to reconnect to disconnect`() {
        assertEquals(
            BleGattRecoveryPolicy.CommandChannelVerifyAction.MARK_READY,
            BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(pingReceived = true, verifyAttemptsSoFar = 0, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.CommandChannelVerifyAction.RESUBSCRIBE_CCCD,
            BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(pingReceived = false, verifyAttemptsSoFar = 0, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.CommandChannelVerifyAction.RECONNECT_CLEAN,
            BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(pingReceived = false, verifyAttemptsSoFar = 1, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.CommandChannelVerifyAction.FAIL_DISCONNECT,
            BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(pingReceived = false, verifyAttemptsSoFar = 2, manualDisconnectRequested = false)
        )
        assertEquals(
            BleGattRecoveryPolicy.CommandChannelVerifyAction.FAIL_DISCONNECT,
            BleGattRecoveryPolicy.resolveCommandChannelVerifyOutcome(pingReceived = true, verifyAttemptsSoFar = 0, manualDisconnectRequested = true)
        )
    }
}
