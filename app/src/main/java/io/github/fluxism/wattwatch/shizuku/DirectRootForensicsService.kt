package io.github.fluxism.wattwatch.shizuku

import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.fluxism.wattwatch.data.parser.SuspendedPackagesParser
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Direct-root (`su`) implementation of [IForensicsService] — works on Magisk, KernelSU,
 * and APatch without requiring Shizuku.
 *
 * Uses two lightweight serialized root shells:
 *  - [fastShell] dedicated to quick sysfs wattage reads so live telemetry never blocks behind dumpsys.
 *  - [workShell] for dumpsys, logcat, kernel forensics, and policy mutations.
 *
 * Both shells are terminated immediately on [destroy] / [closeShell] so zero background processes remain.
 */
class DirectRootForensicsService : IForensicsService.Stub() {

    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "wattwatch-root-io").apply { isDaemon = true }
    }

    private val fastShell = ShellSession("fast")
    private val workShell = ShellSession("work")

    @Volatile
    private var closed = false

    @Volatile
    var lastError: String? = null
        private set

    fun probeRoot(): Boolean {
        return runCatching {
            val (code, out) = workShell.execWithExit("id -u", timeoutMs = 8_000L)
            val ok = out.lineSequence().any { it.trim() == "0" }
            if (!ok) {
                lastError = if (out.isNotBlank()) "su returned exit $code: ${out.trim().take(120)}"
                else "su denied or not responding (exit $code)"
            } else {
                lastError = null
            }
            ok
        }.getOrElse { err ->
            lastError = err.message ?: "Failed to launch su"
            false
        }
    }

    fun closeShell() {
        fastShell.close()
        workShell.close()
    }

    override fun destroy() {
        closed = true
        closeShell()
        ioExecutor.shutdownNow()
    }

    override fun getPrivilegeUid(): Int = if (!closed) 0 else -1

    override fun dumpServicePipe(serviceName: String, args: Array<String>?): ParcelFileDescriptor? {
        val safeName = sanitizeShellToken(serviceName)
        val safeArgs = args?.joinToString(" ") { shellQuote(it) }.orEmpty()
        val cmd = if (safeArgs.isNotEmpty()) "dumpsys $safeName $safeArgs" else "dumpsys $safeName"
        return streamCommandToPipe(cmd)
    }

    override fun getRunningProcesses(): List<ProcessSnapshot> {
        val psOut = workShell.exec("ps -A -o PID,UID,RSS,ARGS 2>/dev/null || ps -o PID,UID,RSS,NAME 2>/dev/null")
        if (psOut.isBlank()) return emptyList()

        val result = ArrayList<ProcessSnapshot>(128)
        for (line in psOut.lineSequence().drop(1)) {
            val parts = line.trim().split(WHITESPACE_REGEX, limit = 4)
            if (parts.size < 4) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val uid = parts[1].toIntOrNull() ?: continue
            val rssKb = parts[2].toIntOrNull() ?: 0
            val procName = parts[3].trim().substringBefore(' ')
            if (procName.isEmpty() || procName.startsWith("[")) continue
            val pkgGuess = procName.substringBefore(':').takeIf { it.contains('.') }
            val importance = when {
                uid == 1000 || uid == 0 -> 125
                pkgGuess != null -> 300
                else -> 400
            }
            result.add(
                ProcessSnapshot(
                    pid = pid,
                    uid = uid,
                    processName = procName,
                    pkgList = if (pkgGuess != null) listOf(pkgGuess) else emptyList(),
                    importance = importance,
                    totalPssKb = rssKb,
                    totalPrivateDirtyKb = rssKb,
                    totalSharedDirtyKb = 0,
                )
            )
        }
        return result
    }

    override fun getStandbyBucketsPipe(): ParcelFileDescriptor? {
        return streamCommandToPipe("am get-standby-bucket")
    }

    override fun getSystemPowerWhitelist(): Array<String> {
        val out = workShell.exec("dumpsys deviceidle whitelist 2>/dev/null")
        return parseWhitelist(out, prefix = "system")
    }

    override fun getUserPowerWhitelist(): Array<String> {
        val out = workShell.exec("dumpsys deviceidle whitelist 2>/dev/null")
        return parseWhitelist(out, prefix = "user")
    }

    override fun readLogsPipe(buffer: String, tailLines: Int): ParcelFileDescriptor? {
        val safeBuffer = when (buffer) {
            "crash", "events", "system", "main" -> buffer
            else -> "crash"
        }
        val clamped = tailLines.coerceIn(20, 600)
        return streamCommandToPipe("logcat -b $safeBuffer -d -v threadtime -t $clamped")
    }

    override fun readProcessLogs(pid: Int, uid: Int, processName: String): String? {
        if (pid <= 0 || uid < 0) return null
        val out = workShell.exec("logcat -d -v threadtime --pid=$pid --uid=$uid -t 80 2>/dev/null")
        if (out.isBlank()) return null
        return out.lineSequence()
            .filterNot { it.startsWith("--------- beginning of ") || it.startsWith("--------- switch to ") }
            .joinToString("\n").trimEnd().takeLast(32_768)
    }

    /**
     * Zero-fork pure shell read using `read -r` built-in — runs in ~15ms.
     */
    override fun readKernelWakeupsPipe(): ParcelFileDescriptor? {
        val cmd = """
            for d in /sys/class/wakeup/*; do
              [ -d "${'$'}d" ] || continue
              read -r n < "${'$'}d/name" 2>/dev/null || continue
              ac=0; tt=0; mt=0; at=0
              read -r ac < "${'$'}d/active_count" 2>/dev/null
              read -r tt < "${'$'}d/total_time_ms" 2>/dev/null
              read -r mt < "${'$'}d/max_time_ms" 2>/dev/null
              read -r at < "${'$'}d/active_time_ms" 2>/dev/null
              printf '%s|%s|%s|%s|%s\n' "${'$'}n" "${'$'}ac" "${'$'}tt" "${'$'}mt" "${'$'}at"
            done
        """.trimIndent()
        return streamCommandToPipe(cmd)
    }

    /**
     * Zero-fork pure shell read on the dedicated [fastShell] — runs in ~5-15ms
     * and never stalls behind heavy dumpsys calls.
     */
    override fun readPowerSupplySnapshot(): String? {
        val cmd = """
            batt_status=""
            for d in /sys/class/power_supply/*; do
              [ -d "${'$'}d" ] || continue
              s=${'$'}{d##*/}
              for k in type online present status voltage_now voltage_avg batt_voltage_now voltage_max input_voltage_regulation current_now current_avg batt_current_ua_now batt_current_ua_avg input_current_now input_current_limit current_max power_now temp batt_temp charge_counter hv_charger_status charging_enabled batt_slate_mode; do
                if [ -r "${'$'}d/${'$'}k" ]; then
                  v=""
                  read -r v < "${'$'}d/${'$'}k" 2>/dev/null
                  if [ -n "${'$'}v" ]; then
                    printf '%s|%s=%s\n' "${'$'}s" "${'$'}k" "${'$'}v"
                    [ "${'$'}s" = "battery" ] && [ "${'$'}k" = "status" ] && batt_status="${'$'}v"
                  fi
                fi
              done
            done
            case "${'$'}batt_status" in
              Charging|Full|charging|full|"Not charging")
                dm=$(dmesg 2>/dev/null | grep -E 'batt_current_ua_now - Input\(|HV_CHARGER_STATUS\(' | tail -n 10)
                if [ -n "${'$'}dm" ]; then
                  live=$(printf '%s\n' "${'$'}dm" | grep 'batt_current_ua_now - Input(' | tail -n1)
                  [ -n "${'$'}live" ] && printf 'SEC_LIVE|%s\n' "${'$'}live"
                  hv=$(printf '%s\n' "${'$'}dm" | grep 'HV_CHARGER_STATUS(' | tail -n1)
                  [ -n "${'$'}hv" ] && printf 'SEC_HV|%s\n' "${'$'}hv"
                fi
                acc_run=0
                if [ -r /dev/.vr25/acc/accd.pid ]; then
                  read -r apid < /dev/.vr25/acc/accd.pid 2>/dev/null
                  [ -n "${'$'}apid" ] && [ -d "/proc/${'$'}apid" ] && acc_run=1
                fi
                if [ "${'$'}acc_run" = "0" ] && pgrep -f 'accd\.sh' >/dev/null 2>&1; then
                  acc_run=1
                fi
                acc_installed=0
                acc_cfg="/data/adb/vr25/acc-data/config.txt"
                acc_cap=""; acc_mcc=""; acc_sw=""
                if [ -d /data/adb/modules/acc ] || [ -r "${'$'}acc_cfg" ]; then
                  acc_installed=1
                  if [ -r "${'$'}acc_cfg" ]; then
                    while IFS='=' read -r ck cv; do
                      case "${'$'}ck" in
                        capacity) acc_cap="${'$'}cv" ;;
                        maxChargingCurrent) acc_mcc="${'$'}cv" ;;
                        chargingSwitch) acc_sw="${'$'}cv" ;;
                      esac
                    done < "${'$'}acc_cfg"
                  fi
                fi
                if [ "${'$'}acc_installed" = "1" ] || [ "${'$'}acc_run" = "1" ]; then
                  printf 'ACC_STATUS|%s|%s|%s|%s\n' "${'$'}acc_run" "${'$'}acc_cap" "${'$'}acc_mcc" "${'$'}acc_sw"
                fi
                ;;
            esac
        """.trimIndent()
        val out = fastShell.exec(cmd, timeoutMs = 4_500L)
        return out.takeIf { it.isNotBlank() }
    }

    override fun setChargingEnabled(enabled: Boolean): Boolean {
        val v = if (enabled) "1" else "0"
        return fastShell.execExit("echo $v > /sys/class/power_supply/battery/charging_enabled") == 0
    }

    /**
     * Fast single-pass kernel diagnostics:
     * Uses `read -r` built-ins and a single `ps` + `awk` filter instead of iterating
     * over 500+ `/proc/[0-9]*` directories in shell, completing in ~150ms instead of 20s+.
     */
    override fun readKernelDiagnosticsSnapshot(): String? {
        val cmd = """
            if [ -d /sys/class/power_supply/battery ]; then
              got=0
              for k in fg_asoc fg_cycle battery_cycle fg_fullcapnom batt_capacity_max hv_charger_status cisd_power_data; do
                if [ -r "/sys/class/power_supply/battery/${'$'}k" ]; then
                  v=""
                  read -r v < "/sys/class/power_supply/battery/${'$'}k" 2>/dev/null
                  if [ -n "${'$'}v" ]; then
                    printf 'BHEALTH|%s=%s\n' "${'$'}k" "${'$'}v"
                    got=1
                  fi
                fi
              done
              [ "${'$'}got" = "1" ] && printf 'SRC|power_supply/battery\n'
            fi
            if [ -r /proc/uid_cputime/show_uid_stat ]; then
              printf 'SRC|uid_cputime\n'
              head -n 300 /proc/uid_cputime/show_uid_stat 2>/dev/null | sed 's/^/UID_CPU|/'
            fi
            if [ -r /proc/uid_io/stats ]; then
              printf 'SRC|uid_io\n'
              head -n 300 /proc/uid_io/stats 2>/dev/null | sed 's/^/UID_IO|/'
            fi
            if [ -r /proc/uid_time_in_state ]; then
              printf 'SRC|uid_time_in_state\n'
              head -n 260 /proc/uid_time_in_state 2>/dev/null | awk '
                NR==1 {
                  max=0;
                  for(i=2;i<=NF;i++) { f[i]=${'$'}i+0; if(f[i]>max) max=f[i]; }
                  thr=max*0.65;
                  n=NF;
                  next;
                }
                {
                  u=${'$'}1; gsub(/:/,"",u);
                  tot=0; hi=0;
                  for(i=2;i<=NF && i<=n;i++) {
                    t=(${'$'}i+0)*10;
                    if(t>0) { tot+=t; if(f[i]>=thr) hi+=t; }
                  }
                  if(tot>0) printf "UID_FREQ|%s|%d|%d\n", u, tot, hi;
                }
              ' 2>/dev/null
            fi
            if [ -d /data/adb/modules ]; then
              printf 'SRC|adb_modules\n'
              for m in /data/adb/modules/*; do
                [ -d "${'$'}m" ] || continue
                id=${'$'}{m##*/}
                name="${'$'}id"; ver=""; auth=""
                if [ -r "${'$'}m/module.prop" ]; then
                  while IFS='=' read -r pk pv; do
                    case "${'$'}pk" in
                      name) [ -n "${'$'}pv" ] && name="${'$'}pv" ;;
                      version) ver="${'$'}pv" ;;
                      author) auth="${'$'}pv" ;;
                    esac
                  done < "${'$'}m/module.prop"
                fi
                en=1; [ -e "${'$'}m/disable" ] && en=0
                rmf=0; [ -e "${'$'}m/remove" ] && rmf=1
                printf 'MOD|%s|%s|%s|%s|%s|%s|0\n' "${'$'}id" "${'$'}name" "${'$'}ver" "${'$'}auth" "${'$'}en" "${'$'}rmf"
              done
            fi
            core_hdr=0
            CLK=100
            ps -A -o PID,RSS,ARGS 2>/dev/null | awk '
              NR>1 {
                pid=${'$'}1; rss=${'$'}2; cmd="";
                for(i=3;i<=NF;i++) cmd=cmd (i>3?" ":"") ${'$'}i;
                if(cmd ~ /\/data\/adb\/modules\//) {
                  sub(/.*\/data\/adb\/modules\//, "", cmd);
                  split(cmd, a, /[\/ ]/);
                  print pid "|" rss "|" a[1] "|0|" ${'$'}3;
                } else {
                  nm=${'$'}3; sub(/.*\//, "", nm);
                  if(nm ~ /^(magiskd|magiskd:|ksud|apd|zygiskd|lspd|shamiko|susfs|tricky_store)/) {
                    print pid "|" rss "|__root_daemons__|1|" nm;
                  }
                }
              }
            ' | while IFS='|' read -r pid rss mod is_core nm; do
              [ -n "${'$'}pid" ] || continue
              if [ "${'$'}is_core" = "1" ] && [ "${'$'}core_hdr" = "0" ]; then
                printf 'MOD|__root_daemons__|Root Daemons & Managers|live|Magisk / KernelSU / LSPosed|1|0|1\n'
                core_hdr=1
              fi
              cpu_ms=0; io_r=0; io_w=0
              if [ -r "/proc/${'$'}pid/stat" ]; then
                cpu_ms=$(awk -v clk="${'$'}CLK" '{print int((${'$'}14+${'$'}15)*1000/clk)}' "/proc/${'$'}pid/stat" 2>/dev/null || echo 0)
              fi
              if [ -r "/proc/${'$'}pid/io" ]; then
                while read -r ik iv; do
                  case "${'$'}ik" in
                    read_bytes:) io_r="${'$'}iv" ;;
                    write_bytes:) io_w="${'$'}iv" ;;
                  esac
                done < "/proc/${'$'}pid/io"
              fi
              printf 'MOD_PROC|%s|%s|%s|%s|%s|%s|%s\n' "${'$'}mod" "${'$'}pid" "${'$'}nm" "${'$'}cpu_ms" "${'$'}rss" "${'$'}io_r" "${'$'}io_w"
            done
            if [ -r /proc/modules ]; then
              printf 'SRC|/proc/modules\n'
              head -n 120 /proc/modules 2>/dev/null | sed 's/^/KMOD|/'
            fi
        """.trimIndent()
        val out = workShell.exec(cmd, timeoutMs = 12_000L)
        return out.takeIf { it.isNotBlank() }?.take(220_000)
    }

    override fun getAppPolicy(packageName: String, uid: Int, userId: Int): AppPolicyState {
        val safePkg = shellQuote(packageName)
        val bucketOut = workShell.exec("am get-standby-bucket --user $userId $safePkg 2>/dev/null").trim()
        val bucket = bucketOut.toIntOrNull() ?: AppPolicyState.BUCKET_ACTIVE

        val runAnyMode = queryAppOpMode(packageName, userId, "RUN_ANY_IN_BACKGROUND")
        val wakeLockMode = queryAppOpMode(packageName, userId, "WAKE_LOCK")
        val wlOut = workShell.exec("dumpsys deviceidle whitelist 2>/dev/null")
        val userWl = parseWhitelist(wlOut, "user").contains(packageName)
        val sysWl = parseWhitelist(wlOut, "system").contains(packageName)
        val pkgDump = workShell.exec("dumpsys package $safePkg 2>/dev/null")
        val suspended = SuspendedPackagesParser.isPackageSuspendedInDump(pkgDump, packageName, userId)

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
        val bucketArg = when (bucket) {
            AppPolicyState.BUCKET_ACTIVE -> "active"
            AppPolicyState.BUCKET_WORKING_SET -> "working_set"
            AppPolicyState.BUCKET_FREQUENT -> "frequent"
            AppPolicyState.BUCKET_RARE -> "rare"
            AppPolicyState.BUCKET_RESTRICTED -> "restricted"
            else -> bucket.toString()
        }
        return workShell.execExit("am set-standby-bucket --user $userId ${shellQuote(packageName)} $bucketArg") == 0
    }

    override fun setAppOpMode(packageName: String, uid: Int, opName: String, opCode: Int, mode: Int): Boolean {
        val modeStr = when (mode) {
            AppPolicyState.MODE_ALLOWED -> "allow"
            AppPolicyState.MODE_IGNORED -> "ignore"
            AppPolicyState.MODE_ERRORED -> "deny"
            else -> "default"
        }
        val userId = uid / 100_000
        return workShell.execExit("cmd appops set --user $userId ${shellQuote(packageName)} ${sanitizeShellToken(opName)} $modeStr") == 0
    }

    override fun setDozeWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        val op = if (whitelisted) "+$packageName" else "-$packageName"
        return workShell.execExit("dumpsys deviceidle whitelist ${shellQuote(op)}") == 0
    }

    override fun forceStopPackage(packageName: String, userId: Int): Boolean {
        return workShell.execExit("am force-stop --user $userId ${shellQuote(packageName)}") == 0
    }

    override fun setPackageSuspended(packageName: String, userId: Int, suspended: Boolean): Boolean {
        val cmd = if (suspended) "suspend" else "unsuspend"
        val (code, out) = workShell.execWithExit("pm $cmd --user $userId ${shellQuote(packageName)}")
        if (code != 0) return false
        if (out.contains("new suspended state:")) {
            return out.contains("new suspended state: $suspended")
        }
        return true
    }

    override fun getSuspendedPackages(): Array<String> {
        val out = workShell.exec("dumpsys package packages 2>/dev/null", timeoutMs = 15_000L)
        if (out.isBlank()) return emptyArray()
        return SuspendedPackagesParser.parseSuspendedPackages(out.lineSequence())
            .map(SuspendedPackagesParser::encodeEntry)
            .toTypedArray()
    }

    private fun queryAppOpMode(packageName: String, userId: Int, opName: String): Int {
        val out = workShell.exec("cmd appops get --user $userId ${shellQuote(packageName)} ${sanitizeShellToken(opName)} 2>/dev/null")
        val lower = out.lowercase()
        return when {
            lower.contains(": ignore") -> AppPolicyState.MODE_IGNORED
            lower.contains(": deny") -> AppPolicyState.MODE_ERRORED
            lower.contains(": allow") -> AppPolicyState.MODE_ALLOWED
            else -> AppPolicyState.MODE_DEFAULT
        }
    }

    private fun parseWhitelist(raw: String, prefix: String): Array<String> {
        val out = LinkedHashSet<String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("$prefix,")) {
                val parts = trimmed.split(',')
                if (parts.size >= 2 && parts[1].isNotBlank()) out.add(parts[1].trim())
            }
        }
        return out.toTypedArray()
    }

    private fun streamCommandToPipe(command: String): ParcelFileDescriptor? {
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        ioExecutor.execute {
            try {
                val text = workShell.exec(command, timeoutMs = 18_000L)
                FileOutputStream(writeFd.fileDescriptor).bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(text)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "streamCommandToPipe failed", t)
            } finally {
                runCatching { writeFd.close() }
            }
        }
        return readFd
    }

    private inner class ShellSession(private val label: String) {
        private val lock = Any()
        @Volatile private var process: Process? = null
        private var stdin: BufferedWriter? = null
        private var stdout: BufferedReader? = null

        fun close() {
            synchronized(lock) {
                runCatching {
                    stdin?.write("exit\n")
                    stdin?.flush()
                }
                runCatching { stdin?.close() }
                runCatching { stdout?.close() }
                runCatching { process?.destroy() }
                runCatching {
                    if (process?.isAlive == true) process?.destroyForcibly()
                }
                stdin = null
                stdout = null
                process = null
            }
        }

        private fun ensureOpenLocked() {
            if (closed) throw IllegalStateException("Root shell ($label) was stopped.")
            val current = process
            if (current != null && current.isAlive && stdin != null && stdout != null) return

            val proc = ProcessBuilder(findSuBinary())
                .redirectErrorStream(true)
                .start()
            process = proc
            stdin = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            stdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        }

        fun execExit(command: String): Int = execWithExit(command).first

        fun exec(command: String, timeoutMs: Long = 10_000L): String = execWithExit(command, timeoutMs).second

        fun execWithExit(command: String, timeoutMs: Long = 10_000L): Pair<Int, String> {
            if (closed) return -1 to ""
            val marker = "__WW_${UUID.randomUUID().toString().replace("-", "")}__"
            return synchronized(lock) {
                runCatching {
                    ensureOpenLocked()
                    val writer = stdin ?: return@runCatching -1 to ""
                    val reader = stdout ?: return@runCatching -1 to ""
                    writer.write(command)
                    writer.write("\necho \"${marker}:\$?\"\n")
                    writer.flush()

                    val sb = StringBuilder(4096)
                    var exitCode = -1
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (System.currentTimeMillis() < deadline) {
                        if (!reader.ready()) {
                            if (process?.isAlive != true) break
                            Thread.sleep(5L)
                            continue
                        }
                        val line = reader.readLine() ?: break
                        if (line.startsWith("$marker:")) {
                            exitCode = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            break
                        }
                        if (sb.length < 4_000_000) {
                            sb.append(line).append('\n')
                        }
                    }
                    exitCode to sb.toString()
                }.getOrElse { err ->
                    Log.w(TAG, "Root shell ($label) exec error", err)
                    close()
                    -1 to ""
                }
            }
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun sanitizeShellToken(s: String): String = s.replace(UNSAFE_TOKEN_REGEX, "")

    companion object {
        private const val TAG = "DirectRootService"
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val UNSAFE_TOKEN_REGEX = Regex("[^A-Za-z0-9._-]")

        @Volatile
        private var cachedSuPath: String? = null

        private fun findSuBinary(): String {
            cachedSuPath?.let { return it }
            val candidates = arrayOf(
                "/system/bin/su",
                "/system/xbin/su",
                "/debug_ramdisk/su",
                "/sbin/su",
                "/product/bin/su",
                "/vendor/bin/su",
            )
            val resolved = candidates.firstOrNull { File(it).canExecute() } ?: "su"
            cachedSuPath = resolved
            return resolved
        }
    }
}
