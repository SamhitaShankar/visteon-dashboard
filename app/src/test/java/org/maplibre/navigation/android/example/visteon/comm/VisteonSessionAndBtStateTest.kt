package org.maplibre.navigation.android.example.visteon.comm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleConnectionState
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleUiState
import org.maplibre.navigation.android.example.visteon.bridge.VisteonNavigationBridge
import org.maplibre.navigation.android.example.visteon.classic.BluetoothClassicUiState

class VisteonSessionAndBtStateTest {

    @Before
    fun setUp() {
        VisteonNavigationBridge.resetSession()
    }

    @After
    fun tearDown() {
        VisteonNavigationBridge.resetSession()
    }

    @Test
    fun `resolveUserConnectionSummary prioritizes hardware, permissions, and Bluetooth Off states`() {
        val unavailable = VisteonCommUiState(
            isBluetoothAdapterAvailable = false,
            isBluetoothEnabled = false,
            hasPermissions = false
        )
        assertEquals(
            UserBluetoothStatus.UNAVAILABLE,
            VisteonCommCoordinator.resolveUserConnectionSummary(unavailable).status
        )

        val missingPerms = VisteonCommUiState(
            isBluetoothAdapterAvailable = true,
            isBluetoothEnabled = true,
            hasPermissions = false,
            classicState = BluetoothClassicUiState(connectionState = DashboardConnectionState.READY)
        )
        val permsSummary = VisteonCommCoordinator.resolveUserConnectionSummary(missingPerms)
        assertEquals(UserBluetoothStatus.PERMISSIONS_REQUIRED, permsSummary.status)
        assertEquals("Permissions Needed", permsSummary.statusText)

        val btOff = VisteonCommUiState(
            isBluetoothAdapterAvailable = true,
            isBluetoothEnabled = false,
            hasPermissions = true,
            classicState = BluetoothClassicUiState(
                connectionState = DashboardConnectionState.CONNECTING,
                selectedDeviceName = "Visteon Pi"
            )
        )
        val offSummary = VisteonCommCoordinator.resolveUserConnectionSummary(btOff)
        assertEquals(UserBluetoothStatus.BLUETOOTH_OFF, offSummary.status)
        assertEquals("Bluetooth Off", offSummary.statusText)
    }

    @Test
    fun `resolveUserConnectionSummary distinguishes Connected, Connecting, and Disconnected uniformly`() {
        val baseEnabled = VisteonCommUiState(
            isBluetoothAdapterAvailable = true,
            isBluetoothEnabled = true,
            hasPermissions = true
        )

        val disconnected = VisteonCommCoordinator.resolveUserConnectionSummary(baseEnabled)
        assertEquals(UserBluetoothStatus.DISCONNECTED, disconnected.status)
        assertEquals("Disconnected", disconnected.statusText)

        val classicConnecting = baseEnabled.copy(
            selectedTransport = VisteonTransportType.BLUETOOTH_CLASSIC_RFCOMM,
            classicState = BluetoothClassicUiState(
                connectionState = DashboardConnectionState.RECONNECTING,
                selectedDeviceName = "Visteon Pi"
            )
        )
        assertEquals(
            UserBluetoothStatus.CONNECTING,
            VisteonCommCoordinator.resolveUserConnectionSummary(classicConnecting).status
        )

        val bleConnected = baseEnabled.copy(
            selectedTransport = VisteonTransportType.BLE_GATT,
            bleState = VisteonBleUiState(
                connectionState = BleConnectionState.READY,
                connectedDeviceName = "Visteon Pi"
            )
        )
        val connectedSummary = VisteonCommCoordinator.resolveUserConnectionSummary(bleConnected)
        assertEquals(UserBluetoothStatus.CONNECTED, connectedSummary.status)
        assertEquals("Connected", connectedSummary.statusText)
        assertEquals("Visteon Pi", connectedSummary.detailText)
    }

    @Test
    fun `isSessionResumable requires navigating flag and live or launching UI`() {
        assertFalse(
            VisteonNavigationBridge.isSessionResumable(
                isNavigating = false,
                isLaunching = false,
                hasLiveActivity = false
            )
        )
        assertFalse(
            VisteonNavigationBridge.isSessionResumable(
                isNavigating = true,
                isLaunching = false,
                hasLiveActivity = false
            )
        )
        assertTrue(
            VisteonNavigationBridge.isSessionResumable(
                isNavigating = true,
                isLaunching = true,
                hasLiveActivity = false
            )
        )
        assertTrue(
            VisteonNavigationBridge.isSessionResumable(
                isNavigating = true,
                isLaunching = false,
                hasLiveActivity = true
            )
        )
    }

    @Test
    fun `orphaned or ended navigation sessions reset cleanly to IDLE`() {
        assertFalse(VisteonNavigationBridge.hasActiveNavigationSession())
        assertFalse(VisteonNavigationBridge.hasResumableSession())

        VisteonNavigationBridge.onNavigationRunning()
        assertTrue(VisteonNavigationBridge.navigationState.value.isNavigating)
        // Without a live Activity reference, verifySessionHealth self-heals back to IDLE
        assertFalse(VisteonNavigationBridge.verifySessionHealth())
        assertFalse(VisteonNavigationBridge.navigationState.value.isNavigating)
        assertFalse(VisteonNavigationBridge.hasActiveNavigationSession())

        VisteonNavigationBridge.onNavigationRunning()
        VisteonNavigationBridge.onCancelNavigation()
        assertFalse(VisteonNavigationBridge.navigationState.value.isNavigating)

        VisteonNavigationBridge.onNavigationRunning()
        VisteonNavigationBridge.onNavigationFinished()
        assertFalse(VisteonNavigationBridge.navigationState.value.isNavigating)
    }
}
