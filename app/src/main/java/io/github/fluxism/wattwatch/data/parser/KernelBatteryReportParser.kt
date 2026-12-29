package io.github.fluxism.wattwatch.data.parser

/**
 * Structured full battery usage report parsed from root kernel interfaces on Android /
 * Samsung Galaxy S20 (SC-51A, SM8250, Linux 4.19 / MinsOS).
 *
 * Note: SM8250 kernels do not expose per-app hardware power rails. CPU ticks, frequency-state
 * residency, I/O bytes, wakeup counts, and fuel-gauge telemetry are exact kernel counters;
 * per-app/per-module mAh attribution is derived proportionally from those counters + batterystats.
 */
data class ChargerPowerBucket(
    val powerMw: Int,
    val count: Int,
)

data class BatteryHealthSnapshot(
    val asocPct: Int? = null,
    val cycleCount: Int? = null,
    val fullCapNomMah: Int? = null,
    val capacityMaxPct: Int? = null,
    val hvChargerStatus: String? = null,
    val chargerPowerBuckets: List<ChargerPowerBucket> = emptyList(),
)

data class KernelUidUsage(
    val uid: Int,
    val userTimeUs: Long = 0L,
    val systemTimeUs: Long = 0L,
    val totalCpuMs: Long = 0L,
    val ioReadBytes: Long = 0L,
    val ioWriteBytes: Long = 0L,
    val freqTotalMs: Long = 0L,
    val freqHighMs: Long = 0L,
) {
    val totalIoBytes: Long get() = ioReadBytes + ioWriteBytes
    val highFreqPct: Double
        get() = if (freqTotalMs > 0L) (freqHighMs.toDouble() / freqTotalMs.toDouble()) * 100.0 else 0.0
}

data class RootModuleProcess(
    val pid: Int,
    val name: String,
    val cpuMs: Long = 0L,
    val rssKb: Long = 0L,
    val ioReadBytes: Long = 0L,
    val ioWriteBytes: Long = 0L,
) {
    val rssMb: Double get() = rssKb / 1024.0
    val totalIoBytes: Long get() = ioReadBytes + ioWriteBytes
}

data class RootModuleReport(
    val id: String,
    val name: String,
    val version: String = "",
    val author: String = "",
    val enabled: Boolean = true,
    val pendingRemove: Boolean = false,
    val matchedProcesses: List<RootModuleProcess> = emptyList(),
    val isCoreDaemon: Boolean = false,
) {
    val totalCpuMs: Long get() = matchedProcesses.sumOf { it.cpuMs }
    val totalRssMb: Double get() = matchedProcesses.sumOf { it.rssKb } / 1024.0
    val totalIoBytes: Long get() = matchedProcesses.sumOf { it.totalIoBytes }
}

data class LoadedKernelModule(
    val name: String,
    val sizeBytes: Long,
    val refCount: Int,
    val state: String,
)

data class KernelBatteryReport(
    val isRootAvailable: Boolean = false,
    val capturedAtMs: Long = 0L,
    val sourcesRead: List<String> = emptyList(),
    val batteryHealth: BatteryHealthSnapshot = BatteryHealthSnapshot(),
    val uidUsageByUid: Map<Int, KernelUidUsage> = emptyMap(),
    val rootModules: List<RootModuleReport> = emptyList(),
    val kernelModules: List<LoadedKernelModule> = emptyList(),
)

object KernelBatteryReportParser {

    fun parse(raw: String?, isRoot: Boolean = false, nowMs: Long = System.currentTimeMillis()): KernelBatteryReport {
        if (raw.isNullOrBlank()) {
            return KernelBatteryReport(isRootAvailable = isRoot, capturedAtMs = nowMs)
        }

        val sources = LinkedHashSet<String>()
        val healthProps = HashMap<String, String>()
        val uidMap = HashMap<Int, KernelUidUsage>()
        val modulesMap = LinkedHashMap<String, RootModuleBuilder>()
        val kernelModules = ArrayList<LoadedKernelModule>()

        for (rawLine in raw.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val sectionSep = line.indexOf('|')
            if (sectionSep <= 0) continue
            val section = line.substring(0, sectionSep)
            val payload = line.substring(sectionSep + 1)

            when (section) {
                "SRC" -> if (payload.isNotBlank()) sources.add(payload.trim())

                "BHEALTH" -> {
                    val eq = payload.indexOf('=')
                    if (eq > 0) {
                        val key = payload.substring(0, eq).trim().lowercase()
                        val value = payload.substring(eq + 1).trim()
                        if (value.isNotEmpty()) healthProps[key] = value
                    }
                }

                "UID_CPU" -> {
                    // Format: uid user_us system_us
                    val parts = payload.split(WHITESPACE_REGEX)
                    if (parts.size >= 3) {
                        val uid = parts[0].removeSuffix(":").toIntOrNull() ?: continue
                        val userUs = parts[1].toLongOrNull() ?: 0L
                        val sysUs = parts[2].toLongOrNull() ?: 0L
                        val existing = uidMap[uid] ?: KernelUidUsage(uid)
                        val totalMs = (userUs + sysUs) / 1000L
                        uidMap[uid] = existing.copy(
                            userTimeUs = userUs,
                            systemTimeUs = sysUs,
                            totalCpuMs = maxOf(existing.totalCpuMs, totalMs),
                        )
                    }
                }

                "UID_IO" -> {
                    // Android /proc/uid_io/stats:
                    // uid fg_rchar fg_wchar fg_rbytes fg_wbytes bg_rchar bg_wchar bg_rbytes bg_wbytes ...
                    val parts = payload.split(WHITESPACE_REGEX)
                    if (parts.size >= 9) {
                        val uid = parts[0].toIntOrNull() ?: continue
                        val fgRead = parts[3].toLongOrNull() ?: 0L
                        val fgWrite = parts[4].toLongOrNull() ?: 0L
                        val bgRead = parts[7].toLongOrNull() ?: 0L
                        val bgWrite = parts[8].toLongOrNull() ?: 0L
                        val existing = uidMap[uid] ?: KernelUidUsage(uid)
                        uidMap[uid] = existing.copy(
                            ioReadBytes = fgRead + bgRead,
                            ioWriteBytes = fgWrite + bgWrite,
                        )
                    }
                }

                "UID_FREQ" -> {
                    // Pre-aggregated by ForensicsUserService: uid|totalMs|highMs
                    val parts = payload.split('|')
                    if (parts.size >= 3) {
                        val uid = parts[0].toIntOrNull() ?: continue
                        val totalMs = parts[1].toLongOrNull() ?: 0L
                        val highMs = parts[2].toLongOrNull() ?: 0L
                        val existing = uidMap[uid] ?: KernelUidUsage(uid)
                        uidMap[uid] = existing.copy(
                            freqTotalMs = totalMs,
                            freqHighMs = highMs,
                            totalCpuMs = if (existing.totalCpuMs > 0L) existing.totalCpuMs else totalMs,
                        )
                    }
                }

                "MOD" -> {
                    // id|name|version|author|enabled(1/0)|remove(1/0)|core(1/0)
                    val parts = payload.split('|')
                    if (parts.size >= 6) {
                        val id = parts[0].trim()
                        if (id.isNotEmpty()) {
                            val builder = modulesMap.getOrPut(id) { RootModuleBuilder(id) }
                            builder.name = parts[1].trim().ifEmpty { id }
                            builder.version = parts[2].trim()
                            builder.author = parts[3].trim()
                            builder.enabled = parts[4].trim() != "0"
                            builder.pendingRemove = parts[5].trim() == "1"
                            builder.isCoreDaemon = parts.getOrNull(6)?.trim() == "1"
                        }
                    }
                }

                "MOD_PROC" -> {
                    // id|pid|name|cpuMs|rssKb|ioReadBytes|ioWriteBytes
                    val parts = payload.split('|')
                    if (parts.size >= 7) {
                        val id = parts[0].trim()
                        val pid = parts[1].toIntOrNull() ?: continue
                        val name = parts[2].trim().ifEmpty { "pid:$pid" }
                        val cpuMs = parts[3].toLongOrNull() ?: 0L
                        val rssKb = parts[4].toLongOrNull() ?: 0L
                        val ioR = parts[5].toLongOrNull() ?: 0L
                        val ioW = parts[6].toLongOrNull() ?: 0L
                        val builder = modulesMap.getOrPut(id) { RootModuleBuilder(id, name = id) }
                        builder.processes.add(
                            RootModuleProcess(
                                pid = pid,
                                name = name,
                                cpuMs = cpuMs,
                                rssKb = rssKb,
                                ioReadBytes = ioR,
                                ioWriteBytes = ioW,
                            )
                        )
                    }
                }

                "KMOD" -> {
                    // /proc/modules: name size refcount deps state addr
                    val parts = payload.split(WHITESPACE_REGEX)
                    if (parts.size >= 5) {
                        val name = parts[0].trim()
                        val size = parts[1].toLongOrNull() ?: 0L
                        val refs = parts[2].toIntOrNull() ?: 0
                        val state = parts[4].trim()
                        if (name.isNotEmpty()) {
                            kernelModules.add(LoadedKernelModule(name, size, refs, state))
                        }
                    }
                }
            }
        }

        val batteryHealth = BatteryHealthSnapshot(
            asocPct = healthProps["fg_asoc"]?.toIntOrNull()?.takeIf { it in 1..100 },
            cycleCount = (healthProps["battery_cycle"] ?: healthProps["fg_cycle"])?.toIntOrNull()?.takeIf { it >= 0 },
            fullCapNomMah = healthProps["fg_fullcapnom"]?.toIntOrNull()?.let { rawVal ->
                if (rawVal > 20_000) rawVal / 1000 else rawVal
            }?.takeIf { it > 100 },
            capacityMaxPct = healthProps["batt_capacity_max"]?.toIntOrNull()?.let { rawVal ->
                if (rawVal > 100) rawVal / 10 else rawVal
            }?.takeIf { it in 1..100 },
            hvChargerStatus = healthProps["hv_charger_status"]?.takeIf { it.isNotBlank() },
            chargerPowerBuckets = parseCisdPowerData(healthProps["cisd_power_data"]),
        )

        val sortedModules = modulesMap.values
            .map { it.build() }
            .sortedWith(
                compareByDescending<RootModuleReport> { it.totalCpuMs }
                    .thenByDescending { it.matchedProcesses.size }
                    .thenByDescending { it.totalRssMb }
                    .thenBy { it.name.lowercase() }
            )

        return KernelBatteryReport(
            isRootAvailable = isRoot,
            capturedAtMs = nowMs,
            sourcesRead = sources.toList(),
            batteryHealth = batteryHealth,
            uidUsageByUid = uidMap,
            rootModules = sortedModules,
            kernelModules = kernelModules.sortedByDescending { it.sizeBytes },
        )
    }

    /**
     * Parses Samsung `cisd_power_data` format from `sec_battery_sysfs.c`:
     * `<bucket_count> <power_mw>:<count> <power_mw>:<count> ...`
     */
    internal fun parseCisdPowerData(raw: String?): List<ChargerPowerBucket> {
        if (raw.isNullOrBlank()) return emptyList()
        val tokens = raw.trim().split(WHITESPACE_REGEX)
        val result = ArrayList<ChargerPowerBucket>()
        for (token in tokens) {
            val colon = token.indexOf(':')
            if (colon <= 0) continue
            val mw = token.substring(0, colon).toIntOrNull() ?: continue
            val count = token.substring(colon + 1).toIntOrNull() ?: continue
            if (mw > 0 && count > 0) {
                result.add(ChargerPowerBucket(powerMw = mw, count = count))
            }
        }
        return result.sortedByDescending { it.powerMw }
    }

    fun formatBytes(bytes: Long): String {
        val abs = if (bytes < 0) 0L else bytes
        return when {
            abs >= 1_073_741_824L -> "${"%.2f".format(abs / 1_073_741_824.0)} GB"
            abs >= 1_048_576L -> "${"%.1f".format(abs / 1_048_576.0)} MB"
            abs >= 1024L -> "${"%.0f".format(abs / 1024.0)} KB"
            else -> "$abs B"
        }
    }

    private class RootModuleBuilder(
        val id: String,
        var name: String = id,
        var version: String = "",
        var author: String = "",
        var enabled: Boolean = true,
        var pendingRemove: Boolean = false,
        var isCoreDaemon: Boolean = false,
        val processes: MutableList<RootModuleProcess> = ArrayList(),
    ) {
        fun build() = RootModuleReport(
            id = id,
            name = name,
            version = version,
            author = author,
            enabled = enabled,
            pendingRemove = pendingRemove,
            matchedProcesses = processes.sortedByDescending { it.cpuMs },
            isCoreDaemon = isCoreDaemon,
        )
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
}
