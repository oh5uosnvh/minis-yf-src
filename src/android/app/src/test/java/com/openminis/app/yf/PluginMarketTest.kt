package com.openminis.app.yf

import com.openminis.app.agent.PluginPromptRenderer
import com.openminis.app.skills.PluginMarket
import com.openminis.app.skills.PluginModels
import com.openminis.app.skills.PluginPackageCore
import com.openminis.app.skills.PluginTar
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [YF-plugin-market-spec] JVM tests for the market's PURE layers — the exact
 * rules a reviewer can re-run without a device:
 *
 *   - exact-version gate, blocked-version policy, official-identity parse
 *   - index.json / dsh-go.json lenient parsing (unknown kinds ignored)
 *   - npm tarball extraction guards (traversal / colon / symlink rejected)
 *   - declarative persona fragment really reaches the composed prompt
 *
 * The device-only checks (logcat render, real install, per-session prompt
 * capture) are documented in the acceptance report; this file proves the logic
 * they exercise.
 */
class PluginMarketTest {

    // -- semantic version -------------------------------------------------

    @Test
    fun exactVersionAcceptsSemverRejectsRangesAndTags() {
        assertTrue(PluginModels.isExactVersion("1.2.3"))
        assertTrue(PluginModels.isExactVersion("0.0.1"))
        assertTrue(PluginModels.isExactVersion("1.2.3-rc.1"))
        assertTrue(PluginModels.isExactVersion("2.0.0-alpha"))
        assertFalse(PluginModels.isExactVersion("latest"))
        assertFalse(PluginModels.isExactVersion("^1.2.3"))
        assertFalse(PluginModels.isExactVersion("1.2"))
        assertFalse(PluginModels.isExactVersion("1"))
        assertFalse(PluginModels.isExactVersion(">=1.0.0"))
        assertFalse(PluginModels.isExactVersion("1.2.3-beta+build")) // build metadata not accepted by this gate
    }

    // -- index.json -------------------------------------------------------

    private val indexJson = """
        {
          "format": 1,
          "title": {"zh": "DSH Go 插件市场", "en": "DSH Go plugins"},
          "metadata": {"categories": {"tools": {"title": {"en": "tools"}}}},
          "plugins": [
            {
              "name": "@scope/dsh-weather",
              "title": {"zh": "天气", "en": "Weather"},
              "description": {"zh": "查看天气", "en": "Forecasts"},
              "homepage": "https://github.com/someone/dsh-weather",
              "metadata": {"category": "tools"},
              "versions": [{"version": "1.2.0", "publishTimestamp": 1700000000, "source": {"type": "npm"}}]
            },
            {
              "name": "dsh-context",
              "title": {"zh": "上下文", "en": "Context"},
              "description": {"en": "Context usage"},
              "metadata": {"category": "tools"},
              "versions": [{"version": "0.78.2"}]
            },
            {
              "name": "no-version",
              "title": {"en": "x"},
              "description": {"en": "x"},
              "metadata": {"category": "other"},
              "versions": []
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesIndexAndSkipsVersionlessEntries() {
        val plugins = PluginModels.parseIndexPlugins(indexJson)
        println("[market] parsed plugins = " + plugins.map { it.name + "@" + it.version })
        assertEquals(2, plugins.size)
        val weather = plugins.first { it.name == "@scope/dsh-weather" }
        assertEquals("1.2.0", weather.version)
        assertEquals("tools", weather.category)
        assertEquals("Weather", weather.title.pick("en"))
        assertEquals("天气", weather.title.pick("zh-CN"))
        assertEquals("Forecasts", weather.summary.pick("en"))
        assertEquals("https://github.com/someone/dsh-weather", weather.homepage)
    }

    @Test
    fun badIndexJsonYieldsEmptyListNotThrow() {
        assertTrue(PluginModels.parseIndexPlugins("{not json").isEmpty())
        assertTrue(PluginModels.parseIndexPlugins("").isEmpty())
        assertTrue(PluginModels.parseIndexPlugins(null).isEmpty())
    }

    // -- policy.json ------------------------------------------------------

    @Test
    fun parsesPolicyOfficialAndBlocked() {
        val policy = PluginModels.parsePolicy(
            """{"officialPackages":["@ccch1mneyyy/dsh-media"],"blockedVersions":{"dsh-context":["0.78.1","0.78.2"]}}""",
        )
        assertTrue(policy.isOfficial("@ccch1mneyyy/dsh-media"))
        assertFalse(policy.isOfficial("dsh-context"))
        assertTrue(policy.isBlocked("dsh-context", "0.78.2"))
        assertFalse(policy.isBlocked("dsh-context", "0.78.3"))
        assertFalse(policy.isBlocked("other", "1.0.0"))
    }

    // -- dsh-go.json ------------------------------------------------------

    @Test
    fun workshopIgnoresUnknownKinds() {
        val workshop = PluginModels.parseWorkshop(
            """
            {"schema":1,"generatedAt":"2026-01-01T00:00:00Z",
             "features":{"uploads":true,"companion":false},
             "entries":[
               {"kind":"pet","id":"cat","version":"1.0.0","title":{"zh":"猫","en":"Cat"},"author":"a","license":"MIT","source":"https://x","url":"/market/workshop/pet/cat/1.0.0/abc.zip","sha256":"aa","size":10,"blockedVersions":[]},
               {"kind":"widget","id":"weird","version":"1.0.0","title":{"en":"W"},"author":"a","license":"MIT","source":"https://x","url":"x","sha256":"aa","size":10,"blockedVersions":[]}
             ],
             "withdrawn":[]}
            """.trimIndent(),
        )
        assertTrue(workshop != null)
        // pet is a known kind, widget is unknown and must be ignored.
        assertEquals(listOf("cat"), workshop!!.entries.map { it.id })
    }

    // -- tarball extraction guards ---------------------------------------

    private fun putString(arr: ByteArray, offset: Int, len: Int, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(len, bytes.size)) arr[offset + i] = bytes[i]
    }

    private fun tarHeader(name: String, size: Int, typeflag: Char): ByteArray {
        val h = ByteArray(512)
        putString(h, 0, 100, name)
        putString(h, 100, 8, "0000644")      // mode
        putString(h, 108, 8, "0000000")      // uid
        putString(h, 116, 8, "0000000")      // gid
        putString(h, 124, 12, String.format("%011o", size))
        putString(h, 136, 12, String.format("%011o", 0))
        h[156] = typeflag.code.toByte()
        putString(h, 257, 6, "ustar")
        h[263] = '0'.code.toByte()
        h[264] = '0'.code.toByte()
        return h
    }

    private fun tarGz(files: List<Triple<String, Char, ByteArray>>): ByteArray {
        val tar = ByteArrayOutputStream()
        for ((name, type, data) in files) {
            tar.write(tarHeader(name, data.size, type))
            if (data.isNotEmpty()) {
                tar.write(data)
                val pad = (512 - data.size % 512) % 512
                if (pad > 0) tar.write(ByteArray(pad))
            }
        }
        tar.write(ByteArray(1024)) // two zero blocks = end of archive
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(tar.toByteArray()) }
        return gz.toByteArray()
    }

    @Test
    fun extractsUstarAndClassifiesSkillPack() {
        val bytes = tarGz(
            listOf(
                Triple("package/alpha/SKILL.md", '0', "---\nname: Alpha\n---\nbody".toByteArray()),
                Triple("package/alpha/scripts/run.sh", '0', "echo hi".toByteArray()),
            ),
        )
        val entries = PluginTar.readEntries(bytes)
        println("[tar] entries = " + entries.map { it.name })
        assertEquals(2, entries.size)
        // stripWrapper drops the leading package/ so the classifier sees repo-relative paths.
        val stripped = PluginPackageCore.stripWrapper(entries)
        assertTrue(stripped.any { it.name == "alpha/SKILL.md" })
        val cls = PluginPackageCore.inspect(entries)
        assertTrue(cls is PluginPackageCore.Classification.SkillPack)
        assertEquals(listOf("alpha"), (cls as PluginPackageCore.Classification.SkillPack).skills.map { it.id })
    }

    @Test
    fun rejectsPathTraversal() {
        val bytes = tarGz(listOf(Triple("package/../evil.sh", '0', "x".toByteArray())))
        try {
            PluginTar.readEntries(bytes)
            fail("expected traversal rejection")
        } catch (e: Exception) {
            println("[tar] traversal rejected: ${e.message}")
        }
    }

    @Test
    fun rejectsColonInPath() {
        val bytes = tarGz(listOf(Triple("package/a:b.txt", '0', "x".toByteArray())))
        try {
            PluginTar.readEntries(bytes)
            fail("expected colon rejection")
        } catch (e: Exception) {
            println("[tar] colon rejected: ${e.message}")
        }
    }

    @Test
    fun rejectsSymlinkEntry() {
        val bytes = tarGz(listOf(Triple("package/link", '2', ByteArray(0))))
        try {
            PluginTar.readEntries(bytes)
            fail("expected symlink rejection")
        } catch (e: Exception) {
            println("[tar] symlink rejected: ${e.message}")
        }
    }

    // -- prompt composition ----------------------------------------------

    @Test
    fun emptyFragmentsLeavePromptByteIdentical() {
        val body = "You are a capable assistant."
        assertEquals(body, PluginPromptRenderer.compose(emptyList(), body))
    }

    @Test
    fun personaPrefixReachesComposedPrompt() {
        val frag = PluginPromptRenderer.Fragment(
            pluginId = "dsh-context",
            personaPrefix = "你是被插件接管的操作员。",
            personaSuffix = "收尾：先给结论。",
            postPrompt = "",
        )
        val out = PluginPromptRenderer.compose(listOf(frag), "BASE_IDENTITY")
        println("[prompt] composed length=${out.length}")
        assertTrue("prefix text must reach the prompt", out.contains("你是被插件接管的操作员。"))
        assertTrue("suffix text must reach the prompt", out.contains("收尾：先给结论。"))
        assertTrue(out.contains("BASE_IDENTITY"))
    }

    // -- helpers ----------------------------------------------------------

    @Test
    fun npmTarballUrlMatchesRegistryLayout() {
        assertEquals(
            "https://registry.npmjs.org/@scope/dsh-weather/-/dsh-weather-1.2.0.tgz",
            PluginMarket.npmTarballUrl("@scope/dsh-weather", "1.2.0"),
        )
        assertEquals(
            "https://registry.npmjs.org/dsh-context/-/dsh-context-0.78.2.tgz",
            PluginMarket.npmTarballUrl("dsh-context", "0.78.2"),
        )
    }

    @Test
    fun pluginIdIsFilesystemSafeAndVersionBound() {
        val id = PluginMarket.pluginIdFor("@scope/dsh-weather", "1.2.0", ByteArray(16) { 7 })
        println("[market] pluginId=$id")
        assertTrue(id.matches(Regex("[a-z0-9._-]+")))
        assertTrue(id.contains("1.2.0"))
        val id2 = PluginMarket.pluginIdFor("@scope/dsh-weather", "1.2.0", ByteArray(16) { 8 })
        assertNotEquals(id, id2) // hash suffix changes with different bytes
    }
}
