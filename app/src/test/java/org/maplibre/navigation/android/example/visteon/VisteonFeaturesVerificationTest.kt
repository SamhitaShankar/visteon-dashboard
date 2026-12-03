package org.maplibre.navigation.android.example.visteon

import android.app.Notification
import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.navigation.android.example.visteon.ble.BleAnalogTelemetryPayload
import org.maplibre.navigation.android.example.visteon.ble.BleMessageType
import org.maplibre.navigation.android.example.visteon.ble.BlePacketFramer
import org.maplibre.navigation.android.example.visteon.ble.BlePacketReassembler
import org.maplibre.navigation.android.example.visteon.ble.BleProtocolCodec
import org.maplibre.navigation.android.example.visteon.ble.VisteonBleConstants
import org.maplibre.navigation.android.example.visteon.calls.CallStateReducer
import org.maplibre.navigation.android.example.visteon.calls.PhoneCallStatus
import org.maplibre.navigation.android.example.visteon.fuel.NearbyPetrolPumpService
import org.maplibre.navigation.android.example.visteon.phone.VisteonPhoneNotificationsManager
import org.maplibre.navigation.android.example.visteon.sensors.AnalogSensorCalibration
import org.maplibre.navigation.android.example.visteon.sensors.AnalogSensorCalibrationConfig
import org.maplibre.navigation.android.example.visteon.sensors.BatteryAlertLevel
import org.maplibre.navigation.android.example.visteon.sensors.MedianEmaFilter
import org.maplibre.navigation.android.example.visteon.sensors.VisteonAnalogSensorManager

class VisteonFeaturesVerificationTest {

    @Test
    fun notificationsFilter_excludesCallsMediaAndSelfPackage() {
        val selfPkg = "org.maplibre.navigation.android.example"
        assertTrue(
            VisteonPhoneNotificationsManager.shouldExcludeFromGeneralNotifications(
                "com.google.android.dialer", Notification.CATEGORY_CALL, 0, selfPkg
            )
        )
        assertTrue(
            VisteonPhoneNotificationsManager.shouldExcludeFromGeneralNotifications(
                "com.spotify.music", Notification.CATEGORY_TRANSPORT, 0, selfPkg
            )
        )
        assertTrue(
            VisteonPhoneNotificationsManager.shouldExcludeFromGeneralNotifications(
                selfPkg, null, 0, selfPkg
            )
        )
        assertFalse(
            VisteonPhoneNotificationsManager.shouldExcludeFromGeneralNotifications(
                "com.whatsapp", Notification.CATEGORY_MESSAGE, 0, selfPkg
            )
        )
    }

    @Test
    fun callStateReducer_detectsIncomingOngoingEndedAndMissedCalls() {
        val reducer = CallStateReducer()

        // 1. Incoming -> Answered (Ongoing) -> Ended
        val incoming = reducer.onTelephonyStateChanged(
            TelephonyManager.CALL_STATE_RINGING, "+919876543210", "Asha", nowMs = 1_000L
        )
        assertEquals(PhoneCallStatus.INCOMING, incoming.status)
        assertEquals("Asha", incoming.callerName)
        assertEquals("+919876543210", incoming.phoneNumber)

        val ongoing = reducer.onTelephonyStateChanged(
            TelephonyManager.CALL_STATE_OFFHOOK, null, null, nowMs = 3_000L
        )
        assertEquals(PhoneCallStatus.ONGOING, ongoing.status)
        assertEquals("Asha", ongoing.callerName)

        val ended = reducer.onTelephonyStateChanged(
            TelephonyManager.CALL_STATE_IDLE, null, null, nowMs = 15_000L
        )
        assertEquals(PhoneCallStatus.IDLE, ended.status)
        assertNotNull(ended.completedRecord)
        assertEquals(PhoneCallStatus.ENDED, ended.completedRecord?.status)
        assertEquals(12L, ended.completedRecord?.durationSeconds)

        // 2. Incoming -> Idle without answering => MISSED
        reducer.onTelephonyStateChanged(
            TelephonyManager.CALL_STATE_RINGING, "+919999888877", "Dad", nowMs = 20_000L
        )
        val missed = reducer.onTelephonyStateChanged(
            TelephonyManager.CALL_STATE_IDLE, null, null, nowMs = 30_000L
        )
        assertEquals(PhoneCallStatus.MISSED, missed.status)
        assertEquals("Dad", missed.callerName)
        assertEquals(PhoneCallStatus.MISSED, missed.completedRecord?.status)
    }

    @Test
    fun analogCalibration_convertsRawAdcForBatteryAndFuelWithAlertsAndSloshFilter() {
        val cfg = AnalogSensorCalibrationConfig()

        // ADS1115 16-bit signed (max=32767, vRef=4.096V), divider=5.54545x
        // Target 12.60V battery => ADC pin = 12.60 / 5.54545 = 2.2721V => raw ~ 18177
        val adcVFull = AnalogSensorCalibration.rawAdcToAdcVoltage(18177, cfg.adcMaxCount, cfg.vRefVolts)
        val battVFull = AnalogSensorCalibration.adcVoltageToBatteryVoltage(adcVFull, cfg.batteryDividerRatio)
        assertEquals(12.60, battVFull, 0.05)
        val pctFull = AnalogSensorCalibration.batteryVoltageToPercent(battVFull)
        assertTrue("Expected >= 95% for 12.60V, got $pctFull", pctFull >= 95)
        assertEquals(BatteryAlertLevel.NORMAL, AnalogSensorCalibration.evaluateBatteryAlert(battVFull, pctFull, cfg))

        // Critical battery: 11.55V
        val pctCrit = AnalogSensorCalibration.batteryVoltageToPercent(11.55)
        assertEquals(BatteryAlertLevel.CRITICAL, AnalogSensorCalibration.evaluateBatteryAlert(11.55, pctCrit, cfg))

        // Low battery: 11.90V
        val pctLow = AnalogSensorCalibration.batteryVoltageToPercent(11.90)
        assertEquals(BatteryAlertLevel.LOW, AnalogSensorCalibration.evaluateBatteryAlert(11.90, pctLow, cfg))

        // Alternator charging: 14.1V
        assertEquals(BatteryAlertLevel.CHARGING, AnalogSensorCalibration.evaluateBatteryAlert(14.10, 100, cfg))

        // Fuel calibration: standard (0.40V empty .. 2.80V full) => 1.60V = 50%
        assertEquals(50, AnalogSensorCalibration.fuelVoltageToPercent(1.60, 0.40, 2.80))
        // Fuel calibration: inverted sender (2.80V empty .. 0.40V full) => 0.40V = 100%, 2.80V = 0%
        assertEquals(100, AnalogSensorCalibration.fuelVoltageToPercent(0.40, 2.80, 0.40))
        assertEquals(0, AnalogSensorCalibration.fuelVoltageToPercent(2.80, 2.80, 0.40))

        // Median + EMA filter suppresses single-sample fuel slosh spike
        val filter = MedianEmaFilter(medianWindowSize = 5, emaAlpha = 0.25)
        filter.update(1.60)
        filter.update(1.60)
        val spiked = filter.update(0.20) // transient slosh dip
        assertTrue("Filter should suppress single slosh spike, got $spiked", spiked > 1.40)
    }

    @Test
    fun bleAnalogTelemetry_roundTripsAtMtu23AndEnforcesHysteresisAntiRepeat() {
        val payload = BleAnalogTelemetryPayload(
            adcMaxCount = 32767,
            vRefVolts = 4.096,
            ch1RawAdc = 18177,
            ch2RawAdc = 5000, // ~0.625V -> ~9% fuel (below 20% threshold)
            timestampMs = 1796105100000L
        )
        val jsonBytes = BleProtocolCodec.encodeAnalogTelemetryEnvelope(messageId = 77, payload = payload)
        assertTrue(jsonBytes.size <= VisteonBleConstants.MAX_MESSAGE_BYTES)

        val att = BlePacketFramer.computeAttPayloadSize(VisteonBleConstants.DEFAULT_MTU)
        val packets = BlePacketFramer.fragment(77, jsonBytes, att)
        val reasm = BlePacketReassembler()
        var assembled: ByteArray? = null
        packets.forEach { pkt ->
            val res = reasm.onPacketReceived(pkt)
            if (res is BlePacketReassembler.ReassemblyResult.Complete) assembled = res.payload
        }
        assertNotNull(assembled)

        val decoded = BleProtocolCodec.decodeAnalogTelemetryEnvelope(assembled!!).getOrThrow()
        assertEquals(BleMessageType.ANALOG_TELEMETRY, decoded.type)
        assertEquals(18177, decoded.payload.ch1RawAdc)
        assertEquals(5000, decoded.payload.ch2RawAdc)

        // Verify low-fuel hysteresis prevents repeating episode ID on minor fluctuations
        VisteonAnalogSensorManager.onTransportDisconnected()
        VisteonAnalogSensorManager.setLowFuelThreshold(20)
        VisteonAnalogSensorManager.onAnalogTelemetryReceived(ch2AdcVolts = 0.70, sourceTransport = "BLE_GATT") // ~13% -> LOW
        val ep1 = VisteonAnalogSensorManager.state.value.fuel.lowFuelAlertEpisodeId
        assertTrue(VisteonAnalogSensorManager.state.value.fuel.isLowFuel)
        assertTrue(ep1 >= 1L)

        // Small bounce to 21% (within +3% hysteresis band) must stay latched and NOT re-trigger
        VisteonAnalogSensorManager.onAnalogTelemetryReceived(ch2AdcVolts = 0.90, sourceTransport = "BLE_GATT")
        assertTrue(VisteonAnalogSensorManager.state.value.fuel.isLowFuel)
        assertEquals(ep1, VisteonAnalogSensorManager.state.value.fuel.lowFuelAlertEpisodeId)

        // Refuel well above threshold + hysteresis (e.g., 2.40V => ~83%) -> clears low fuel
        repeat(6) {
            VisteonAnalogSensorManager.onAnalogTelemetryReceived(ch2AdcVolts = 2.40, sourceTransport = "BLE_GATT")
        }
        assertFalse(VisteonAnalogSensorManager.state.value.fuel.isLowFuel)
        VisteonAnalogSensorManager.onTransportDisconnected()
    }

    @Test
    fun nearbyPetrolPumpParser_sortsNearestStationsFromOverpassAndPhoton() {
        val overpassJson = """
            {
              "elements": [
                { "type": "node", "id": 1, "lat": 13.030, "lon": 80.220, "tags": { "amenity": "fuel", "name": "Far Pump" } },
                { "type": "way", "id": 2, "center": { "lat": 13.011, "lon": 80.220 }, "tags": { "amenity": "fuel", "brand": "IndianOil", "addr:street": "Anna Salai" } }
              ]
            }
        """.trimIndent()
        val parsed = NearbyPetrolPumpService.parseOverpassResponse(overpassJson, 13.010, 80.220)
        assertEquals(2, parsed.size)
        assertEquals("IndianOil", parsed[0].name)
        assertEquals("Anna Salai", parsed[0].address)
        assertTrue(parsed[0].distanceMeters < parsed[1].distanceMeters)
    }
}
