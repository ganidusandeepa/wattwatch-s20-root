package io.github.fluxism.wattwatch.shizuku

import android.app.IActivityManager
import android.app.usage.IUsageStatsManager
import android.os.IDeviceIdleController
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.ServiceManager
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.Keep
import com.android.internal.app.IAppOpsService
import io.github.fluxism.wattwatch.data.parser.SuspendedPackagesParser
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService executing directly under UID 2000 (ADB shell) or UID 0 (root).
 *
 * Uses direct Binder IPC (IActivityManager, IUsageStatsManager, IAppOpsService, IDeviceIdleController)
 * and IBinder.dump() over ParcelFileDescriptor pipes to bypass the 1 MB Binder transaction cap
 * without spawning shell subprocesses for system dumps.
 */
@Keep
class ForensicsUserService() : IForensicsService.Stub() {

    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "wattwatch-pipe-io").apply { isDaemon = true }
    }

    private val activityManager: IActivityManager? by lazy {
        ServiceManager.getService("activity")?.let { IActivityManager.Stub.asInterface(it) }
    }

    private val usageStatsManager: IUsageStatsManager? by lazy {
        ServiceManager.getService("usagestats")?.let { IUsageStatsManager.Stub.asInterface(it) }
    }

    private val appOpsService: IAppOpsService? by lazy {
        ServiceManager.getService("appops")?.let { IAppOpsService.Stub.asInterface(it) }
    }

    private val deviceIdleController: IDeviceIdleController? by lazy {
        ServiceManager.getService("deviceidle")?.let { IDeviceIdleController.Stub.asInterface(it) }
    }

    override fun destroy() {
        ioExecutor.shutdownNow()
        exitProcess(0)
    }

    override fun getPrivilegeUid(): Int = Process.myUid()

    override fun dumpServicePipe(serviceName: String, args: Array<String>?): ParcelFileDescriptor? {
        val binder = ServiceManager.getService(serviceName) ?: return null
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val dumpArgs = args ?: emptyArray()

        ioExecutor.execute {
            try {
                writeFd.use { fd ->
                    binder.dump(fd.fileDescriptor, dumpArgs)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "dumpServicePipe failed for $serviceName", t)
                runCatching { writeFd.close() }
            }
        }
        return readFd
    }

    override fun getRunningProcesses(): List<ProcessSnapshot> {
        val am = activityManager ?: return emptyList()
        val running = runCatching { am.runningAppProcesses }.getOrNull() ?: return emptyList()
        if (running.isEmpty()) return emptyList()

        // Batch PIDs in chunks of 40 to keep Binder transactions lean and fast
        val pssMap = HashMap<Int, Triple<Int, Int, Int>>(running.size)
        val pids = running.map { it.pid }
        for (chunk in pids.chunked(40)) {
            val memInfos = runCatching { am.getProcessMemoryInfo(chunk.toIntArray()) }.getOrNull()
            if (memInfos != null && memInfos.size == chunk.size) {
                for (i in chunk.indices) {
                    val info = memInfos[i]
                    pssMap[chunk[i]] = Triple(
                        info.totalPss,
                        info.totalPrivateDirty,
                        info.totalSharedDirty
                    )
                }
            }
        }

        return running.map { proc ->
            val mem = pssMap[proc.pid]
            ProcessSnapshot(
                pid = proc.pid,
                uid = proc.uid,
                processName = proc.processName ?: "unknown",
                pkgList = proc.pkgList?.toList() ?: emptyList(),
                importance = proc.importance,
                totalPssKb = mem?.first ?: 0,
                totalPrivateDirtyKb = mem?.second ?: 0,
                totalSharedDirtyKb = mem?.third ?: 0,
            )
        }
    }

    override fun getStandbyBucketsPipe(): ParcelFileDescriptor? {
        return runCommandToPipe(listOf("am", "get-standby-bucket"))
    }

    override fun getSystemPowerWhitelist(): Array<String> {
        return runCatching { deviceIdleController?.systemPowerWhitelist ?: emptyArray() }
            .getOrDefault(emptyArray())
    }

    override fun getUserPowerWhitelist(): Array<String> {
        return runCatching { deviceIdleController?.userPowerWhitelist ?: emptyArray() }
            .getOrDefault(emptyArray())
    }

    override fun readLogsPipe(buffer: String, tailLines: Int): ParcelFileDescriptor? {
        val safeBuffer = when (buffer) {
            "crash", "events", "system", "main" -> buffer
            else -> "crash"
        }
        val clampedLines = tailLines.coerceIn(20, 600)
        return runCommandToPipe(
            listOf("logcat", "-b", safeBuffer, "-d", "-v", "threadtime", "-t", clampedLines.toString())
        )
    }

    override fun readProcessLogs(pid: Int, uid: Int, processName: String): String? {
        if (pid <= 0 || uid < 0) return null
        // The process list may have changed while the sheet was open.
        val running = activityManager?.runningAppProcesses ?: return null
        if (running.none { it.pid == pid && it.uid == uid && it.processName == processName }) return null

        val (exit, output) = runCommandCaptureWithExit(
            listOf("logcat", "-d", "-v", "threadtime", "--pid=$pid", "--uid=$uid", "-t", "80")
        )
        if (exit != 0) return null
        // Keep even large multiline messages well below the Binder transaction limit.
        return output.lineSequence()
            .filterNot { it.startsWith("--------- beginning of ") || it.startsWith("--------- switch to ") }
            .joinToString("\n").trimEnd().takeLast(32_768)
    }

    override fun readKernelWakeupsPipe(): ParcelFileDescriptor? {
        val wakeupDir = File("/sys/class/wakeup")
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        ioExecutor.execute {
            try {
                FileOutputStream(writeFd.fileDescriptor).bufferedWriter().use { out ->
                    if (wakeupDir.exists() && wakeupDir.canRead()) {
                        wakeupDir.listFiles()?.forEach { entry ->
                            if (entry.isDirectory) {
                                val name = readSysFile(File(entry, "name")) ?: return@forEach
                                val activeCount = readSysFile(File(entry, "active_count")) ?: "0"
                                val totalTimeMs = readSysFile(File(entry, "total_time_ms")) ?: "0"
                                val maxTimeMs = readSysFile(File(entry, "max_time_ms")) ?: "0"
                                val activeTimeMs = readSysFile(File(entry, "active_time_ms")) ?: "0"
                                out.write("$name|$activeCount|$totalTimeMs|$maxTimeMs|$activeTimeMs\n")
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "readKernelWakeupsPipe failed", t)
            } finally {
                runCatching { writeFd.close() }
            }
        }
        return readFd
    }

    override fun readPowerSupplySnapshot(): String? {
        val powerSupplyDir = File("/sys/class/power_supply")
        if (!powerSupplyDir.exists() || !powerSupplyDir.canRead()) return null
        val entries = powerSupplyDir.listFiles() ?: return null
        if (entries.isEmpty()) return null

        val sb = StringBuilder(2048)
        for (entry in entries) {
            if (!entry.isDirectory) continue
            val supplyName = entry.name ?: continue
            for (key in POWER_SUPPLY_KEYS) {
                val value = readSysFile(File(entry, key))
                if (!value.isNullOrEmpty()) {
                    sb.append(supplyName).append('|').append(key).append('=').append(value).append('\n')
                }
            }
            if (sb.length > 32_768) break
        }
        return if (sb.isNotEmpty()) sb.toString() else null
    }

    override fun readKernelDiagnosticsSnapshot(): String? {
        val sb = StringBuilder(16_384)
        val maxLen = 220_000

        // 1. Samsung / AOSP hardware battery health & charger power history
        val battDir = File("/sys/class/power_supply/battery")
        if (battDir.exists() && battDir.canRead()) {
            var gotHealth = false
            for (key in BATTERY_HEALTH_KEYS) {
                val value = readSysFile(File(battDir, key))
                if (!value.isNullOrEmpty()) {
                    sb.append("BHEALTH|").append(key).append('=').append(value).append('\n')
                    gotHealth = true
                }
            }
            if (gotHealth) sb.append("SRC|power_supply/battery\n")
        }

        // 2. Kernel per-UID CPU time (/proc/uid_cputime/show_uid_stat)
        val uidCpuFile = File("/proc/uid_cputime/show_uid_stat")
        if (uidCpuFile.canRead()) {
            val lines = runCatching { uidCpuFile.useLines { it.take(400).toList() } }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) {
                sb.append("SRC|uid_cputime\n")
                for (line in lines) {
                    if (sb.length >= maxLen) break
                    if (line.isNotBlank()) sb.append("UID_CPU|").append(line.trim()).append('\n')
                }
            }
        }

        // 3. Kernel per-UID I/O accounting (/proc/uid_io/stats)
        val uidIoFile = File("/proc/uid_io/stats")
        if (uidIoFile.canRead() && sb.length < maxLen) {
            val lines = runCatching { uidIoFile.useLines { it.take(400).toList() } }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) {
                sb.append("SRC|uid_io\n")
                for (line in lines) {
                    if (sb.length >= maxLen) break
                    if (line.isNotBlank()) sb.append("UID_IO|").append(line.trim()).append('\n')
                }
            }
        }

        // 4. Kernel per-UID CPU frequency time (/proc/uid_time_in_state), pre-aggregated
        val freqFile = File("/proc/uid_time_in_state")
        if (freqFile.canRead() && sb.length < maxLen) {
            runCatching {
                freqFile.bufferedReader().use { reader ->
                    val header = reader.readLine() ?: return@runCatching
                    val headerTokens = header.trim().split(Regex("\\s+")).drop(1)
                    val freqs = headerTokens.mapNotNull { it.toLongOrNull() }
                    if (freqs.isEmpty()) return@runCatching
                    val maxFreq = freqs.maxOrNull() ?: return@runCatching
                    val highThreshold = (maxFreq * 0.65).toLong()
                    sb.append("SRC|uid_time_in_state\n")
                    var count = 0
                    while (count < 400 && sb.length < maxLen) {
                        val line = reader.readLine() ?: break
                        val tokens = line.trim().split(Regex("\\s+"))
                        if (tokens.size < 2) continue
                        val uid = tokens[0].removeSuffix(":").toIntOrNull() ?: continue
                        var totalMs = 0L
                        var highMs = 0L
                        val limit = minOf(freqs.size, tokens.size - 1)
                        for (i in 0 until limit) {
                            val timeMs = (tokens[i + 1].toLongOrNull() ?: 0L) * 10L
                            if (timeMs > 0L) {
                                totalMs += timeMs
                                if (freqs[i] >= highThreshold) highMs += timeMs
                            }
                        }
                        if (totalMs > 0L) {
                            sb.append("UID_FREQ|").append(uid).append('|').append(totalMs).append('|').append(highMs).append('\n')
                            count++
                        }
                    }
                }
            }
        }

        // 5. Root modules (Magisk / KernelSU / APatch) & matched live daemons
        if (sb.length < maxLen) {
            appendRootModulesSnapshot(sb, maxLen)
        }

        // 6. Loaded kernel modules (/proc/modules)
        val kmodFile = File("/proc/modules")
        if (kmodFile.canRead() && sb.length < maxLen) {
            val lines = runCatching { kmodFile.useLines { it.take(150).toList() } }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) {
                sb.append("SRC|/proc/modules\n")
                for (line in lines) {
                    if (sb.length >= maxLen) break
                    if (line.isNotBlank()) sb.append("KMOD|").append(line.trim()).append('\n')
                }
            }
        }

        return if (sb.isNotEmpty()) sb.toString() else null
    }

    override fun setChargingEnabled(enabled: Boolean): Boolean {
        val node = File("/sys/class/power_supply/battery/charging_enabled")
        if (!node.exists()) return false
        return runCatching {
            node.writeText(if (enabled) "1" else "0")
            true
        }.getOrDefault(false)
    }

    private fun appendRootModulesSnapshot(sb: StringBuilder, maxLen: Int) {
        val modulesDir = File("/data/adb/modules")
        val moduleIds = LinkedHashSet<String>()
        if (modulesDir.exists() && modulesDir.canRead()) {
            val dirs = modulesDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            if (dirs.isNotEmpty()) {
                sb.append("SRC|adb_modules\n")
                for (dir in dirs) {
                    if (sb.length >= maxLen) break
                    val id = dir.name ?: continue
                    moduleIds.add(id)
                    val prop = parseModuleProp(File(dir, "module.prop"))
                    val name = sanitizePipe(prop["name"] ?: id)
                    val version = sanitizePipe(prop["version"] ?: "")
                    val author = sanitizePipe(prop["author"] ?: "")
                    val enabled = if (File(dir, "disable").exists()) "0" else "1"
                    val remove = if (File(dir, "remove").exists()) "1" else "0"
                    sb.append("MOD|").append(sanitizePipe(id)).append('|')
                        .append(name).append('|')
                        .append(version).append('|')
                        .append(author).append('|')
                        .append(enabled).append('|')
                        .append(remove).append("|0\n")
                }
            }
        }

        val procDir = File("/proc")
        if (!procDir.canRead() || sb.length >= maxLen) return
        val clkTck = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
        var coreHeaderEmitted = false

        val pidDirs = procDir.listFiles() ?: return
        for (pidDir in pidDirs) {
            if (sb.length >= maxLen) break
            val pid = pidDir.name?.toIntOrNull() ?: continue
            if (pid <= 1) continue

            val cmdline = runCatching {
                val f = File(pidDir, "cmdline")
                if (!f.canRead()) return@runCatching ""
                f.readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ').trim()
            }.getOrDefault("")
            val exeTarget = runCatching {
                File(pidDir, "exe").canonicalPath
            }.getOrDefault("")

            var matchedModuleId: String? = null
            var isCore = false

            // Check exe & cmdline first (cheap)
            val probe = "$exeTarget $cmdline"
            if (probe.contains("/data/adb/modules/")) {
                val after = probe.substringAfter("/data/adb/modules/")
                val candidate = after.substringBefore('/').substringBefore(' ').trim()
                if (candidate.isNotEmpty()) matchedModuleId = candidate
            } else if (moduleIds.isNotEmpty()) {
                for (id in moduleIds) {
                    if (id.length >= 3 && (exeTarget.contains("/$id/") || cmdline.contains("/$id/"))) {
                        matchedModuleId = id
                        break
                    }
                }
            }

            if (matchedModuleId == null) {
                val lowName = cmdline.substringBefore(' ').substringAfterLast('/').lowercase()
                if (CORE_ROOT_DAEMONS.any { lowName == it || lowName.startsWith("$it:") }) {
                    matchedModuleId = CORE_ROOT_MODULE_ID
                    isCore = true
                }
            }

            if (matchedModuleId == null) continue

            if (isCore && !coreHeaderEmitted) {
                sb.append("MOD|").append(CORE_ROOT_MODULE_ID)
                    .append("|Root Daemons & Managers|live|Magisk / KernelSU / LSPosed|1|0|1\n")
                coreHeaderEmitted = true
            }

            val cpuMs = readProcCpuMs(File(pidDir, "stat"), clkTck)
            val rssKb = readProcRssKb(File(pidDir, "status"))
            val (ioRead, ioWrite) = readProcIoBytes(File(pidDir, "io"))
            val shortName = sanitizePipe(
                cmdline.substringBefore(' ').substringAfterLast('/').ifBlank {
                    exeTarget.substringAfterLast('/').ifBlank { "pid:$pid" }
                }
            )
            sb.append("MOD_PROC|").append(sanitizePipe(matchedModuleId)).append('|')
                .append(pid).append('|')
                .append(shortName).append('|')
                .append(cpuMs).append('|')
                .append(rssKb).append('|')
                .append(ioRead).append('|')
                .append(ioWrite).append('\n')
        }
    }

    private fun parseModuleProp(file: File): Map<String, String> {
        if (!file.canRead()) return emptyMap()
        val map = HashMap<String, String>()
        runCatching {
            file.useLines { lines ->
                lines.take(40).forEach { line ->
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        val k = line.substring(0, eq).trim().lowercase()
                        val v = line.substring(eq + 1).trim()
                        if (v.isNotEmpty()) map[k] = v
                    }
                }
            }
        }
        return map
    }

    private fun readProcCpuMs(statFile: File, clkTck: Long): Long {
        val text = readSysFile(statFile) ?: return 0L
        val closeParen = text.lastIndexOf(')')
        if (closeParen <= 0 || closeParen + 2 >= text.length) return 0L
        val fields = text.substring(closeParen + 2).trim().split(Regex("\\s+"))
        // After ')': index 0=state, ..., 11=utime, 12=stime
        if (fields.size <= 12) return 0L
        val utime = fields[11].toLongOrNull() ?: 0L
        val stime = fields[12].toLongOrNull() ?: 0L
        return ((utime + stime) * 1000L) / clkTck
    }

    private fun readProcRssKb(statusFile: File): Long {
        if (!statusFile.canRead()) return 0L
        return runCatching {
            var rss = 0L
            statusFile.useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("VmRSS:")) {
                        val num = line.removePrefix("VmRSS:").trim().substringBefore(' ').toLongOrNull()
                        if (num != null) rss = num
                        break
                    }
                }
            }
            rss
        }.getOrDefault(0L)
    }

    private fun readProcIoBytes(ioFile: File): Pair<Long, Long> {
        if (!ioFile.canRead()) return 0L to 0L
        return runCatching {
            var r = 0L
            var w = 0L
            ioFile.useLines { lines ->
                for (line in lines) {
                    when {
                        line.startsWith("read_bytes:") -> r = line.removePrefix("read_bytes:").trim().toLongOrNull() ?: 0L
                        line.startsWith("write_bytes:") -> w = line.removePrefix("write_bytes:").trim().toLongOrNull() ?: 0L
                    }
                }
            }
            r to w
        }.getOrDefault(0L to 0L)
    }

    private fun sanitizePipe(s: String): String = s.replace('|', '/').replace('\n', ' ').trim().take(80)

    override fun getAppPolicy(packageName: String, uid: Int, userId: Int): AppPolicyState {
        val bucket = queryStandbyBucket(packageName, userId)
        val runAnyMode = queryAppOpMode(packageName, uid, "RUN_ANY_IN_BACKGROUND", AppPolicyState.OP_RUN_ANY_IN_BACKGROUND)
        val wakeLockMode = queryAppOpMode(packageName, uid, "WAKE_LOCK", AppPolicyState.OP_WAKE_LOCK)
        val userWl = getUserPowerWhitelist().contains(packageName)
        val sysWl = getSystemPowerWhitelist().contains(packageName)
        val suspended = queryIsSuspended(packageName, userId)

        return AppPolicyState(
            packageName = packageName,
            uid = uid,
            userId = userId,
            standbyBucket = bucket,
            runAnyInBackgroundMode = runAnyMode,
            wakeLockMode = wakeLockMode,
            isUserWhitelisted = userWl,
            isSystemWhitelisted = sysWl,
            isSuspended = suspended,
        )
    }

    override fun setStandbyBucket(packageName: String, bucket: Int, userId: Int): Boolean {
        val direct = runCatching {
            usageStatsManager?.setAppStandbyBucket(packageName, bucket, userId)
            true
        }.getOrDefault(false)
        if (direct) return true

        val bucketArg = when (bucket) {
            AppPolicyState.BUCKET_ACTIVE -> "active"
            AppPolicyState.BUCKET_WORKING_SET -> "working_set"
            AppPolicyState.BUCKET_FREQUENT -> "frequent"
            AppPolicyState.BUCKET_RARE -> "rare"
            AppPolicyState.BUCKET_RESTRICTED -> "restricted"
            else -> bucket.toString()
        }
        return runCommandExitZero(listOf("am", "set-standby-bucket", "--user", userId.toString(), packageName, bucketArg))
    }

    override fun setAppOpMode(
        packageName: String,
        uid: Int,
        opName: String,
        opCode: Int,
        mode: Int
    ): Boolean {
        val direct = runCatching {
            val svc = appOpsService ?: return@runCatching false
            svc.setMode(opCode, uid, packageName, mode)
            true
        }.getOrDefault(false)
        if (direct) return true

        val modeStr = when (mode) {
            AppPolicyState.MODE_ALLOWED -> "allow"
            AppPolicyState.MODE_IGNORED -> "ignore"
            AppPolicyState.MODE_ERRORED -> "deny"
            else -> "default"
        }
        val userId = uid / 100_000
        return runCommandExitZero(
            listOf("cmd", "appops", "set", "--user", userId.toString(), packageName, opName, modeStr)
        )
    }

    override fun setDozeWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        val direct = runCatching {
            val svc = deviceIdleController ?: return@runCatching false
            if (whitelisted) svc.addPowerSaveWhitelistApp(packageName)
            else svc.removePowerSaveWhitelistApp(packageName)
            true
        }.getOrDefault(false)
        if (direct) return true

        val op = if (whitelisted) "+$packageName" else "-$packageName"
        return runCommandExitZero(listOf("dumpsys", "deviceidle", "whitelist", op))
    }

    override fun forceStopPackage(packageName: String, userId: Int): Boolean {
        val direct = runCatching {
            val am = activityManager ?: return@runCatching false
            am.forceStopPackage(packageName, userId)
            true
        }.getOrDefault(false)
        if (direct) return true

        return runCommandExitZero(listOf("am", "force-stop", "--user", userId.toString(), packageName))
    }

    override fun setPackageSuspended(packageName: String, userId: Int, suspended: Boolean): Boolean {
        val cmd = if (suspended) "suspend" else "unsuspend"
        val (exitCode, output) = runCommandCaptureWithExit(
            listOf("pm", cmd, "--user", userId.toString(), packageName)
        )
        if (exitCode != 0) return false
        if (output.contains("new suspended state:")) {
            return output.contains("new suspended state: $suspended")
        }
        return queryIsSuspended(packageName, userId) == suspended
    }

    override fun getSuspendedPackages(): Array<String> {
        val binder = ServiceManager.getService("package") ?: return emptyArray()
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        ioExecutor.execute {
            try {
                writeFd.use { fd ->
                    binder.dump(fd.fileDescriptor, arrayOf("packages"))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "getSuspendedPackages dump failed", t)
                runCatching { writeFd.close() }
            }
        }
        return runCatching {
            readFd.use { descriptor ->
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader(Charsets.UTF_8).use { reader ->
                    SuspendedPackagesParser.parseSuspendedPackages(reader.lineSequence())
                        .map(SuspendedPackagesParser::encodeEntry)
                        .toTypedArray()
                }
            }
        }.getOrDefault(emptyArray())
    }

    private fun queryStandbyBucket(packageName: String, userId: Int): Int {
        runCatching {
            val svc = usageStatsManager ?: return@runCatching null
            svc.getAppStandbyBucket(packageName, "com.android.shell", userId)
        }.getOrNull()?.let { if (it > 0) return it }

        val out = runCommandCapture(listOf("am", "get-standby-bucket", "--user", userId.toString(), packageName))
        return out.trim().toIntOrNull() ?: AppPolicyState.BUCKET_ACTIVE
    }

    private fun queryAppOpMode(packageName: String, uid: Int, opName: String, opCode: Int): Int {
        // Prefer `cmd appops get` for accurate explicit mode vs default distinction
        val userId = uid / 100_000
        val out = runCommandCapture(
            listOf("cmd", "appops", "get", "--user", userId.toString(), packageName, opName)
        )
        if (out.isNotBlank()) {
            val lower = out.lowercase()
            return when {
                lower.contains(": ignore") -> AppPolicyState.MODE_IGNORED
                lower.contains(": deny") -> AppPolicyState.MODE_ERRORED
                lower.contains(": allow") -> AppPolicyState.MODE_ALLOWED
                lower.contains("default mode: allow") || lower.contains("no operations") -> AppPolicyState.MODE_DEFAULT
                else -> AppPolicyState.MODE_DEFAULT
            }
        }
        return runCatching {
            appOpsService?.checkOperation(opCode, uid, packageName) ?: AppPolicyState.MODE_DEFAULT
        }.getOrDefault(AppPolicyState.MODE_DEFAULT)
    }

    private fun queryIsSuspended(packageName: String, userId: Int): Boolean {
        val pkgOut = runCommandCapture(listOf("dumpsys", "package", packageName))
        return SuspendedPackagesParser.isPackageSuspendedInDump(pkgOut, packageName, userId)
    }

    private fun runCommandToPipe(command: List<String>): ParcelFileDescriptor? {
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        ioExecutor.execute {
            var process: java.lang.Process? = null
            try {
                process = ProcessBuilder(command).redirectErrorStream(true).start()
                FileOutputStream(writeFd.fileDescriptor).use { out ->
                    process.inputStream.copyTo(out)
                }
                process.waitFor()
            } catch (t: Throwable) {
                Log.w(TAG, "runCommandToPipe failed: $command", t)
            } finally {
                process?.destroy()
                runCatching { writeFd.close() }
            }
        }
        return readFd
    }

    private fun runCommandCapture(command: List<String>): String {
        return runCatching {
            val proc = ProcessBuilder(command).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            text
        }.getOrDefault("")
    }

    private fun runCommandCaptureWithExit(command: List<String>): Pair<Int, String> {
        return runCatching {
            val proc = ProcessBuilder(command).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            code to text
        }.getOrDefault(-1 to "")
    }

    private fun runCommandExitZero(command: List<String>): Boolean {
        return runCommandCaptureWithExit(command).first == 0
    }

    private fun readSysFile(file: File): String? {
        return runCatching {
            if (file.canRead()) file.readText().trim() else null
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ForensicsUserService"
        private val POWER_SUPPLY_KEYS = arrayOf(
            "type",
            "online",
            "present",
            "status",
            "voltage_now",
            "voltage_avg",
            "batt_voltage_now",
            "voltage_max",
            "input_voltage_regulation",
            "current_now",
            "current_avg",
            "batt_current_ua_now",
            "batt_current_ua_avg",
            "input_current_now",
            "input_current_limit",
            "current_max",
            "power_now",
            "temp",
            "batt_temp",
            "charge_counter",
        )
        private val BATTERY_HEALTH_KEYS = arrayOf(
            "fg_asoc",
            "fg_cycle",
            "battery_cycle",
            "fg_fullcapnom",
            "batt_capacity_max",
            "hv_charger_status",
            "cisd_power_data",
        )
        private const val CORE_ROOT_MODULE_ID = "__root_daemons__"
        private val CORE_ROOT_DAEMONS = arrayOf(
            "magiskd",
            "ksud",
            "apd",
            "zygiskd",
            "lspd",
            "shamiko",
            "susfs",
            "tricky_store",
        )
    }
}
