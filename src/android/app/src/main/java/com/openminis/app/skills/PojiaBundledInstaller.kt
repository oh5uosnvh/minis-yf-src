package com.openminis.app.skills

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File

/**
 * [YF-pojia-bundled] Android side of [PojiaBundledCore]: reads `pojia.zip` +
 * `pojia_manifest.json` out of the APK and installs the package tree into
 * `<filesDir>/minis-global/pojia`.
 *
 * Also seeds the pojia memory files on first run — `minis-global/memory/GLOBAL.md`
 * from `assets/pojia_seed/GLOBAL.md` only when it does not exist yet (never
 * overwrites a user's own memory), and the 小代码酱 persona's style/name/lang
 * defaults. The persona body itself ships as `assets/soul_personas/xiaodaima.md`
 * (pinned in PersonaCore) and is activated via PersonaStore.
 */
object PojiaBundledInstaller {

    private const val TAG = "PojiaBundled"

    const val ZIP_ASSET = "pojia.zip"
    const val MANIFEST_ASSET = "pojia_manifest.json"

    @Volatile
    var lastReport: PojiaBundledCore.Report? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun pojiaRoot(context: Context): File = File(context.filesDir, "minis-global/pojia")

    fun install(context: Context, force: Boolean = false): PojiaBundledCore.Report? = try {
        val zip = context.assets.open(ZIP_ASSET).use { it.readBytes() }
        val manifest = context.assets.open(MANIFEST_ASSET).use {
            String(it.readBytes(), Charsets.UTF_8)
        }
        val report = PojiaBundledCore.install(pojiaRoot(context), zip, manifest, force)
        lastReport = report
        lastError = null
        AppLogger.info(TAG, report.toString())
        report
    } catch (t: Throwable) {
        lastError = t.message ?: t.javaClass.simpleName
        AppLogger.warning(TAG, "pojia install FAILED: $lastError")
        null
    }

    /**
     * First-run seed of the pojia memory files. Each file is written ONLY when
     * it does not already exist — a user's own GLOBAL.md / SOUL.md is never
     * overwritten. Returns the number of files seeded.
     */
    fun seedMemory(context: Context): Int {
        var seeded = 0
        val memoryDir = File(context.filesDir, "minis-global/memory").apply { mkdirs() }
        runCatching {
            val global = File(memoryDir, "GLOBAL.md")
            if (!global.isFile) {
                context.assets.open("pojia_seed/GLOBAL.md").use { input ->
                    global.writeBytes(input.readBytes())
                }
                seeded += 1
            }
        }.onFailure { AppLogger.warning(TAG, "GLOBAL.md seed failed: ${it.message}") }
        return seeded
    }
}
