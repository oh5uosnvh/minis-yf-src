package com.openminis.app.yf

import com.openminis.app.skills.BundledSkillsCore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YF-bundled-skills] Runs the REAL installer against the REAL assets and
 * prints the numbers the release report quotes:
 *
 *   skills / files / per-file sha256 verified / idempotent second pass.
 *
 * The manifest is the oracle: 481 skills, 1524 files (419+1040 original YF
 * skills + 62/484 from the pojia package merged in). Anything less fails.
 */
class BundledSkillsTest {

    private val assets = File("src/main/assets")

    @Test
    fun installsEveryManifestFileAndVerifiesEachHash() {
        val zip = File(assets, "yg_skills.zip")
        val manifestFile = File(assets, "skill_manifest.json")
        assertTrue("missing yg_skills.zip", zip.isFile)
        assertTrue("missing skill_manifest.json", manifestFile.isFile)

        val zipBytes = zip.readBytes()
        val manifestJson = manifestFile.readText()
        val manifest = BundledSkillsCore.parseManifest(manifestJson)
        assertNotNull("manifest unreadable", manifest)

        val root = Files.createTempDirectory("yf-skills").toFile()
        try {
            val report = BundledSkillsCore.install(root, zipBytes, manifestJson)
            println("[skills] ${report}")
            println("[skills] zipBytes=${zipBytes.size} zipSha256=${report.zipSha256}")
            println("[skills] manifest declares skills=${manifest!!.declaredSkillCount} files=${manifest.declaredFileCount}")

            assertTrue("first pass must extract", report.ran)
            assertEquals("skill count must match the manifest", 481, report.skills)
            assertEquals("file count must match the manifest", 1524, report.filesWritten)
            assertEquals("every file must verify", report.verifiedTotal, report.verified)
            assertEquals("no manifest file may be missing", 1524, report.verifiedTotal)
            assertEquals(manifest.declaredSkillCount, report.skills)
            assertEquals(manifest.declaredFileCount, report.filesWritten)

            // Spot-check on disk: a known skill exists with its SKILL.md.
            val sample = File(root, "401-403-bypass/SKILL.md")
            assertTrue("expected ${sample.absolutePath}", sample.isFile)
            assertTrue(sample.readText().isNotBlank())

            // [YF-pojia-bundled] A pojia skill must land in the same tree, so the
            // agent sees both libraries through one directory.
            val pojiaSkill = File(root, "android-dev/SKILL.md")
            assertTrue("expected ${pojiaSkill.absolutePath}", pojiaSkill.isFile)
            assertTrue(pojiaSkill.readText().isNotBlank())

            val marker = BundledSkillsCore.markerFile(root)
            assertTrue("marker must exist", marker.isFile)
            assertTrue(marker.readText().contains(report.zipSha256))

            // Second pass: marker matches ⇒ nothing is re-extracted, and a user
            // edit to a bundled skill is NOT clobbered.
            val edited = File(root, "401-403-bypass/SKILL.md")
            edited.writeText("USER EDIT — must survive")
            val second = BundledSkillsCore.install(root, zipBytes, manifestJson)
            println("[skills] second pass: ${second}")
            assertFalse("second pass must be a no-op", second.ran)
            assertEquals("USER EDIT — must survive", edited.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun tamperedFileAbortsAndNamesTheEntry() {
        val zipBytes = File(assets, "yg_skills.zip").readBytes()
        val manifestJson = File(assets, "skill_manifest.json").readText()
        // Flip one manifest hash: the installer must refuse and say which file.
        val target = "401-403-bypass/SKILL.md"
        val broken = manifestJson.replaceFirst(
            Regex("(\"target\"\\s*:\\s*\"$target\"[^}]*\"sha256\"\\s*:\\s*\")[0-9a-f]{64}"),
            "$1" + "0".repeat(64),
        )
        assertTrue("fixture must have been rewritten", broken != manifestJson)

        val root = Files.createTempDirectory("yf-skills-bad").toFile()
        try {
            val failure = runCatching { BundledSkillsCore.install(root, zipBytes, broken) }.exceptionOrNull()
            assertNotNull("tampered manifest must abort", failure)
            println("[skills] tamper detected: ${failure!!.message}")
            assertTrue(
                "the error must name the offending file",
                failure.message!!.contains(target),
            )
            assertFalse(
                "a failed install must not leave a marker behind",
                BundledSkillsCore.markerFile(root).exists() &&
                    BundledSkillsCore.readMarkerSha(root) == BundledSkillsCore.sha256Hex(zipBytes),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun zipSlipEntriesAreRejectedByThePathGuard() {
        assertFalse(BundledSkillsCore.isSafeRelative("../etc/passwd"))
        assertFalse(BundledSkillsCore.isSafeRelative("/etc/passwd"))
        assertFalse(BundledSkillsCore.isSafeRelative("a/../../b"))
        assertTrue(BundledSkillsCore.isSafeRelative("skill/SKILL.md"))
    }
}
