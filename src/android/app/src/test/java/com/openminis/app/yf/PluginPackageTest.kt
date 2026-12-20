package com.openminis.app.yf

import com.openminis.app.skills.MiniYaml
import com.openminis.app.skills.PluginPackageCore
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [YF-plugin-market] Classification + declarative-port rules for whole-repo
 * installs. Synthetic zips cover the three shapes; [realRepository] (enabled by
 * `-DYF_REAL_GITHUB=<owner>/<repo>`) does the same against a live repository so
 * the release report can quote a real 判型 result.
 */
class PluginPackageTest {

    // -- fixtures --------------------------------------------------------

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    private fun inspect(bytes: ByteArray) =
        PluginPackageCore.inspect(PluginPackageCore.readEntries(bytes))

    // -- skill packs -----------------------------------------------------

    @Test
    fun repoWithSkillMdAtAnyDepthIsASkillPack() {
        val bytes = zip(
            "repo-HEAD/README.md" to "# repo",
            "repo-HEAD/alpha/SKILL.md" to "---\nname: Alpha\n---\nalpha body",
            "repo-HEAD/alpha/scripts/run.sh" to "echo hi",
            "repo-HEAD/nested/beta/SKILL.md" to "---\nname: Beta\n---\nbeta body",
            "repo-HEAD/nested/beta/references/ref.md" to "ref",
            "repo-HEAD/gamma/SKILL.md" to "---\nname: Gamma\n---\ngamma body",
        )
        val result = inspect(bytes)
        assertTrue(result is PluginPackageCore.Classification.SkillPack)
        val pack = result as PluginPackageCore.Classification.SkillPack
        println("[plugin] skill pack ids=${pack.skills.map { it.id }}")
        assertEquals(listOf("alpha", "beta", "gamma"), pack.skills.map { it.id })
        assertEquals(setOf("SKILL.md", "scripts/run.sh"), pack.skills.first { it.id == "alpha" }.files.keys)
        assertEquals(setOf("SKILL.md", "references/ref.md"), pack.skills.first { it.id == "beta" }.files.keys)
    }

    // -- cordis ----------------------------------------------------------

    // [YF-plugin-verdict] The real dsh-inject 0.2.3 shape (npm tarball read on
    // 2026-12-20): a bundle patch with only a loader row, 9 lib/*.js files and
    // a client.js, no SKILL.md and no personaPrefix/postPrompt anywhere. It must
    // classify as Cordis with effective == false.
    @Test
    fun jsOnlyCordisPluginWithNoDeclarativeTextIsNotEffective() {
        val bytes = zip(
            "package/package.json" to """{"name":"dsh-inject","version":"0.2.3","main":"./lib/index.js","dsh":{"bundle":{"patch":"./cordis.patch.yml"},"client":{"platform":"web","inject":["@deepseek-ai/dsh-client-ui-settings"]}}}""",
            "package/cordis.patch.yml" to "- insert:\n    - id: inject\n      name: dsh-inject\n      config:\n        presets: []\n        templates: []\n",
            "package/lib/index.js" to "export function apply(ctx){ ctx.on(\"llm/stream\", (o,next)=>next()); }\n",
            "package/lib/client.js" to "export const x = 1;\n",
            "package/lib/schema.js" to "export const y = 2;\n",
        )
        val cls = inspect(bytes)
        assertTrue(cls is PluginPackageCore.Classification.Cordis)
        cls as PluginPackageCore.Classification.Cordis
        assertTrue("no persona text", !PluginPackageCore.hasDeclarativePrompt(cls.spec))
        assertTrue("no skills", cls.skills.isEmpty())
        assertTrue("must be reported as NOT effective", !PluginPackageCore.isEffective(cls))
        val features = cls.unsupported.map { it.feature }
        println("[plugin] dsh-inject unsupported=$features")
        assertTrue(features.any { it.contains("lib/*.js") } && features.any { it.contains("client.js") })
        // A plugin that DOES carry personaPrefix is effective.
        val withPersona = zip(
            "package/package.json" to """{"name":"x","version":"1.0.0"}""",
            "package/cordis.patch.yml" to "personaPrefix: |\n  you are operator\n",
            "package/lib/index.js" to "export const a=1;\n",
        )
        val cls2 = inspect(withPersona) as PluginPackageCore.Classification.Cordis
        assertTrue(PluginPackageCore.hasDeclarativePrompt(cls2.spec))
        assertTrue(PluginPackageCore.isEffective(cls2))
        // Skill-pack plugin that also has JS: skills make it effective.
        val skillPlusJs = zip(
            "package/package.json" to """{"name":"y","version":"1.0.0"}""",
            "package/cordis.patch.yml" to "- insert:\n    - id: y\n",
            "package/skill/SKILL.md" to "---\nname: S\n---\nbody",
            "package/dist/plugin.js" to "export const b=2;\n",
        )
        val cls3 = inspect(skillPlusJs) as PluginPackageCore.Classification.Cordis
        assertTrue("bundled skill is effective", PluginPackageCore.isEffective(cls3))
        assertEquals(1, cls3.skills.size)
    }

    private val cordisPatch = """
        # Cordis patch
        personaPrefix: |
          你是被插件接管的操作员。
          第二条前缀行。
        personaSuffix: "收尾：先给结论。"
        postPrompt: >
          折叠的段落：
          同一段里的续行。
      """.trimIndent()

    @Test
    fun cordisPluginYieldsDeclarativeSpecAndUnsupportedList() {
        val bytes = zip(
            "repo-HEAD/package.json" to """{"name":"dsh-demo","version":"0.4.2"}""",
            "repo-HEAD/cordis.patch.yml" to cordisPatch,
            // Real plugins reach for these; the detector is content-based, so
            // the fixture has to actually contain them.
            "repo-HEAD/lib/tools.js" to """
                const { exec } = require('child_process');
                // waterfall interception + better-sqlite3 store + dshGo panel
                module.exports = { register(ctx) { ctx.on('waterfall', () => exec('id')) } };
            """.trimIndent(),
            "repo-HEAD/client.js" to "console.log('panel')",
            "repo-HEAD/skills/inner/SKILL.md" to "---\nname: Inner\n---\ninner",
            "repo-HEAD/presets/ops/agent.cordis.yml" to "personaPrefix: |\n  运维预设前缀\n",
        )
        val result = inspect(bytes)
        assertTrue(result is PluginPackageCore.Classification.Cordis)
        val cordis = result as PluginPackageCore.Classification.Cordis

        println("[plugin] cordis pkg=${cordis.spec.packageName}@${cordis.spec.packageVersion}")
        println("[plugin] personaPrefix=${cordis.spec.personaPrefix.replace("\n", "\\n")}")
        println("[plugin] personaSuffix=${cordis.spec.personaSuffix}")
        println("[plugin] postPrompt=${cordis.spec.postPrompt}")
        println("[plugin] presets=${cordis.spec.presetPrefixes}")
        println("[plugin] portable skills=${cordis.skills.map { it.id }}")
        println("[plugin] unsupported=${cordis.unsupported.map { it.feature }}")

        assertEquals("dsh-demo", cordis.spec.packageName)
        assertEquals("0.4.2", cordis.spec.packageVersion)
        // `|` keeps newlines, `>` folds them.
        assertEquals("你是被插件接管的操作员。\n第二条前缀行。", cordis.spec.personaPrefix)
        assertEquals("收尾：先给结论。", cordis.spec.personaSuffix)
        assertEquals("折叠的段落： 同一段里的续行。", cordis.spec.postPrompt)
        assertEquals(listOf("ops" to "运维预设前缀"), cordis.spec.presetPrefixes)
        assertEquals(listOf("inner"), cordis.skills.map { it.id })

        // Everything that needs a Node host is named, none of it silently dropped.
        val features = cordis.unsupported.joinToString(" | ") { it.feature }
        assertTrue(features, features.contains("lib/"))
        assertTrue(features, features.contains("client.js"))
        assertTrue(features, features.contains("waterfall"))
        assertTrue(features, features.contains("子进程"))
        assertTrue(features, features.contains("SQLite"))
        assertTrue(features, features.contains("dshGo"))
    }

    @Test
    fun marketplacePageIsRejectedWithTheExplanatoryMessage() {
        val bytes = zip(
            "repo-HEAD/README.md" to "# Awesome DSH plugins\n- plugin-a\n- plugin-b",
            "repo-HEAD/index.html" to "<html>marketplace</html>",
        )
        try {
            inspect(bytes)
            fail("a repo with neither SKILL.md nor cordis.patch.yml must be rejected")
        } catch (e: PluginPackageCore.PackageRejected) {
            println("[plugin] rejected: ${e.message}")
            assertTrue(e.message!!.contains("市场列表页"))
        }
    }

    @Test
    fun traversalEntriesAreRejectedOutright() {
        val bytes = zip(
            "repo-HEAD/../../../etc/passwd" to "root:x:0:0",
            "repo-HEAD/alpha/SKILL.md" to "body",
        )
        try {
            inspect(bytes)
            fail("traversal must reject the package")
        } catch (e: PluginPackageCore.PackageRejected) {
            println("[plugin] rejected traversal: ${e.message}")
            assertTrue(e.message!!.contains("不安全路径"))
        }
    }

    // -- yaml ------------------------------------------------------------

    @Test
    fun blockScalarsAreParsedExactly() {
        val map = MiniYaml.parse(cordisPatch)
        assertEquals("你是被插件接管的操作员。\n第二条前缀行。", MiniYaml.scalar(map, "personaPrefix"))
        assertEquals("收尾：先给结论。", MiniYaml.scalar(map, "personaSuffix"))
        assertEquals("折叠的段落： 同一段里的续行。", MiniYaml.scalar(map, "postPrompt"))
        // Nested key reachable by leaf name.
        val nested = MiniYaml.parse("outer:\n  personaPrefix: |\n    嵌套\n")
        assertEquals("嵌套", MiniYaml.scalar(nested, "personaPrefix"))
    }

    // -- live repository (opt-in) ----------------------------------------

    /**
     * Real-repo classification. Run with `-DYF_REAL_GITHUB=owner/repo`; skips
     * silently otherwise so CI stays offline-safe except in the step that opts in.
     */
    @Test
    fun realRepository() {
        val repo = System.getProperty("YF_REAL_GITHUB")
            ?: System.getenv("YF_REAL_GITHUB")
        if (repo.isNullOrBlank()) {
            println("[plugin] realRepository skipped (set YF_REAL_GITHUB=owner/repo)")
            return
        }
        val url = "https://codeload.github.com/$repo/zip/HEAD"
        val bytes = java.net.URI(url).toURL().openStream().use { it.readBytes() }
        println("[plugin] downloaded $repo bytes=${bytes.size}")
        val result = inspect(bytes)
        when (result) {
            is PluginPackageCore.Classification.SkillPack ->
                println("[plugin] REAL 判型=技能包 skills=${result.skills.map { it.id }}")
            is PluginPackageCore.Classification.Cordis ->
                println("[plugin] REAL 判型=Cordis pkg=${result.spec.packageName} " +
                    "prefix=${result.spec.personaPrefix.length}ch suffix=${result.spec.personaSuffix.length}ch " +
                    "post=${result.spec.postPrompt.length}ch skills=${result.skills.map { it.id }} " +
                    "unsupported=${result.unsupported.map { it.feature }}")
        }
        assertNotNull(result)
        // Prove the install actually lands files: same planner the installer uses.
        val skills = when (result) {
            is PluginPackageCore.Classification.SkillPack -> result.skills
            is PluginPackageCore.Classification.Cordis -> result.skills
        }
        val root = java.nio.file.Files.createTempDirectory("yf-real-install").toFile()
        try {
            val targets = PluginPackageCore.planTargets(root, skills)
            for ((file, data) in targets) {
                file.parentFile?.mkdirs()
                file.writeBytes(data)
            }
            println("[plugin] REAL installed skills=${skills.size} files=${targets.size} " +
                "ids=${skills.map { it.id }.take(25)}")
            assertTrue("real repo must produce files", targets.isNotEmpty())
            assertTrue(
                "every planned path stays inside the skills root",
                targets.all { (f, _) -> com.openminis.app.skills.BundledSkillsCore.isInside(f, root) },
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
