package com.openminis.app.skills

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File

/**
 * [YF-bundled-skills] Android side of [BundledSkillsCore]: reads the two assets
 * out of the APK and installs the 418-skill library into
 * `<filesDir>/minis-global/skills`.
 *
 * First launch extracts and verifies 1035 files (~6 MB); every later launch
 * reads the marker, sees the same zip hash and returns immediately — so a
 * restart costs one asset read, never a re-extract, and never clobbers a skill
 * the user has since edited.
 *
 * A verification failure is recorded in [lastError] and logged with the exact
 * manifest entry that disagreed (the core names it), and the marker is NOT
 * written — so the next launch retries instead of shipping a half-verified
 * library forever.
 */
object BundledSkillsInstaller {

    private const val TAG = "BundledSkills"

    const val ZIP_ASSET = "yg_skills.zip"
    const val MANIFEST_ASSET = "skill_manifest.json"

    @Volatile
    var lastReport: BundledSkillsCore.Report? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun skillsRoot(context: Context): File = File(context.filesDir, "minis-global/skills")

    /** @return the report, or null when the asset is missing / verification failed (see [lastError]). */
    fun install(context: Context, force: Boolean = false): BundledSkillsCore.Report? = try {
        val zip = context.assets.open(ZIP_ASSET).use { it.readBytes() }
        val manifest = context.assets.open(MANIFEST_ASSET).use {
            String(it.readBytes(), Charsets.UTF_8)
        }
        val report = BundledSkillsCore.install(skillsRoot(context), zip, manifest, force)
        lastReport = report
        lastError = null
        AppLogger.info(TAG, report.toString())
        report
    } catch (t: Throwable) {
        lastError = t.message ?: t.javaClass.simpleName
        AppLogger.warning(TAG, "bundled skills install FAILED: $lastError")
        null
    }
}
