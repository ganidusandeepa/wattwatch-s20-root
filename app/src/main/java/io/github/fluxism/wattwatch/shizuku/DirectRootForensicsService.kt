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
 * Uses a single serialized root shell for low overhead, and shuts it down cleanly
 * when [destroy] or [closeShell] is called so zero background processes remain alive.
 */
class DirectRootForensicsService : IForensicsService.Stub() {

    private val shellLock = Any()
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "wattwatch-root-io").apply { isDaemon = true }
    }

    @Volatile
    private var shellProcess: Process? = null
    private var shellStdin: BufferedWriter? = null
    private var shellStdout: BufferedReader? = null

    @Volatile
    private var closed = false

    @Volatile
    var lastError: String? = null
        private set

    fun probeRoot(): Boolean {
        return runCatching {
            val (code, out) = execWithExit("id -u", timeoutMs = 15_000L)
            val ok = out.trim().lines().any { it.trim() == "0" }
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
        synchronized(shellLock) {
            runCatching {
                shellStdin?.write("exit\n")
                shellStdin?.flush()
            }
            runCatching { shellStdin?.close() }
            runCatching { shellStdout?.close() }
            runCatching { shellProcess?.destroy() }
            runCatching {
                if (shellProcess?.isAlive == true) shellProcess?.destroyForcibly()
            }
            shellStdin = null
            shellStdout = null
            shellProcess = null
        }
    }

    override fun destroy() {
        closed = true
        closeShell()
        ioExecutor.shutdownNow()
    }

    override fun getPrivilegeUid(): Int = if (shellProcess?.isAlive == true || !closed) 0 else -1

    override fun dumpServicePipe(serviceName: String, args: Array<String>?): ParcelFileDescriptor? {
        val safeName = sanitizeShellToken(serviceName)
        val safeArgs = args?.joinToString(" ") { shellQuote(it) }.orEmpty()
        val cmd = if (safeArgs.isNotEmpty()) "dumpsys $safeName $safeArgs" else "dumpsys $safeName"
        return streamCommandToPipe(cmd)
    }

    override fun getRunningProcesses(): List<ProcessSnapshot> {
        val psOut = exec("ps -A -o PID,UID,RSS,ARGS 2>/dev/null || ps -o PID,UID,RSS,NAME 2>/dev/null")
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
            // Keep Android importance reasonable for sorting/filtering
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
        val out = exec("dumpsys deviceidle whitelist 2>/dev/null")
        return parseWhitelist(out, prefix = "system")
    }

    override fun getUserPowerWhitelist(): Array<String> {
        val out = exec("dumpsys deviceidle whitelist 2>/dev/null")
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
        val out = exec("logcat -d -v threadtime --pid=$pid --uid=$uid -t 80 2>/dev/null")
        if (out.isBlank()) return null
        return out.lineSequence()
            .filterNot { it.startsWith("--------- beginning of ") || it.startsWith("--------- switch to ") }
            .joinToString("\n").trimEnd().takeLast(32_768)
    }

    override fun readKernelWakeupsPipe(): ParcelFileDescriptor? {
        val cmd = """
            for d in /sys/class/wakeup/*; do
              [ -d "${'$'}d" ] || continue
              n=$(cat "${'$'}d/name" 2>/dev/null) || continue
              ac=$(cat "${'$'}d/active_count" 2>/dev/null || echo 0)
              tt=$(cat "${'$'}d/total_time_ms" 2>/dev/null || echo 0)
              mt=$(cat "${'$'}d/max_time_ms" 2>/dev/null || echo 0)
              at=$(cat "${'$'}d/active_time_ms" 2>/dev/null || echo 0)
              echo "${'$'}n|${'$'}ac|${'$'}tt|${'$'}mt|${'$'}at"
            done
        """.trimIndent()
        return streamCommandToPipe(cmd)
    }

    override fun readPowerSupplySnapshot(): String? {
        val cmd = """
            for d in /sys/class/power_supply/*; do
              [ -d "${'$'}d" ] || continue
              s=${'$'}(basename "${'$'}d")
              for k in type online present status voltage_now voltage_avg batt_voltage_now voltage_max input_voltage_regulation current_now current_avg batt_current_ua_now batt_current_ua_avg input_current_now input_current_limit current_max power_now temp batt_temp charge_counter; do
                if [ -r "${'$'}d/${'$'}k" ]; then
                  v=$(head -n1 "${'$'}d/${'$'}k" 2>/dev/null | tr -d '\r\n')
                  [ -n "${'$'}v" ] && echo "${'$'}s|${'$'}k=${'$'}v"
                fi
              done
            done
        """.trimIndent()
        val out = exec(cmd)
        return out.takeIf { it.isNotBlank() }
    }

    override fun readKernelDiagnosticsSnapshot(): String? {
        val cmd = """
            if [ -d /sys/class/power_supply/battery ]; then
              got=0
              for k in fg_asoc fg_cycle battery_cycle fg_fullcapnom batt_capacity_max hv_charger_status cisd_power_data; do
                if [ -r "/sys/class/power_supply/battery/${'$'}k" ]; then
                  v=$(head -n1 "/sys/class/power_supply/battery/${'$'}k" 2>/dev/null | tr -d '\r\n')
                  if [ -n "${'$'}v" ]; then
                    echo "BHEALTH|${'$'}k=${'$'}v"
                    got=1
                  fi
                fi
              done
              [ "${'$'}got" = "1" ] && echo "SRC|power_supply/battery"
            fi
            if [ -r /proc/uid_cputime/show_uid_stat ]; then
              echo "SRC|uid_cputime"
              head -n 300 /proc/uid_cputime/show_uid_stat 2>/dev/null | sed 's/^/UID_CPU|/'
            fi
            if [ -r /proc/uid_io/stats ]; then
              echo "SRC|uid_io"
              head -n 300 /proc/uid_io/stats 2>/dev/null | sed 's/^/UID_IO|/'
            fi
            if [ -r /proc/uid_time_in_state ]; then
              echo "SRC|uid_time_in_state"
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
              echo "SRC|adb_modules"
              for m in /data/adb/modules/*; do
                [ -d "${'$'}m" ] || continue
                id=$(basename "${'$'}m")
                name="${'$'}id"; ver=""; auth=""
                if [ -r "${'$'}m/module.prop" ]; then
                  n=$(grep -m1 '^name=' "${'$'}m/module.prop" 2>/dev/null | cut -d= -f2- | tr '|\r\n' '/  ')
                  [ -n "${'$'}n" ] && name="${'$'}n"
                  ver=$(grep -m1 '^version=' "${'$'}m/module.prop" 2>/dev/null | cut -d= -f2- | tr '|\r\n' '/  ')
                  auth=$(grep -m1 '^author=' "${'$'}m/module.prop" 2>/dev/null | cut -d= -f2- | tr '|\r\n' '/  ')
                fi
                en=1; [ -e "${'$'}m/disable" ] && en=0
                rmf=0; [ -e "${'$'}m/remove" ] && rmf=1
                echo "MOD|${'$'}id|${'$'}name|${'$'}ver|${'$'}auth|${'$'}en|${'$'}rmf|0"
              done
            fi
            CLK=$(getconf CLK_TCK 2>/dev/null || echo 100)
            core_hdr=0
            for p in /proc/[0-9]*; do
              pid=$(basename "${'$'}p")
              [ "${'$'}pid" -le 1 ] 2>/dev/null && continue
              cmd=$(tr '\0' ' ' < "${'$'}p/cmdline" 2>/dev/null)
              exe=$(readlink "${'$'}p/exe" 2>/dev/null)
              mod=""
              is_core=0
              case "${'$'}exe ${'$'}cmd" in
                *"/data/adb/modules/"*)
                  mod=$(echo "${'$'}exe ${'$'}cmd" | sed -n 's|.*/data/adb/modules/\([^/ ]*\).*|\1|p' | head -n1)
                  ;;
              esac
              if [ -z "${'$'}mod" ]; then
                short=$(echo "${'$'}cmd" | awk '{print ${'$'}1}' | sed 's|.*/||')
                case "${'$'}short" in
                  magiskd|magiskd:*|ksud|apd|zygiskd|lspd|shamiko|susfs|tricky_store)
                    mod="__root_daemons__"
                    is_core=1
                    ;;
                esac
              fi
              [ -z "${'$'}mod" ] && continue
              if [ "${'$'}is_core" = "1" ] && [ "${'$'}core_hdr" = "0" ]; then
                echo "MOD|__root_daemons__|Root Daemons & Managers|live|Magisk / KernelSU / LSPosed|1|0|1"
                core_hdr=1
              fi
              cpu_ms=$(awk -v clk="${'$'}CLK" '{print int((${'$'}14+${'$'}15)*1000/clk)}' "${'$'}p/stat" 2>/dev/null || echo 0)
              rss_kb=$(awk '/^VmRSS:/{print ${'$'}2; exit}' "${'$'}p/status" 2>/dev/null || echo 0)
              io_r=$(awk '/^read_bytes:/{print ${'$'}2; exit}' "${'$'}p/io" 2>/dev/null || echo 0)
              io_w=$(awk '/^write_bytes:/{print ${'$'}2; exit}' "${'$'}p/io" 2>/dev/null || echo 0)
              nm=$(echo "${'$'}cmd" | awk '{print ${'$'}1}' | sed 's|.*/||' | tr '|\r\n' '/  ')
              [ -z "${'$'}nm" ] && nm="pid:${'$'}pid"
              echo "MOD_PROC|${'$'}mod|${'$'}pid|${'$'}nm|${'$'}cpu_ms|${'$'}rss_kb|${'$'}io_r|${'$'}io_w"
            done
            if [ -r /proc/modules ]; then
              echo "SRC|/proc/modules"
              head -n 120 /proc/modules 2>/dev/null | sed 's/^/KMOD|/'
            fi
        """.trimIndent()
        val out = exec(cmd, timeoutMs = 15_000L)
        return out.takeIf { it.isNotBlank() }?.take(220_000)
    }

    override fun getAppPolicy(packageName: String, uid: Int, userId: Int): AppPolicyState {
        val safePkg = shellQuote(packageName)
        val bucketOut = exec("am get-standby-bucket --user $userId $safePkg 2>/dev/null").trim()
        val bucket = bucketOut.toIntOrNull() ?: AppPolicyState.BUCKET_ACTIVE

        val runAnyMode = queryAppOpMode(packageName, userId, "RUN_ANY_IN_BACKGROUND")
        val wakeLockMode = queryAppOpMode(packageName, userId, "WAKE_LOCK")
        val wlOut = exec("dumpsys deviceidle whitelist 2>/dev/null")
        val userWl = parseWhitelist(wlOut, "user").contains(packageName)
        val sysWl = parseWhitelist(wlOut, "system").contains(packageName)
        val pkgDump = exec("dumpsys package $safePkg 2>/dev/null")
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
        return execExit("am set-standby-bucket --user $userId ${shellQuote(packageName)} $bucketArg") == 0
    }

    override fun setAppOpMode(packageName: String, uid: Int, opName: String, opCode: Int, mode: Int): Boolean {
        val modeStr = when (mode) {
            AppPolicyState.MODE_ALLOWED -> "allow"
            AppPolicyState.MODE_IGNORED -> "ignore"
            AppPolicyState.MODE_ERRORED -> "deny"
            else -> "default"
        }
        val userId = uid / 100_000
        return execExit("cmd appops set --user $userId ${shellQuote(packageName)} ${sanitizeShellToken(opName)} $modeStr") == 0
    }

    override fun setDozeWhitelist(packageName: String, whitelisted: Boolean): Boolean {
        val op = if (whitelisted) "+$packageName" else "-$packageName"
        return execExit("dumpsys deviceidle whitelist ${shellQuote(op)}") == 0
    }

    override fun forceStopPackage(packageName: String, userId: Int): Boolean {
        return execExit("am force-stop --user $userId ${shellQuote(packageName)}") == 0
    }

    override fun setPackageSuspended(packageName: String, userId: Int, suspended: Boolean): Boolean {
        val cmd = if (suspended) "suspend" else "unsuspend"
        val (code, out) = execWithExit("pm $cmd --user $userId ${shellQuote(packageName)}")
        if (code != 0) return false
        if (out.contains("new suspended state:")) {
            return out.contains("new suspended state: $suspended")
        }
        return true
    }

    override fun getSuspendedPackages(): Array<String> {
        val out = exec("dumpsys package packages 2>/dev/null", timeoutMs = 15_000L)
        if (out.isBlank()) return emptyArray()
        return SuspendedPackagesParser.parseSuspendedPackages(out.lineSequence())
            .map(SuspendedPackagesParser::encodeEntry)
            .toTypedArray()
    }

    private fun queryAppOpMode(packageName: String, userId: Int, opName: String): Int {
        val out = exec("cmd appops get --user $userId ${shellQuote(packageName)} ${sanitizeShellToken(opName)} 2>/dev/null")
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
                val text = exec(command, timeoutMs = 18_000L)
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

    private fun ensureShellLocked() {
        if (closed) throw IllegalStateException("Root shell was stopped.")
        val current = shellProcess
        if (current != null && current.isAlive && shellStdin != null && shellStdout != null) return

        val suPath = findSuBinary()
        val proc = ProcessBuilder(suPath)
            .redirectErrorStream(true)
            .start()
        shellProcess = proc
        shellStdin = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        shellStdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
    }

    private fun findSuBinary(): String {
        val candidates = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/debug_ramdisk/su",
            "/sbin/su",
            "/product/bin/su",
            "/vendor/bin/su",
        )
        return candidates.firstOrNull { File(it).canExecute() } ?: "su"
    }

    private fun execExit(command: String): Int = execWithExit(command).first

    private fun exec(command: String, timeoutMs: Long = 10_000L): String = execWithExit(command, timeoutMs).second

    private fun execWithExit(command: String, timeoutMs: Long = 10_000L): Pair<Int, String> {
        if (closed) return -1 to ""
        val marker = "__WW_DONE_${UUID.randomUUID().toString().replace("-", "")}__"
        return synchronized(shellLock) {
            runCatching {
                ensureShellLocked()
                val stdin = shellStdin ?: return@runCatching -1 to ""
                val stdout = shellStdout ?: return@runCatching -1 to ""
                stdin.write(command)
                stdin.write("\necho \"${marker}:\$?\"\n")
                stdin.flush()

                val sb = StringBuilder(4096)
                var exitCode = -1
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val line = stdout.readLine() ?: break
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
                Log.w(TAG, "Root shell exec error", err)
                closeShell()
                -1 to ""
            }
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun sanitizeShellToken(s: String): String = s.replace(UNSAFE_TOKEN_REGEX, "")

    companion object {
        private const val TAG = "DirectRootService"
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val UNSAFE_TOKEN_REGEX = Regex("[^A-Za-z0-9._-]")

        fun hasSuBinary(): Boolean {
            val candidates = arrayOf(
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/product/bin/su",
                "/debug_ramdisk/su",
            )
            return candidates.any { File(it).exists() } || true // Always allow PATH `su` probe
        }
    }
}
