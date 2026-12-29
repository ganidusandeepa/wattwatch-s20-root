package io.github.fluxism.wattwatch.data.parser

import kotlin.math.abs

/**
 * Parsed telemetry extracted from Linux `/sys/class/power_supply/` nodes
 * (optimized for Samsung Galaxy S20 / SC-51A `sec-battery`, `max77705-fuelgauge`,
 * `usb`, `pd`, `direct`, and `wireless` nodes, with generic AOSP/Qualcomm fallbacks).
 */
data class SysfsPowerTelemetry(
    val batteryVoltageVolts: Double? = null,
    val batteryCurrentMa: Double? = null,       // Unsigned magnitude; caller applies charge/discharge sign
    val batteryCurrentIsRawNegative: Boolean? = null,
    val batteryPowerWatts: Double? = null,      // Unsigned magnitude
    val batteryTempC: Double? = null,
    val chargeCounterMah: Double? = null,
    val batterySourceNode: String? = null,
    val batteryStatus: String? = null,
    val inputVoltageVolts: Double? = null,
    val inputCurrentMa: Double? = null,
    val inputPowerWatts: Double? = null,
    val inputSourceNode: String? = null,
    val inputSourceLabel: String? = null,
    val isInputLiveMeasured: Boolean = false,
    val sysLoadMa: Double? = null,
    val inputMaxVoltageVolts: Double? = null,
    val inputMaxCurrentMa: Double? = null,
    val inputMaxPowerWatts: Double? = null,
    val hvChargerStatusCode: String? = null,
    val hvChargerLabel: String? = null,
    val pdMaxChargePowerWatts: Double? = null,
    val maxChargePowerWatts: Double? = null,
    val chargingEnabled: Boolean? = null,
    val slateModeActive: Boolean? = null,
    val accInstalled: Boolean = false,
    val accRunning: Boolean = false,
    val accSummary: String? = null,
    val isFromSysfs: Boolean = false,
)

object SysfsPowerSupplyParser {

    /**
     * Fuel-gauge IC nodes talk more directly to the hardware ADC than the
     * aggregated `battery` virtual node on Samsung S20 (SC-51A / SM8250) and Qualcomm devices.
     */
    private val FUEL_GAUGE_PRIORITY = listOf(
        "battery",
        "sec-battery",
        "max77705-fuelgauge",
        "s2mu106-fuelgauge",
        "maxfg",
        "bms",
        "fg",
    )

    private val INPUT_SUPPLY_PRIORITY = listOf(
        "direct",
        "sec-direct-charger",
        "pd",
        "pdic-manager",
        "usb",
        "wireless",
        "wpc",
        "mfc-charger",
        "dc",
        "ac",
        "mains",
    )

    fun parse(raw: String?): SysfsPowerTelemetry {
        if (raw.isNullOrBlank()) return SysfsPowerTelemetry()

        val supplies = LinkedHashMap<String, MutableMap<String, String>>()
        var secLiveLine: String? = null
        var secHvLine: String? = null
        var accStatusLine: String? = null
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            when {
                trimmed.startsWith("SEC_LIVE|") -> {
                    secLiveLine = trimmed.removePrefix("SEC_LIVE|")
                    continue
                }
                trimmed.startsWith("SEC_HV|") -> {
                    secHvLine = trimmed.removePrefix("SEC_HV|")
                    continue
                }
                trimmed.startsWith("ACC_STATUS|") -> {
                    accStatusLine = trimmed.removePrefix("ACC_STATUS|")
                    continue
                }
            }
            val sep = trimmed.indexOf('|')
            if (sep <= 0) continue
            val supplyName = trimmed.substring(0, sep).trim()
            val kv = trimmed.substring(sep + 1)
            val eq = kv.indexOf('=')
            if (eq <= 0) continue
            val key = kv.substring(0, eq).trim().lowercase()
            val value = kv.substring(eq + 1).trim()
            if (value.isEmpty()) continue
            supplies.getOrPut(supplyName) { LinkedHashMap() }[key] = value
        }
        if (supplies.isEmpty() && secLiveLine == null && secHvLine == null && accStatusLine == null) {
            return SysfsPowerTelemetry()
        }

        // 1. Resolve battery / fuel-gauge readings
        val orderedBatteryNodes = buildList {
            for (name in FUEL_GAUGE_PRIORITY) {
                if (name in supplies) add(name)
            }
            for ((name, props) in supplies) {
                if (name !in this && props["type"]?.equals("Battery", ignoreCase = true) == true) {
                    add(name)
                }
            }
        }

        var battVoltageV: Double? = null
        var battCurrentMa: Double? = null
        var battCurrentNegative: Boolean? = null
        var battSourceNode: String? = null
        var battTempC: Double? = null
        var chargeCounterMah: Double? = null
        var battStatus: String? = null

        for (node in orderedBatteryNodes) {
            val props = supplies[node] ?: continue
            if (battStatus == null) {
                battStatus = props["status"]
            }
            if (battTempC == null) {
                val rawTemp = props["temp"]?.toDoubleOrNull()
                    ?: props["batt_temp"]?.toDoubleOrNull()
                if (rawTemp != null && rawTemp in -300.0..1000.0) {
                    battTempC = rawTemp / 10.0
                }
            }
            if (chargeCounterMah == null) {
                val rawCounter = props["charge_counter"]?.toLongOrNull()
                if (rawCounter != null && rawCounter > 0L && rawCounter != Long.MIN_VALUE) {
                    chargeCounterMah = if (rawCounter > 20_000L) rawCounter / 1000.0 else rawCounter.toDouble()
                }
            }
            if (battVoltageV == null) {
                // On MinsOS s20 (sec_battery_sysfs.c), batt_voltage_now is exact µV from max77705-fuelgauge
                val v = parseVoltageVolts(
                    props["batt_voltage_now"] ?: props["voltage_now"] ?: props["voltage_avg"]
                )
                if (v != null && v in 2.5..5.5) {
                    battVoltageV = v
                }
            }
            if (battCurrentMa == null) {
                // On MinsOS s20 (sec_battery_sysfs.c), batt_current_ua_now reads SEC_BATTERY_CURRENT_UA
                // directly from max77705-fuelgauge (whereas plain current_now may be mA or averaged).
                val uaExplicit = props["batt_current_ua_now"]?.toDoubleOrNull()
                    ?: props["batt_current_ua_avg"]?.toDoubleOrNull()
                val rawCurrent = uaExplicit
                    ?: props["current_now"]?.toDoubleOrNull()
                    ?: props["current_avg"]?.toDoubleOrNull()
                if (rawCurrent != null && rawCurrent != 0.0) {
                    val absMa = if (uaExplicit != null) {
                        abs(rawCurrent) / 1000.0
                    } else {
                        normalizeCurrentMa(abs(rawCurrent))
                    }
                    // Sanity filter: single-cell smartphone battery is 0..15A
                    if (absMa in 0.5..15_000.0) {
                        battCurrentMa = absMa
                        battCurrentNegative = rawCurrent < 0.0
                        battSourceNode = node
                    }
                }
            }
            if (battVoltageV != null && battCurrentMa != null && battSourceNode == null) {
                battSourceNode = node
            }
        }

        // If we got voltage from one node and current from another, still record the best node name
        if (battSourceNode == null && battVoltageV != null) {
            battSourceNode = orderedBatteryNodes.firstOrNull { supplies[it]?.containsKey("voltage_now") == true }
        }

        val battPowerW = if (battVoltageV != null && battCurrentMa != null) {
            (battVoltageV * battCurrentMa) / 1000.0
        } else null

        // 2. Resolve online charger / USB / PD / Wireless input readings
        val orderedInputNodes = buildList {
            for (name in INPUT_SUPPLY_PRIORITY) {
                if (name in supplies) add(name)
            }
            for ((name, props) in supplies) {
                if (name in this || name in orderedBatteryNodes) continue
                val type = props["type"]?.lowercase().orEmpty()
                if (type.contains("usb") || type.contains("wireless") || type.contains("mains") || type.contains("charger")) {
                    add(name)
                }
            }
        }

        var inputVoltageV: Double? = null
        var inputCurrentMa: Double? = null
        var inputPowerW: Double? = null
        var inputNode: String? = null
        var inputLabel: String? = null
        var isInputLive = false
        var sysLoadMa: Double? = null

        var maxVoltageV: Double? = null
        var maxCurrentMa: Double? = null
        var maxPowerW: Double? = null

        // Priority 1: Samsung sec_battery exact live Input(mV, mA), Output(mA), ISys(mA) from dmesg
        secLiveLine?.let { live ->
            val match = SEC_LIVE_REGEX.find(live)
            if (match != null) {
                val vinMv = match.groupValues[1].toDoubleOrNull() ?: 0.0
                val iinMa = match.groupValues[2].toDoubleOrNull() ?: 0.0
                val isysMa = match.groupValues[4].toDoubleOrNull() ?: 0.0
                if (vinMv in 3000.0..28000.0 && iinMa in 10.0..12000.0) {
                    val vVolts = vinMv / 1000.0
                    inputVoltageV = vVolts
                    inputCurrentMa = iinMa
                    inputPowerW = (vVolts * iinMa) / 1000.0
                    inputNode = "sec-battery"
                    inputLabel = "Live Charger"
                    isInputLive = true
                }
                if (isysMa in 1.0..10000.0) {
                    sysLoadMa = isysMa
                }
            }
        }

        // Priority 2: Scan power_supply nodes for live measurements AND record static max limits separately
        for (node in orderedInputNodes) {
            val props = supplies[node] ?: continue
            val online = props["online"]?.toIntOrNull()
            val present = props["present"]?.toIntOrNull()
            if (online == 0) continue
            if (online == null && present == 0) continue

            // Live measured values ONLY (never fall back to voltage_max / current_max!)
            val liveV = parseVoltageVolts(props["voltage_now"])?.takeIf { it in 3.0..28.0 }
            val liveI = parseCurrentMa(props["current_now"] ?: props["input_current_now"])?.takeIf { it in 10.0..12_000.0 }
            val liveP = parsePowerWatts(props["power_now"])?.takeIf { it in 0.1..150.0 }
                ?: if (liveV != null && liveI != null) (liveV * liveI) / 1000.0 else null

            if (!isInputLive && liveP != null) {
                inputVoltageV = liveV
                inputCurrentMa = liveI
                inputPowerW = liveP
                inputNode = node
                inputLabel = friendlyInputLabel(node, props["type"])
                isInputLive = true
            }

            // Static negotiated ceiling / limit (stored separately so UI clearly says "Max Limit")
            if (maxPowerW == null) {
                val mv = parseVoltageVolts(props["voltage_max"] ?: props["input_voltage_regulation"])
                    ?.takeIf { it in 3.0..28.0 }
                val mi = parseCurrentMa(props["input_current_limit"] ?: props["current_max"])
                    ?.takeIf { it in 10.0..12_000.0 }
                if (mv != null && mi != null) {
                    maxVoltageV = mv
                    maxCurrentMa = mi
                    maxPowerW = (mv * mi) / 1000.0
                    if (inputLabel == null) {
                        inputNode = node
                        inputLabel = friendlyInputLabel(node, props["type"])
                    }
                }
            }
        }

        // Decode Samsung hv_charger_status & SEC_HV dmesg negotiated PD power
        val battProps = supplies["battery"] ?: supplies["sec-battery"]
        val hvCode = battProps?.get("hv_charger_status")?.trim()
        var pdMaxPowerW: Double? = null
        var maxChargePowerW: Double? = null
        secHvLine?.let { hvLine ->
            val m = SEC_HV_REGEX.find(hvLine)
            if (m != null) {
                val pdMw = m.groupValues[2].toDoubleOrNull() ?: 0.0
                val maxMw = m.groupValues[3].toDoubleOrNull() ?: 0.0
                if (pdMw > 0.0) pdMaxPowerW = pdMw / 1000.0
                if (maxMw > 0.0) maxChargePowerW = maxMw / 1000.0
            }
        }
        val hvLabel = hvChargerLabel(hvCode)
        val chargingEnabled = battProps?.get("charging_enabled")?.toIntOrNull()?.let { it != 0 }
        val slateModeActive = battProps?.get("batt_slate_mode")?.toIntOrNull()?.let { it != 0 }

        var accInstalled = false
        var accRunning = false
        var accSummary: String? = null
        accStatusLine?.let { accLine ->
            accInstalled = true
            val parts = accLine.split('|')
            accRunning = parts.getOrNull(0)?.trim() == "1"
            val capRaw = parts.getOrNull(1)?.trim().orEmpty()
            val mccRaw = parts.getOrNull(2)?.trim().orEmpty()
            val summaryParts = ArrayList<String>()
            val capTokens = capRaw.removeSurrounding("(", ")").split(Regex("\\s+")).filter { it.isNotBlank() }
            if (capTokens.size >= 4) {
                summaryParts.add("Pause ${capTokens[3]}% / Resume ${capTokens[2]}%")
            }
            if (mccRaw.isNotBlank() && mccRaw != "0") {
                summaryParts.add("MCC ${mccRaw}mA")
            }
            accSummary = summaryParts.joinToString(" · ").ifBlank { null }
        }

        val hasData = battVoltageV != null || battCurrentMa != null || inputPowerW != null || maxPowerW != null
        return SysfsPowerTelemetry(
            batteryVoltageVolts = battVoltageV,
            batteryCurrentMa = battCurrentMa,
            batteryCurrentIsRawNegative = battCurrentNegative,
            batteryPowerWatts = battPowerW,
            batteryTempC = battTempC,
            chargeCounterMah = chargeCounterMah,
            batterySourceNode = battSourceNode,
            batteryStatus = battStatus,
            inputVoltageVolts = inputVoltageV,
            inputCurrentMa = inputCurrentMa,
            inputPowerWatts = inputPowerW,
            inputSourceNode = inputNode,
            inputSourceLabel = inputLabel,
            isInputLiveMeasured = isInputLive,
            sysLoadMa = sysLoadMa,
            inputMaxVoltageVolts = maxVoltageV,
            inputMaxCurrentMa = maxCurrentMa,
            inputMaxPowerWatts = maxPowerW,
            hvChargerStatusCode = hvCode,
            hvChargerLabel = hvLabel,
            pdMaxChargePowerWatts = pdMaxPowerW,
            maxChargePowerWatts = maxChargePowerW,
            chargingEnabled = chargingEnabled,
            slateModeActive = slateModeActive,
            accInstalled = accInstalled,
            accRunning = accRunning,
            accSummary = accSummary,
            isFromSysfs = hasData,
        )
    }

    internal fun parseVoltageVolts(raw: String?): Double? {
        val v = raw?.toDoubleOrNull() ?: return null
        val absV = abs(v)
        if (absV == 0.0) return null
        return when {
            absV > 100_000.0 -> absV / 1_000_000.0   // µV -> V
            absV > 100.0 -> absV / 1_000.0           // mV -> V
            else -> absV                              // already V
        }
    }

    internal fun parseCurrentMa(raw: String?): Double? {
        val v = raw?.toDoubleOrNull() ?: return null
        if (v == 0.0) return null
        return normalizeCurrentMa(abs(v))
    }

    private fun normalizeCurrentMa(absRaw: Double): Double {
        return if (absRaw > 15_000.0) {
            absRaw / 1000.0  // µA -> mA
        } else {
            absRaw           // already mA (common on Samsung sec-battery)
        }
    }

    internal fun parsePowerWatts(raw: String?): Double? {
        val v = raw?.toDoubleOrNull() ?: return null
        val absP = abs(v)
        if (absP == 0.0) return null
        return when {
            absP > 100_000.0 -> absP / 1_000_000.0   // µW -> W
            absP > 200.0 -> absP / 1_000.0           // mW -> W
            else -> absP                              // already W
        }
    }

    private fun friendlyInputLabel(node: String, type: String?): String {
        val n = node.lowercase()
        val t = type?.lowercase().orEmpty()
        return when {
            n.contains("direct") -> "Direct Charge"
            n.contains("wpc") || n.contains("wireless") || t.contains("wireless") -> "Wireless"
            n.contains("pd") || t.contains("pd") -> "USB-PD"
            n.contains("usb") || t.contains("usb") -> "USB"
            n.contains("ac") || n.contains("mains") || t.contains("mains") -> "AC"
            n.contains("charger") -> "Charger"
            else -> node
        }
    }

    fun hvChargerLabel(code: String?): String? = when (code?.trim()) {
        "0" -> "Normal (5V)"
        "1" -> "Fast 15W (AFC/PD)"
        "2" -> "Fast 20W (AFC 12V)"
        "3" -> "Super Fast 25W (SFC/PPS)"
        "4" -> "Super Fast 45W (SFC 2.0)"
        else -> null
    }

    private val SEC_LIVE_REGEX = Regex(
        """Input\((\d+)mV,\s*(\d+)mA\),\s*Output\((-?\d+)mA\),\s*ISys\((-?\d+)mA\)"""
    )

    private val SEC_HV_REGEX = Regex(
        """HV_CHARGER_STATUS\((\d+)\)\s+pd max charge power\((\d+)\),\s*max_charge_power\((\d+)\)"""
    )
}
