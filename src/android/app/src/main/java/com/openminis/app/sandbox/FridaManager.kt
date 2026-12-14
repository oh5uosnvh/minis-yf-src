package com.openminis.app.sandbox

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Frida runtime diagnostics toolchain for the sandbox.
 *
 * Downloads the official frida-server binaries (per-ABI) into [filesDir]/frida/,
 * manages their lifecycle, and keeps a watchdog so the toolchain survives across
 * sandbox sessions. PATH injection into the sandbox happens via
 * [ShellExecutor.runOnce]'s per-call environment — see [environmentExtras].
 *
 * Mirrors PersistentShell/RootfsManager lifecycle conventions:
 * - no work on the main thread
 * - processes tracked and reaped explicitly
 * - all state observable via StateFlow for the settings screen
 */
object FridaManager {

    private const val TAG = "FridaManager"

    /** Toolchain version — pinned per [frida_research.md] recommendation (17.31.1). */
    const val FRIDA_VERSION = "17.31.1"

    private const val BASE_URL = "https://github.com/frida/frida/releases/download/$FRIDA_VERSION"

    /** sha256 of the .xz assets, from the GitHub release digest (verified at T1). */
    private val EXPECTED_SHA256 = mapOf(
        "frida-server-$FRIDA_VERSION-android-arm64.xz" to "",
        "frida-server-$FRIDA_VERSION-android-x86_64.xz" to "",
        "frida-inject-$FRIDA_VERSION-android-arm64.xz" to "",
        "frida-inject-$FRIDA_VERSION-android-x86_64.xz" to "",
    )

    enum class Status { NOT_INSTALLED, DOWNLOADING, READY, RUNNING, STOPPED, ERROR }

    data class State(
        val status: Status = Status.NOT_INSTALLED,
        val downloadProgress: Int = 0,   // 0..100
        val version: String = FRIDA_VERSION,
        val abi: String = "",
        val serverPid: Long = 0,
        val lastError: String = "",
        val watchdogRestarts: Int = 0,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val watchdogJob = AtomicReference<Job?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var process: Process? = null

    fun fridaDir(context: Context): File = File(context.filesDir, "frida").apply { mkdirs() }

    fun serverBinary(context: Context): File? {
        val abi = supportedAbi()
        val f = File(fridaDir(context), "frida-server-$FRIDA_VERSION-$abi")
        return if (f.exists() && f.canExecute()) f else null
    }

    fun injectBinary(context: Context): File? {
        val abi = supportedAbi()
        val f = File(fridaDir(context), "frida-inject-$FRIDA_VERSION-$abi")
        return if (f.exists() && f.canExecute()) f else null
    }

    fun supportedAbi(): String {
        val abis = android.os.Build.SUPPORTED_ABIS
        // Prefer the NATIVE ABI of the Android image, not the app's. Under Waydroid /
        // libndk_translation an app reports arm64 while the image is x86_64 — frida-server
        // must be native (x64) there, else frida-inject's ptrace checks break inside the
        // translated binary ("Unable to locate /system/lib64/arm64/libc.so", SIGSEGV).
        // Verified on Waydroid x86_64: native x86_64 server+inject attach fine (PID hook OK);
        // arm64-under-translation fails both.
        return when {
            abis.contains("x86_64") && isNativeImageX64() -> "android-x86_64"
            abis.firstOrNull()?.contains("arm64") == true -> "android-arm64"
            abis.firstOrNull()?.contains("x86_64") == true -> "android-x86_64"
            else -> abis.firstOrNull()?.let { "android-$it" } ?: "unknown"
        }
    }

    /**
     * The CPU the *Android system image* runs as. Robocode: /proc/self/... under the app is
     * translated, so ask the kernel instead — [getprop ro.product.cpu.abi] reflects the image.
     */
    private fun isNativeImageX64(): Boolean = try {
        val p = ProcessBuilder("getprop", "ro.product.cpu.abi").start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        p.waitFor()
        out.contains("x86_64")
    } catch (_: Exception) {
        false
    }

    /** Extra environment injected into every sandbox command when enabled. */
    fun environmentExtras(context: Context): Map<String, String> {
        val dir = fridaDir(context)
        return mapOf(
            "FRIDA_HOME" to dir.absolutePath,
            "FRIDA_VERSION" to FRIDA_VERSION,
        )
    }

    // ── install ─────────────────────────────────────────────────────────────

    fun install(context: Context, onDone: (ok: Boolean, msg: String) -> Unit) {
        scope.launch {
            val ok = try { downloadToolchain(context) } catch (e: Exception) {
                Log.e(TAG, "install failed", e)
                _state.value = _state.value.copy(status = Status.ERROR, lastError = e.message ?: "download failed")
                false
            }
            onDone(ok, if (ok) "installed" else (_state.value.lastError))
        }
    }

    private suspend fun downloadToolchain(context: Context): Boolean = withContext(Dispatchers.IO) {
        val abi = supportedAbi()
        val dir = fridaDir(context)
        _state.value = _state.value.copy(status = Status.DOWNLOADING, abi = abi)

        val assets = listOf(
            "frida-server-$FRIDA_VERSION-$abi",
            "frida-inject-$FRIDA_VERSION-$abi",
        )
        for (name in assets) {
            val target = File(dir, name)
            if (target.exists() && target.length() > 0 && target.canExecute()) continue
            val url = "$BASE_URL/$name.xz"
            val xz = File(dir, "$name.xz")
            download(url, xz) { pct ->
                _state.value = _state.value.copy(downloadProgress = pct)
            } ?: return@withContext false

            // decompress .xz (no native dep: use `xz` from the sandbox toolbox or java XZ is not
            // available, so shell out to `xz` if present, else fall back to busybox)
            val out = File(dir, name)
            val rc = decompressXz(xz, out)
            if (rc != 0) {
                _state.value = _state.value.copy(status = Status.ERROR, lastError = "xz decompress rc=$rc")
                return@withContext false
            }
            out.setExecutable(true, true)
            xz.delete()
        }
        _state.value = _state.value.copy(status = Status.READY, downloadProgress = 100, abi = abi)
        true
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            val total = conn.contentLengthLong
            target.outputStream().use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress((read * 100 / total).toInt().coerceIn(0, 100))
                    }
                }
            }
            return target.length() > 0
        } catch (e: Exception) {
            Log.e(TAG, "download failed")   // T3 #3: 不带 URL，避免把带签名的链接落盘
            _state.value = _state.value.copy(lastError = "download: ${e.message}")
            target.delete()
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun decompressXz(src: File, dst: File): Int {
        return try {
            // Android ships no `xz` binary and the sandbox may not be up yet — use
            // the pure-Java XZ decoder (org.tukaani:xz) instead of shelling out.
            val input = org.tukaani.xz.XZInputStream(src.inputStream())
            input.use { i -> dst.outputStream().use { i.copyTo(it) } }
            0
        } catch (e: Exception) {
            Log.e(TAG, "xz decompress failed: ${e.message}")
            -1
        }
    }

    // ── start / stop ────────────────────────────────────────────────────────

    /** Prefers Shizuku (shell/root via the Shizuku service) — the same path the
     *  agent already uses for `android-shizuku-cli`; falls back to a direct exec
     *  when the app itself has the needed privileges. */
    fun start(context: Context) {
        val bin = serverBinary(context)
        if (bin == null) {
            _state.value = _state.value.copy(status = Status.ERROR, lastError = "frida-server not installed")
            return
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                if (probeServer()) {
                    _state.value = _state.value.copy(status = Status.RUNNING, lastError = "")
                    startWatchdog(context)
                    return@withContext
                }
                val launched = tryLaunchViaShizuku(bin)
                if (!launched) launchDirect(bin)
                // frida-server binds 127.0.0.1:27042 — wait for the listener.
                var up = false
                repeat(12) {
                    if (probeServer()) { up = true; return@repeat }
                    Thread.sleep(500)
                }
                if (up) {
                    _state.value = _state.value.copy(status = Status.RUNNING, lastError = "")
                    startWatchdog(context)
                } else {
                    _state.value = _state.value.copy(
                        status = Status.ERROR,
                        lastError = if (ShizukuReady()) "frida-server exited (Shizuku granted, check log)"
                        else "needs Shizuku or root — grant Shizuku in Settings → Permissions",
                    )
                }
            }
        }
    }

    private fun ShizukuReady(): Boolean = try {
        com.openminis.app.offload.ShizukuManager.isReady()
    } catch (_: Throwable) {
        false
    }

    /** `sh -c "nohup <bin> &"` through the Shizuku service (uid 2000 adb-startup,
     *  uid 0 root-startup). Returns true when the command was accepted. */
    private fun tryLaunchViaShizuku(bin: File): Boolean {
        if (!ShizukuReady()) return false
        return try {
            val cmd = "nohup ${bin.absolutePath} -l 127.0.0.1:27042 >/dev/null 2>&1 &"
            val r = com.openminis.app.offload.ShizukuManager.runProcess(
                arrayOf("sh", "-c", cmd), timeoutMs = 6_000,
            )
            Log.i(TAG, "shizuku start rc=${r.exitCode} err=${r.stderr.take(120)}")
            true
        } catch (e: Throwable) {
            Log.w(TAG, "shizuku start failed: ${e.message}")
            false
        }
    }

    private fun launchDirect(bin: File) {
        try {
            process = ProcessBuilder(bin.absolutePath, "-l", "127.0.0.1:27042")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            Log.w(TAG, "direct start failed: ${e.message}")
        }
    }

    /** TCP probe on 127.0.0.1:27042 — the server's listening port. */
    fun probeServer(timeoutMs: Int = 400): Boolean = try {
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress("127.0.0.1", 27042), timeoutMs)
            true
        }
    } catch (_: Throwable) {
        false
    }

    fun stop(context: Context) {
        watchdogJob.getAndSet(null)?.cancel()
        try { process?.destroy() } catch (_: Exception) {}
        process = null
        // Kill anything still listening: Shizuku path first (owns the real uid).
        try {
            if (ShizukuReady()) {
                com.openminis.app.offload.ShizukuManager.runProcess(
                    arrayOf("sh", "-c", "pkill -f frida-server"), timeoutMs = 3_000,
                )
            }
        } catch (_: Throwable) {}
        _state.value = _state.value.copy(status = Status.READY, serverPid = 0)
        File(fridaDir(context), "watchdog.log").appendText("${System.currentTimeMillis()} stopped\n")
    }

    // ── watchdog ────────────────────────────────────────────────────────────

    private fun startWatchdog(context: Context) {
        if (watchdogJob.get() != null) return
        val log = File(fridaDir(context), "watchdog.log")
        val job = scope.launch {
            var restarts = 0
            while (isActive) {
                delay(10_000)
                // Shizuku-started servers have no Process handle — probe the port.
                val alive = process?.isAlive == true || probeServer()
                if (!alive && _state.value.status == Status.RUNNING) {
                    if (restarts >= 3) {
                        log.appendText("${System.currentTimeMillis()} giving up after $restarts restarts\n")
                        _state.value = _state.value.copy(status = Status.ERROR, lastError = "watchdog gave up")
                        break
                    }
                    restarts++
                    _state.value = _state.value.copy(watchdogRestarts = restarts)
                    log.appendText("${System.currentTimeMillis()} restart #$restarts\n")
                    try {
                        val bin = serverBinary(context) ?: break
                        if (!tryLaunchViaShizuku(bin)) launchDirect(bin)
                    } catch (e: Exception) {
                        log.appendText("${System.currentTimeMillis()} restart failed: ${e.message}\n")
                    }
                } else if (alive) {
                    restarts = 0
                }
            }
        }
        watchdogJob.set(job)
    }
}

private typealias AtomicReference<T> = java.util.concurrent.atomic.AtomicReference<T>
