package org.maplibre.navigation.android.example.visteon.comm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.BleScanDevice
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleUiState
import org.maplibre.navigation.android.example.visteon.classic.BluetoothClassicUiState
import org.maplibre.navigation.android.example.visteon.classic.ClassicBluetoothDevice

class VisteonConnectionPresentationTest {

    private fun enabledBase(
        transport: VisteonTransportType = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM
    ) = VisteonCommUiState(
        selectedTransport = transport,
        isBluetoothAdapterAvailable = true,
        isBluetoothEnabled = true,
        hasPermissions = true
    )

    @Test
    fun `disconnected dashboard hides Disconnect button and clears stale device details`() {
        val disconnected = enabledBase().copy(
            classicState = BluetoothClassicUiState(
                connectionState = DashboardConnectionState.DISCONNECTED,
                selectedDeviceAddress = null,
                selectedDeviceName = null
            )
        )
        val card = VisteonCommCoordinator.resolveConnectionCardState(disconnected)
        assertEquals(ConnectionCardMode.EMPTY, card.mode)
        assertEquals("No dashboard connected", card.title)
        assertFalse(card.showDisconnectButton)
        assertFalse(card.showSecondaryAction)
        assertNull(card.targetAddress)
    }

    @Test
    fun `initial connect failure shows Retry without stale Connected card or Disconnect button`() {
        val failed = enabledBase().copy(
            classicState = BluetoothClassicUiState(
                connectionState = DashboardConnectionState.DISCONNECTED,
                selectedDeviceAddress = null,
                selectedDeviceName = null,
                lastErrorMessage = "Could not connect to Pixel 7. Make sure dashboard is powered on and nearby.",
                lastAttemptedAddress = "AA:BB:CC:DD:EE:FF",
                lastAttemptedName = "Pixel 7"
            )
        )
        val card = VisteonCommCoordinator.resolveConnectionCardState(failed)
        assertEquals(ConnectionCardMode.FAILED, card.mode)
        assertEquals("No dashboard connected", card.title)
        assertFalse(card.showDisconnectButton)
        assertTrue(card.showSecondaryAction)
        assertEquals("Retry", card.secondaryActionLabel)
        assertEquals("AA:BB:CC:DD:EE:FF", card.targetAddress)
    }

    @Test
    fun `connecting, reconnecting, and connected states map actions accurately across transports`() {
        val classicConnecting = enabledBase().copy(
            classicState = BluetoothClassicUiState(
                connectionState = DashboardConnectionState.CONNECTING,
                selectedDeviceAddress = "11:22:33:44:55:66",
                selectedDeviceName = "Visteon Pi"
            )
        )
        val connectingCard = VisteonCommCoordinator.resolveConnectionCardState(classicConnecting)
        assertEquals(ConnectionCardMode.CONNECTING, connectingCard.mode)
        assertEquals("Connecting...", connectingCard.subtitle)
        assertTrue(connectingCard.showDisconnectButton)
        assertEquals("Cancel", connectingCard.disconnectButtonLabel)
        assertFalse(connectingCard.showSecondaryAction)

        val bleReconnecting = enabledBase(VisteonTransportType.BLE_GATT).copy(
            bleState = VisteonBleUiState(
                connectionState = BleConnectionState.RECONNECTING,
                connectedDeviceAddress = "11:22:33:44:55:66",
                connectedDeviceName = "Visteon Pi"
            )
        )
        val reconnectingCard = VisteonCommCoordinator.resolveConnectionCardState(bleReconnecting)
        assertEquals(ConnectionCardMode.RECONNECTING, reconnectingCard.mode)
        assertEquals("Reconnecting...", reconnectingCard.subtitle)
        assertEquals("Cancel", reconnectingCard.disconnectButtonLabel)

        val bleConnected = enabledBase(VisteonTransportType.BLE_GATT).copy(
            bleState = VisteonBleUiState(
                connectionState = BleConnectionState.READY,
                connectedDeviceAddress = "11:22:33:44:55:66",
                connectedDeviceName = "Visteon Pi"
            )
        )
        val connectedCard = VisteonCommCoordinator.resolveConnectionCardState(bleConnected)
        assertEquals(ConnectionCardMode.CONNECTED, connectedCard.mode)
        assertEquals("Connected", connectedCard.subtitle)
        assertTrue(connectedCard.showDisconnectButton)
        assertEquals("Disconnect", connectedCard.disconnectButtonLabel)
        assertTrue(connectedCard.showSecondaryAction)
        assertEquals("Forget", connectedCard.secondaryActionLabel)
    }

    @Test
    fun `buildConnectionDeviceList merges Classic paired and discovered without duplicates or false compatibility`() {
        val ui = enabledBase().copy(
            classicState = BluetoothClassicUiState(
                pairedDevices = listOf(
                    ClassicBluetoothDevice("aa:bb:cc:00:00:01", "AA:BB:CC:00:00:01", isBonded = true, isAuthorized = true),
                    ClassicBluetoothDevice("AA:BB:CC:00:00:02", "Headphones", isBonded = true, isAuthorized = false)
                ),
                discoveredDevices = listOf(
                    ClassicBluetoothDevice("AA:BB:CC:00:00:01", "Visteon Pi", rssi = -52, isBonded = true, isAuthorized = true),
                    ClassicBluetoothDevice("AA:BB:CC:00:00:03", "Nearby Speaker", rssi = -71, isBonded = false, isAuthorized = false)
                )
            )
        )
        val items = VisteonCommCoordinator.buildConnectionDeviceList(ui)
        assertEquals(3, items.size)
        val pi = items.first { it.address == "AA:BB:CC:00:00:01" }
        assertEquals("Visteon Pi", pi.name)
        assertTrue(pi.isPaired)
        assertTrue(pi.isDiscovered)
        assertTrue(pi.subtitle.contains("-52 dBm"))
        // Not actively verified connected yet -> must not falsely claim dashboard compatibility
        assertFalse(pi.isDashboardCompatible)
        val headphones = items.first { it.address == "AA:BB:CC:00:00:02" }
        assertFalse(headphones.isDashboardCompatible)
    }

    @Test
    fun `buildConnectionDeviceList merges BLE bonded and scan results and verifies dashboard service evidence`() {
        val ui = enabledBase(VisteonTransportType.BLE_GATT).copy(
            bleState = VisteonBleUiState(
                bondedDevices = listOf(
                    BleScanDevice("11:22:33:44:55:01", "Visteon Pi", 0, hasVisteonService = false, isAuthorized = true, lastSeenMs = 0L, isBonded = true),
                    BleScanDevice("11:22:33:44:55:02", "Smart Watch", 0, hasVisteonService = false, isAuthorized = false, lastSeenMs = 0L, isBonded = true)
                ),
                scanResults = listOf(
                    BleScanDevice("11:22:33:44:55:01", "Visteon Pi", -48, hasVisteonService = true, isAuthorized = true, lastSeenMs = 100L),
                    BleScanDevice("11:22:33:44:55:03", "Fitness Tracker", -65, hasVisteonService = false, isAuthorized = false, lastSeenMs = 100L)
                )
            )
        )
        val items = VisteonCommCoordinator.buildConnectionDeviceList(ui)
        assertEquals(3, items.size)
        val pi = items.first { it.address == "11:22:33:44:55:01" }
        assertTrue(pi.isPaired)
        assertTrue(pi.isDiscovered)
        assertTrue(pi.isDashboardCompatible)
        assertTrue(pi.subtitle.contains("Visteon Dashboard"))

        val watch = items.first { it.address == "11:22:33:44:55:02" }
        assertTrue(watch.isPaired)
        assertFalse(watch.isDashboardCompatible)

        val tracker = items.first { it.address == "11:22:33:44:55:03" }
        assertFalse(tracker.isDashboardCompatible)
    }

    @Test
    fun `buildConnectionDeviceList clears cleanly when Bluetooth is disabled or permissions missing`() {
        val btOff = enabledBase().copy(
            isBluetoothEnabled = false,
            classicState = BluetoothClassicUiState(
                pairedDevices = listOf(ClassicBluetoothDevice("AA:BB:CC:00:00:01", "Visteon Pi", isBonded = true, isAuthorized = true))
            )
        )
        assertTrue(VisteonCommCoordinator.buildConnectionDeviceList(btOff).isEmpty())

        val noPerms = enabledBase().copy(
            hasPermissions = false,
            bleState = VisteonBleUiState(
                scanResults = listOf(BleScanDevice("11:22:33:44:55:01", "Visteon Pi", -48, hasVisteonService = true, isAuthorized = true, lastSeenMs = 100L))
            )
        )
        assertTrue(VisteonCommCoordinator.buildConnectionDeviceList(noPerms).isEmpty())
    }
}
