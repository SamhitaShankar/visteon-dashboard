package org.maplibre.navigation.android.example.visteon.sensors

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Supported external ADC hardware profiles for Raspberry Pi (which lacks an on-board ADC).
 */
enum class AdcHardwareProfile(
    val displayName: String,
    val defaultMaxCount: Int,
    val defaultVRefVolts: Double
) {
    ADS1115_16BIT("ADS1115 (16-bit I2C, ±4.096V)", 32767, 4.096),
    MCP3008_10BIT("MCP3008 (10-bit SPI, 3.3V)", 1023, 3.3),
    GENERIC_12BIT("12-bit External ADC (3.3V)", 4095, 3.3)
}

/**
 * Calibration parameters for Analog Input 1 (Car Battery) and Analog Input 2 (Car Fuel).
 */
data class AnalogSensorCalibrationConfig(
    val adcProfile: AdcHardwareProfile = AdcHardwareProfile.ADS1115_16BIT,
    val adcMaxCount: Int = adcProfile.defaultMaxCount,
    val vRefVolts: Double = adcProfile.defaultVRefVolts,
    // Channel 1: 12V battery voltage divider e.g. R1=100k, R2=22k => (100+22)/22 = 5.545
    val batteryDividerRatio: Double = 5.54545,
    val batteryVoltageOffsetV: Double = 0.0,
    val lowBatteryVoltageV: Double = 12.0,
    val criticalBatteryVoltageV: Double = 11.6,
    val lowBatteryPercent: Int = 30,
    val criticalBatteryPercent: Int = 15,
    // Channel 2: Fuel sender calibrated voltage range (supports both normal empty<full and inverted empty>full)
    val fuelEmptyVoltageV: Double = 0.40,
    val fuelFullVoltageV: Double = 2.80,
    val lowFuelThresholdPercent: Int = 20,
    val lowFuelHysteresisPercent: Int = 3
)

enum class BatteryAlertLevel(val label: String) {
    NO_DATA("Awaiting BLE ADC"),
    CRITICAL("CRITICAL BATTERY"),
    LOW("LOW BATTERY"),
    NORMAL("Normal"),
    CHARGING("Alternator Charging"),
    OVERVOLTAGE("OVERVOLTAGE")
}

data class AnalogBatteryState(
    val hasReading: Boolean = false,
    val rawAdc: Int? = null,
    val adcVoltageV: Double? = null,
    val filteredVoltageV: Double? = null,
    val batteryPercent: Int? = null,
    val alertLevel: BatteryAlertLevel = BatteryAlertLevel.NO_DATA,
    val sampleCount: Long = 0L,
    val lastUpdatedMs: Long? = null
)

data class AnalogFuelState(
    val hasReading: Boolean = false,
    val rawAdc: Int? = null,
    val adcVoltageV: Double? = null,
    val filteredVoltageV: Double? = null,
    val fuelPercent: Int? = null,
    val lowFuelThresholdPercent: Int = 20,
    val isLowFuel: Boolean = false,
    val lowFuelAlertEpisodeId: Long = 0L,
    val sampleCount: Long = 0L,
    val lastUpdatedMs: Long? = null
)

data class AnalogSensorsUiState(
    val config: AnalogSensorCalibrationConfig = AnalogSensorCalibrationConfig(),
    val battery: AnalogBatteryState = AnalogBatteryState(),
    val fuel: AnalogFuelState = AnalogFuelState(),
    val lastSourceTransport: String? = null
)

/**
 * Rolling median + Exponential Moving Average filter to suppress automotive electrical noise
 * (alternator ripple on Channel 1) and fuel tank slosh (Channel 2).
 */
class MedianEmaFilter(
    private val medianWindowSize: Int = 5,
    private val emaAlpha: Double = 0.25
) {
    private val window = ArrayDeque<Double>()
    private var emaValue: Double? = null

    fun reset() {
        window.clear()
        emaValue = null
    }

    fun update(sample: Double): Double {
        window.addLast(sample)
        while (window.size > medianWindowSize) {
            window.removeFirst()
        }
        val sorted = window.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        }
        val prev = emaValue
        val next = if (prev == null) median else (emaAlpha * median) + ((1.0 - emaAlpha) * prev)
        emaValue = next
        return next
    }
}

/**
 * Pure conversion & calibration math for Channel 1 (Car Battery) and Channel 2 (Car Fuel).
 */
object AnalogSensorCalibration {

    // Standard 12V lead-acid automotive battery resting voltage -> State of Charge (%)
    private val LEAD_ACID_SOC_POINTS = listOf(
        11.40 to 0.0,
        11.60 to 15.0,
        11.80 to 25.0,
        12.00 to 50.0,
        12.20 to 70.0,
        12.40 to 85.0,
        12.65 to 100.0
    )

    fun rawAdcToAdcVoltage(rawAdc: Int, adcMaxCount: Int, vRefVolts: Double): Double {
        require(adcMaxCount > 0) { "adcMaxCount must be > 0" }
        require(vRefVolts > 0.0) { "vRefVolts must be > 0" }
        val clamped = rawAdc.coerceIn(0, adcMaxCount)
        return (clamped.toDouble() / adcMaxCount.toDouble()) * vRefVolts
    }

    fun adcVoltageToBatteryVoltage(
        adcVoltageV: Double,
        dividerRatio: Double,
        offsetV: Double = 0.0
    ): Double {
        return (adcVoltageV * dividerRatio + offsetV).coerceAtLeast(0.0)
    }

    /**
     * Converts actual 12V car battery voltage into calibrated SoC percentage using piecewise-linear
     * lead-acid curve (never treats raw ADC or linear 0..16V as percentage).
     */
    fun batteryVoltageToPercent(actualVoltageV: Double): Int {
        if (actualVoltageV <= LEAD_ACID_SOC_POINTS.first().first) return 0
        if (actualVoltageV >= LEAD_ACID_SOC_POINTS.last().first) return 100

        for (i in 0 until LEAD_ACID_SOC_POINTS.lastIndex) {
            val (v0, p0) = LEAD_ACID_SOC_POINTS[i]
            val (v1, p1) = LEAD_ACID_SOC_POINTS[i + 1]
            if (actualVoltageV in v0..v1) {
                val frac = (actualVoltageV - v0) / (v1 - v0)
                return (p0 + frac * (p1 - p0)).roundToInt().coerceIn(0, 100)
            }
        }
        return 100
    }

    fun evaluateBatteryAlert(
        actualVoltageV: Double,
        batteryPercent: Int,
        config: AnalogSensorCalibrationConfig
    ): BatteryAlertLevel {
        return when {
            actualVoltageV >= 14.80 -> BatteryAlertLevel.OVERVOLTAGE
            actualVoltageV >= 13.40 -> BatteryAlertLevel.CHARGING
            actualVoltageV <= config.criticalBatteryVoltageV || batteryPercent <= config.criticalBatteryPercent ->
                BatteryAlertLevel.CRITICAL
            actualVoltageV <= config.lowBatteryVoltageV || batteryPercent <= config.lowBatteryPercent ->
                BatteryAlertLevel.LOW
            else -> BatteryAlertLevel.NORMAL
        }
    }

    /**
     * Converts calibrated ADC voltage from fuel sender into 0..100% fuel level.
     * Automatically supports both normal (emptyV < fullV) and inverted (emptyV > fullV) senders.
     */
    fun fuelVoltageToPercent(
        senderVoltageV: Double,
        emptyVoltageV: Double,
        fullVoltageV: Double
    ): Int {
        val span = fullVoltageV - emptyVoltageV
        if (abs(span) < 0.01) return 0
        val ratio = (senderVoltageV - emptyVoltageV) / span
        return (ratio * 100.0).roundToInt().coerceIn(0, 100)
    }
}
