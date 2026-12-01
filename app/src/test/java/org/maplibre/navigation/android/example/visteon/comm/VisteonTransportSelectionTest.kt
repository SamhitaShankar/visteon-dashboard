package org.maplibre.navigation.android.example.visteon.comm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleDiagnosticsController

class VisteonTransportSelectionTest {

    @Test
    fun `initial default transport is Bluetooth Classic RFCOMM`() {
        assertEquals(
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            VisteonCommUiState().selectedTransport
        )
    }

    @Test
    fun `expectedCheckedStates is strictly mutually exclusive for both transports`() {
        assertEquals(
            true to false,
            VisteonBleDiagnosticsController.expectedCheckedStates(VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM)
        )
        assertEquals(
            false to true,
            VisteonBleDiagnosticsController.expectedCheckedStates(VisteonTransportType.BLE_GATT)
        )
    }

    @Test
    fun `shouldDispatchTransportChange suppresses programmatic sync, invalid ids, and redundant transitions`() {
        val classicId = 101
        val bleId = 102

        // Programmatic sync must NEVER trigger a transport switch callback
        assertNull(
            VisteonBleDiagnosticsController.shouldDispatchTransportChange(
                isUpdatingUi = true,
                checkedId = bleId,
                classicId = classicId,
                bleId = bleId,
                currentTransport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
            )
        )

        // Redundant callback for already-selected transport must NOT re-trigger
        assertNull(
            VisteonBleDiagnosticsController.shouldDispatchTransportChange(
                isUpdatingUi = false,
                checkedId = classicId,
                classicId = classicId,
                bleId = bleId,
                currentTransport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
            )
        )

        // RadioGroup intermediate clear (-1) must NOT trigger
        assertNull(
            VisteonBleDiagnosticsController.shouldDispatchTransportChange(
                isUpdatingUi = false,
                checkedId = -1,
                classicId = classicId,
                bleId = bleId,
                currentTransport = VisteonTransportType.BLE_GATT
            )
        )

        // Deliberate switch Classic -> BLE and BLE -> Classic dispatches cleanly
        assertEquals(
            VisteonTransportType.BLE_GATT,
            VisteonBleDiagnosticsController.shouldDispatchTransportChange(
                isUpdatingUi = false,
                checkedId = bleId,
                classicId = classicId,
                bleId = bleId,
                currentTransport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
            )
        )
        assertEquals(
            VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            VisteonBleDiagnosticsController.shouldDispatchTransportChange(
                isUpdatingUi = false,
                checkedId = classicId,
                classicId = classicId,
                bleId = bleId,
                currentTransport = VisteonTransportType.BLE_GATT
            )
        )
    }
}
