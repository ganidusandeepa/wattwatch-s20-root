package io.github.fluxism.wattwatch.data.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelBatteryReportParserTest {

    @Test
    fun parsesBatteryHealthCisdBucketsUidStatsRootModulesAndKmods() {
        val raw = """
            SRC|power_supply/battery
            SRC|uid_cputime
            SRC|uid_io
            SRC|uid_time_in_state
            SRC|adb_modules
            SRC|/proc/modules
            BHEALTH|fg_asoc=87
            BHEALTH|battery_cycle=412
            BHEALTH|fg_fullcapnom=3680
            BHEALTH|batt_capacity_max=920
            BHEALTH|hv_charger_status=1
            BHEALTH|cisd_power_data=3 15000:12 25000:4 9000:30
            UID_CPU|10234: 1500000 500000
            UID_IO|10234 100 200 1048576 2097152 0 0 524288 0
            UID_FREQ|10234|4000|1000
            MOD|zygisk_lsposed|LSPosed|v1.9.3|LSPosed Developers|1|0|0
            MOD|disabled_mod|Old Tweak|v1.0|dev|0|0|0
            MOD|__root_daemons__|Root Daemons & Managers|live|Magisk / KernelSU / LSPosed|1|0|1
            MOD_PROC|zygisk_lsposed|1422|lspd|12400|48128|102400|51200
            MOD_PROC|__root_daemons__|980|magiskd|8200|10240|4096|2048
            KMOD|wlan 6144000 2 - Live 0x0000000000000000
            KMOD|exfat 102400 0 - Live 0x0000000000000000
        """.trimIndent()

        val report = KernelBatteryReportParser.parse(raw, isRoot = true, nowMs = 1234L)
        assertTrue(report.isRootAvailable)
        assertEquals(1234L, report.capturedAtMs)
        assertEquals(6, report.sourcesRead.size)

        // Hardware battery health
        assertEquals(87, report.batteryHealth.asocPct)
        assertEquals(412, report.batteryHealth.cycleCount)
        assertEquals(3680, report.batteryHealth.fullCapNomMah)
        assertEquals(92, report.batteryHealth.capacityMaxPct)
        assertEquals("1", report.batteryHealth.hvChargerStatus)
        assertEquals(3, report.batteryHealth.chargerPowerBuckets.size)
        assertEquals(25000, report.batteryHealth.chargerPowerBuckets[0].powerMw)
        assertEquals(4, report.batteryHealth.chargerPowerBuckets[0].count)

        // Merged per-UID kernel stats
        val uid = report.uidUsageByUid[10234]!!
        assertEquals(2000L, uid.totalCpuMs)
        assertEquals(1048576L + 524288L, uid.ioReadBytes)
        assertEquals(2097152L, uid.ioWriteBytes)
        assertEquals(4000L, uid.freqTotalMs)
        assertEquals(25.0, uid.highFreqPct, 0.01)

        // Root modules sorted by CPU desc
        assertEquals(3, report.rootModules.size)
        assertEquals("zygisk_lsposed", report.rootModules[0].id)
        assertEquals(12400L, report.rootModules[0].totalCpuMs)
        assertEquals(47.0, report.rootModules[0].totalRssMb, 0.1)
        assertTrue(report.rootModules[0].enabled)
        assertEquals("__root_daemons__", report.rootModules[1].id)
        assertTrue(report.rootModules[1].isCoreDaemon)
        assertFalse(report.rootModules[2].enabled)

        // Kernel modules sorted by size desc
        assertEquals(2, report.kernelModules.size)
        assertEquals("wlan", report.kernelModules[0].name)
        assertEquals(6144000L, report.kernelModules[0].sizeBytes)
    }

    @Test
    fun handlesEmptyOrNullSnapshotSafely() {
        val empty = KernelBatteryReportParser.parse(null, isRoot = false)
        assertFalse(empty.isRootAvailable)
        assertTrue(empty.rootModules.isEmpty())
        assertTrue(empty.uidUsageByUid.isEmpty())
        assertTrue(empty.kernelModules.isEmpty())
    }
}
