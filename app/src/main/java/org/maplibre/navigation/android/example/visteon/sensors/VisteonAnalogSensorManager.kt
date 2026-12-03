package org.maplibre.navigation.android.example.visteon.sensors

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages real analog readings received over BLE/GATT (or RFCOMM) from the Raspberry Pi's
 * external ADC (e.g. ADS1115 or MCP3008):
 * - Analog Input 1: Car Battery voltage & calibrated lead-acid percentage + LOW/CRITICAL alerts
 * - Analog Input 2: Car Fuel sender voltage & slosh-filtered percentage + configurable low-fuel threshold
 *
 * Strictly produces NO dummy/fake readings; channels stay in Awaiting BLE ADC state until
 * real readings arrive from the Raspberry Pi.
 */
object VisteonAnalogSensorManager {

    private const val PREFS_NAME = "visteon_analog_sensor_prefs"
    private const val KEY_LOW_FUEL_THRESHOLD = "low_fuel_threshold_pct"
    private const val KEY_ADC_PROFILE = "adc_profile"
    private const val KEY_BATT_DIVIDER = "batt_divider_ratio"
    private const val KEY_FUEL_EMPTY_V = "fuel_empty_v"
    private const val KEY_FUEL_FULL_V = "fuel_full_v"

    private val _state = MutableStateFlow(AnalogSensorsUiState())
    val state: StateFlow<AnalogSensorsUiState> = _state.asStateFlow()

    private val initialized = AtomicBoolean(false)
    private val batteryFilter = MedianEmaFilter(medianWindowSize = 3, emaAlpha = 0.30)
    private val fuelFilter = MedianEmaFilter(medianWindowSize = 5, emaAlpha = 0.20)

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        val app = context.applicationContext
        if (prefs == null) {
            prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        if (initialized.compareAndSet(false, true)) {
            val loadedConfig = loadConfig()
            _state.value = AnalogSensorsUiState(
                config = loadedConfig,
                fuel = AnalogFuelState(lowFuelThresholdPercent = loadedConfig.lowFuelThresholdPercent)
            )
            Timber.d("VisteonAnalogSensorManager initialized (lowFuelThreshold=%d%%)", loadedConfig.lowFuelThresholdPercent)
        }
    }

    /**
     * Updates the configurable low-fuel threshold (5..50%, default 20%) and persists it.
     * Re-evaluates active low-fuel state immediately if a real fuel reading already exists.
     */
    fun setLowFuelThreshold(thresholdPercent: Int) {
        val clamped = thresholdPercent.coerceIn(5, 50)
        prefs?.edit()?.putInt(KEY_LOW_FUEL_THRESHOLD, clamped)?.apply()

        synchronized(this) {
            val cur = _state.value
            val nextConfig = cur.config.copy(lowFuelThresholdPercent = clamped)
            val fuel = cur.fuel
            val updatedFuel = if (fuel.hasReading && fuel.fuelPercent != null) {
                evaluateFuelStateWithHysteresis(
                    prevFuel = fuel.copy(lowFuelThresholdPercent = clamped),
                    newPercent = fuel.fuelPercent,
                    threshold = clamped,
                    hysteresis = nextConfig.lowFuelHysteresisPercent
                )
            } else {
                fuel.copy(lowFuelThresholdPercent = clamped)
            }
            _state.value = cur.copy(
                config = nextConfig,
                fuel = updatedFuel
            )
        }
    }

    /**
     * Updates ADC calibration parameters (profile, divider ratio, fuel sender voltage range).
     */
    fun updateCalibration(transform: (AnalogSensorCalibrationConfig) -> AnalogSensorCalibrationConfig) {
        synchronized(this) {
            val next = transform(_state.value.config)
            saveConfig(next)
            batteryFilter.reset()
            fuelFilter.reset()
            _state.value = _state.value.copy(
                config = next,
                fuel = _state.value.fuel.copy(lowFuelThresholdPercent = next.lowFuelThresholdPercent)
            )
        }
    }

    /**
     * Processes a real inbound analog telemetry packet received over BLE/GATT or RFCOMM from the Raspberry Pi.
     * Accepts either raw ADC integers (`ch1RawAdc`, `ch2RawAdc`), ADC pin voltages (`ch1AdcVolts`, `ch2AdcVolts`),
     * or pre-divided battery voltage (`batteryVoltsOverride`), applying calibration and noise filtering.
     */
    fun onAnalogTelemetryReceived(
        ch1RawAdc: Int? = null,
        ch1AdcVolts: Double? = null,
        batteryVoltsOverride: Double? = null,
        ch2RawAdc: Int? = null,
        ch2AdcVolts: Double? = null,
        adcMaxOverride: Int? = null,
        vRefOverride: Double? = null,
        sourceTransport: String = "BLE_GATT",
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(this) {
            val cur = _state.value
            val cfg = cur.config
            val effectiveAdcMax = adcMaxOverride?.takeIf { it > 0 } ?: cfg.adcMaxCount
            val effectiveVRef = vRefOverride?.takeIf { it > 0.0 } ?: cfg.vRefVolts

            var nextBattery = cur.battery
            var nextFuel = cur.fuel

            // ---- Channel 1: Car Battery ----
            val resolvedCh1AdcV = ch1AdcVolts
                ?: ch1RawAdc?.let { AnalogSensorCalibration.rawAdcToAdcVoltage(it, effectiveAdcMax, effectiveVRef) }
            val rawBatteryV = batteryVoltsOverride
                ?: resolvedCh1AdcV?.let {
                    AnalogSensorCalibration.adcVoltageToBatteryVoltage(
                        adcVoltageV = it,
                        dividerRatio = cfg.batteryDividerRatio,
                        offsetV = cfg.batteryVoltageOffsetV
                    )
                }

            if (rawBatteryV != null) {
                val filteredV = batteryFilter.update(rawBatteryV)
                val roundedV = Math.round(filteredV * 100.0) / 100.0
                val pct = AnalogSensorCalibration.batteryVoltageToPercent(roundedV)
                val alert = AnalogSensorCalibration.evaluateBatteryAlert(roundedV, pct, cfg)
                nextBattery = AnalogBatteryState(
                    hasReading = true,
                    rawAdc = ch1RawAdc,
                    adcVoltageV = resolvedCh1AdcV?.let { Math.round(it * 1000.0) / 1000.0 },
                    filteredVoltageV = roundedV,
                    batteryPercent = pct,
                    alertLevel = alert,
                    sampleCount = cur.battery.sampleCount + 1L,
                    lastUpdatedMs = nowMs
                )
            }

            // ---- Channel 2: Car Fuel ----
            val resolvedCh2AdcV = ch2AdcVolts
                ?: ch2RawAdc?.let { AnalogSensorCalibration.rawAdcToAdcVoltage(it, effectiveAdcMax, effectiveVRef) }

            if (resolvedCh2AdcV != null) {
                val filteredFuelV = fuelFilter.update(resolvedCh2AdcV)
                val roundedFuelV = Math.round(filteredFuelV * 1000.0) / 1000.0
                val fuelPct = AnalogSensorCalibration.fuelVoltageToPercent(
                    senderVoltageV = filteredFuelV,
                    emptyVoltageV = cfg.fuelEmptyVoltageV,
                    fullVoltageV = cfg.fuelFullVoltageV
                )
                val baseFuel = cur.fuel.copy(
                    hasReading = true,
                    rawAdc = ch2RawAdc,
                    adcVoltageV = Math.round(resolvedCh2AdcV * 1000.0) / 1000.0,
                    filteredVoltageV = roundedFuelV,
                    fuelPercent = fuelPct,
                    lowFuelThresholdPercent = cfg.lowFuelThresholdPercent,
                    sampleCount = cur.fuel.sampleCount + 1L,
                    lastUpdatedMs = nowMs
                )
                nextFuel = evaluateFuelStateWithHysteresis(
                    prevFuel = baseFuel,
                    newPercent = fuelPct,
                    threshold = cfg.lowFuelThresholdPercent,
                    hysteresis = cfg.lowFuelHysteresisPercent
                )
            }

            _state.value = cur.copy(
                battery = nextBattery,
                fuel = nextFuel,
                lastSourceTransport = sourceTransport
            )
        }
    }

    /**
     * Resets live channel readings on transport disconnect so stale readings are never shown as live.
     */
    fun onTransportDisconnected() {
        synchronized(this) {
            batteryFilter.reset()
            fuelFilter.reset()
            val cur = _state.value
            _state.value = cur.copy(
                battery = AnalogBatteryState(),
                fuel = AnalogFuelState(lowFuelThresholdPercent = cur.config.lowFuelThresholdPercent),
                lastSourceTransport = null
            )
        }
    }

    private fun evaluateFuelStateWithHysteresis(
        prevFuel: AnalogFuelState,
        newPercent: Int,
        threshold: Int,
        hysteresis: Int
    ): AnalogFuelState {
        return when {
            !prevFuel.isLowFuel && newPercent < threshold -> {
                // Transition Normal -> Low Fuel: increment episode ID once to prevent duplicate alerts
                prevFuel.copy(
                    isLowFuel = true,
                    lowFuelAlertEpisodeId = prevFuel.lowFuelAlertEpisodeId + 1L
                )
            }

            prevFuel.isLowFuel && newPercent >= (threshold + hysteresis).coerceAtMost(100) -> {
                // Refueled / safely recovered above threshold + hysteresis
                prevFuel.copy(isLowFuel = false)
            }

            else -> prevFuel
        }
    }

    private fun loadConfig(): AnalogSensorCalibrationConfig {
        val p = prefs ?: return AnalogSensorCalibrationConfig()
        val profileName = p.getString(KEY_ADC_PROFILE, AdcHardwareProfile.ADS1115_16BIT.name)
        val profile = runCatching { AdcHardwareProfile.valueOf(profileName ?: "") }
            .getOrDefault(AdcHardwareProfile.ADS1115_16BIT)
        val threshold = p.getInt(KEY_LOW_FUEL_THRESHOLD, 20).coerceIn(5, 50)
        val divider = p.getFloat(KEY_BATT_DIVIDER, 5.54545f).toDouble()
        val emptyV = p.getFloat(KEY_FUEL_EMPTY_V, 0.40f).toDouble()
        val fullV = p.getFloat(KEY_FUEL_FULL_V, 2.80f).toDouble()
        return AnalogSensorCalibrationConfig(
            adcProfile = profile,
            adcMaxCount = profile.defaultMaxCount,
            vRefVolts = profile.defaultVRefVolts,
            batteryDividerRatio = divider,
            fuelEmptyVoltageV = emptyV,
            fuelFullVoltageV = fullV,
            lowFuelThresholdPercent = threshold
        )
    }

    private fun saveConfig(cfg: AnalogSensorCalibrationConfig) {
        prefs?.edit()
            ?.putString(KEY_ADC_PROFILE, cfg.adcProfile.name)
            ?.putInt(KEY_LOW_FUEL_THRESHOLD, cfg.lowFuelThresholdPercent)
            ?.putFloat(KEY_BATT_DIVIDER, cfg.batteryDividerRatio.toFloat())
            ?.putFloat(KEY_FUEL_EMPTY_V, cfg.fuelEmptyVoltageV.toFloat())
            ?.putFloat(KEY_FUEL_FULL_V, cfg.fuelFullVoltageV.toFloat())
            ?.apply()
    }
}
