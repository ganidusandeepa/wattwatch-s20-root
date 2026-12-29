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
    }
}
