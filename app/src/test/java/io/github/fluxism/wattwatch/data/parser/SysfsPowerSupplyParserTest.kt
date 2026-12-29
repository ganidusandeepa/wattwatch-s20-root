package io.github.fluxism.wattwatch.data.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SysfsPowerSupplyParserTest {

    @Test
    fun parsesSamsungS20MinsOsSecBatteryAndUsbInputCharging() {
        val raw = """
            battery|type=Battery
            battery|status=Charging
            battery|temp=335
            battery|batt_voltage_now=4182000
            battery|batt_current_ua_now=2450000
            battery|voltage_now=4150000
            battery|current_now=2100
            battery|charge_counter=3215000
            max77705-fuelgauge|type=Battery
            max77705-fuelgauge|voltage_now=4180000
            max77705-fuelgauge|current_now=2400
            usb|type=USB_PD
            usb|online=1
            usb|voltage_now=9020000
            usb|current_now=2150000
            wireless|type=Wireless
            wireless|online=0
            wireless|voltage_now=12000000
            wireless|current_now=1000000
        """.trimIndent()

        val result = SysfsPowerSupplyParser.parse(raw)
        assertTrue(result.isFromSysfs)
        assertEquals("battery", result.batterySourceNode)
        assertEquals("Charging", result.batteryStatus)
        assertEquals(4.182, result.batteryVoltageVolts!!, 0.001)
        assertEquals(2450.0, result.batteryCurrentMa!!, 0.1)
        assertEquals(10.2459, result.batteryPowerWatts!!, 0.01)
        assertEquals(33.5, result.batteryTempC!!, 0.1)
        assertEquals(3215.0, result.chargeCounterMah!!, 0.1)

        // Online USB_PD chosen over offline wireless
        assertEquals("usb", result.inputSourceNode)
        assertEquals("USB-PD", result.inputSourceLabel)
        assertEquals(9.02, result.inputVoltageVolts!!, 0.01)
        assertEquals(2150.0, result.inputCurrentMa!!, 0.1)
        assertEquals(19.393, result.inputPowerWatts!!, 0.01)
    }

    @Test
    fun parsesSamsungSecBatteryMilliampAndExplicitMicroampQuirk() {
        val raw = """
            battery|type=Battery
            battery|status=Discharging
            battery|voltage_now=3890
            battery|current_now=-480
            battery|batt_current_ua_now=-482500
            usb|online=0
        """.trimIndent()

        val result = SysfsPowerSupplyParser.parse(raw)
        assertTrue(result.isFromSysfs)
        assertEquals("battery", result.batterySourceNode)
        assertEquals(3.89, result.batteryVoltageVolts!!, 0.001)
        // Prefers batt_current_ua_now for higher precision
        assertEquals(482.5, result.batteryCurrentMa!!, 0.1)
        assertEquals(true, result.batteryCurrentIsRawNegative)
        assertNull(result.inputPowerWatts)
    }

    @Test
    fun handlesDirectPowerNowNodeAndEmptyInput() {
        assertFalse(SysfsPowerSupplyParser.parse(null).isFromSysfs)
        assertFalse(SysfsPowerSupplyParser.parse("   ").isFromSysfs)

        val raw = """
            direct|online=1
            direct|power_now=24500000
        """.trimIndent()
        val result = SysfsPowerSupplyParser.parse(raw)
        assertNotNull(result.inputPowerWatts)
        assertEquals(24.5, result.inputPowerWatts!!, 0.01)
        assertEquals("Direct Charge", result.inputSourceLabel)
        assertTrue(result.isInputLiveMeasured)
    }

    @Test
    fun keepsSamsungAcStaticMaxLimitSeparateFromLiveInputAndParsesSecLive() {
        val raw = """
            battery|type=Battery
            battery|status=Charging
            battery|batt_voltage_now=4150000
            battery|batt_current_ua_now=3200000
            ac|type=Mains
            ac|online=1
            ac|voltage_max=11000000
            ac|current_max=3000000
            SEC_LIVE|[ 1234.567] sec_battery_sysfs: batt_current_ua_now - Input(8920mV, 2140mA), Output(3200mA), ISys(410mA)
        """.trimIndent()

        val result = SysfsPowerSupplyParser.parse(raw)
        assertTrue(result.isInputLiveMeasured)
        assertEquals(8.92, result.inputVoltageVolts!!, 0.01)
        assertEquals(2140.0, result.inputCurrentMa!!, 0.1)
        assertEquals(19.0888, result.inputPowerWatts!!, 0.01)
        assertEquals(410.0, result.sysLoadMa!!, 0.1)

        // Static 11V x 3A = 33W ceiling stored separately
        assertEquals(11.0, result.inputMaxVoltageVolts!!, 0.01)
        assertEquals(3000.0, result.inputMaxCurrentMa!!, 0.1)
        assertEquals(33.0, result.inputMaxPowerWatts!!, 0.01)

        // Without SEC_LIVE, static 33W limit must NOT be reported as live input
        val staticOnly = """
            ac|type=Mains
            ac|online=1
            ac|voltage_max=11000000
            ac|current_max=3000000
        """.trimIndent()
        val staticResult = SysfsPowerSupplyParser.parse(staticOnly)
        assertFalse(staticResult.isInputLiveMeasured)
        assertNull(staticResult.inputPowerWatts)
        assertEquals(33.0, staticResult.inputMaxPowerWatts!!, 0.01)
    }

    @Test
    fun parsesHvChargerStatusSecHvChargingEnabledAndAccStatus() {
        val raw = """
            battery|type=Battery
            battery|status=Charging
            battery|batt_voltage_now=4100000
            battery|batt_current_ua_now=3500000
            battery|hv_charger_status=3
            battery|charging_enabled=1
            battery|batt_slate_mode=0
            SEC_HV|[ 200.12] sec_battery_sysfs: HV_CHARGER_STATUS(3) pd max charge power(25000), max_charge_power(25000)
            ACC_STATUS|1|(5 101 70 75 false)|2000|battery/batt_slate_mode 0 1
        """.trimIndent()

        val result = SysfsPowerSupplyParser.parse(raw)
        assertEquals("3", result.hvChargerStatusCode)
        assertEquals("Super Fast 25W (SFC/PPS)", result.hvChargerLabel)
        assertEquals(25.0, result.pdMaxChargePowerWatts!!, 0.01)
        assertEquals(25.0, result.maxChargePowerWatts!!, 0.01)
        assertEquals(true, result.chargingEnabled)
        assertEquals(false, result.slateModeActive)
        assertTrue(result.accInstalled)
        assertTrue(result.accRunning)
        assertEquals("Pause 75% / Resume 70% · MCC 2000mA", result.accSummary)
    }
}
