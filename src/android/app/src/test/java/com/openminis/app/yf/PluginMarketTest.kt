package com.openminis.app.yf

import com.openminis.app.ProductionSources
import com.openminis.app.agent.PluginPromptRenderer
import com.openminis.app.skills.PluginMarket
import com.openminis.app.skills.PluginModels
import java.io.File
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

    // [YF-plugin-market-real] The live catalogue (awesome-dsh-plugin.com,
    // 8,600+ entries) differs from the spec sample: `title` is a plain string,
    // categories are 23 ids (workflow/ui/memory...), descriptions are en+zh.

    @Test
    fun liveCatalogueShapeParsesTitleAsPlainStringAndKeeps23Categories() {
        val live = """
            {
              "format": 1,
              "title": {"en": "Awesome DSH Plugin", "zh": "Awesome DSH Plugin 插件精选"},
              "metadata": {"categories": {
                "workflow": {"title": {"en": "Workflow & Automation", "zh": "工作流与自动化"}},
                "ui": {"title": {"en": "UI Enhancements", "zh": "UI 增强"}}
              }},
              "plugins": [
                {
                  "name": "dsh-plan-note",
                  "title": "0-0-user/dsh-plan-note",
                  "description": {"en": "Inline annotations", "zh": "给计划评审加批注"},
                  "homepage": "https://awesome-dsh-plugin.com/p/0-0-user/dsh-plan-note/",
                  "metadata": {"category": "workflow"},
                  "versions": [{"version": "0.1.2", "publishTimestamp": 1794238659}]
                },
                {
                  "name": "@scope/dsh-theme",
                  "title": "some-owner/dsh-theme",
                  "description": {"en": "A theme"},
                  "metadata": {"category": "ui"},
                  "versions": [{"version": "1.0.0"}]
                }
              ]
            }
        """.trimIndent()
        val snap = PluginModels.parseSnapshot(live, null, null)
        assertEquals(2, snap.plugins.size)
        val p = snap.plugins.first()
        assertEquals("0-0-user/dsh-plan-note", p.title.pick("en"))
        assertEquals("dsh-plan-note", p.displayTitle("zh"))
        assertEquals("给计划评审加批注", p.summary.pick("zh"))
        assertEquals("workflow", p.category)
        assertEquals(listOf("workflow", "ui"), snap.categories.map { it.id })
        assertEquals("工作流与自动化", snap.categories.first().title.pick("zh"))
        // An unknown category id is kept as-is, not collapsed to "other".
        val odd = PluginModels.parseIndexPlugins(
            """{"plugins":[{"name":"x","title":"x","description":{"en":"d"},"metadata":{"category":"custom-cat"},"versions":[{"version":"1.0.0"}]}]}""",
        )
        assertEquals("custom-cat", odd.single().category)
    }

    @Test
    fun compactCacheRoundTripsPluginsCategoriesAndTitles() {
        val snap = PluginModels.parseSnapshot(indexJson, null, null)
        val compact = PluginModels.encodeCompact(snap)
        val back = PluginModels.parseCompact(compact)!!
        assertEquals(snap.plugins.size, back.plugins.size)
        val a = snap.plugins.first { it.name == "@scope/dsh-weather" }
        val b = back.plugins.first { it.name == "@scope/dsh-weather" }
        assertEquals(a.version, b.version)
        assertEquals(a.category, b.category)
        assertEquals(a.title.pick("zh"), b.title.pick("zh"))
        assertEquals(a.summary.pick("en"), b.summary.pick("en"))
        assertEquals(a.homepage, b.homepage)
        // A raw index.json is not a compact cache: parseCompact declines it so
        // the caller falls back to parseSnapshot (which reads categories too).
        assertTrue(PluginModels.parseCompact(indexJson) == null)
        assertTrue(PluginModels.parseSnapshot(indexJson, null, null).plugins.isNotEmpty())
    }

    @Test
    fun defaultMarketIsTheLiveCatalogueNotTheDeadHost() {
        assertTrue(PluginMarket.DEFAULT_BASE.startsWith("https://awesome-dsh-plugin.com"))
        assertFalse(PluginMarket.DEFAULT_BASE.contains("go.dshtui.com"))
        assertTrue(PluginMarket.FALLBACK_BASES.any { it.contains("dsh-plugin-catalog") })
        val repo = ProductionSources.read("data/repository/PluginRepository.kt")
        assertTrue("legacy dead base is migrated on read", repo.contains("LEGACY_DEAD_BASE"))
        val load = repo.substringAfter("fun loadMarket()").take(400)
        assertTrue("cached catalogue is loaded inside the IO scope, not on main",
            load.trimStart().startsWith("{\n        scope.launch {") &&
                load.contains("PluginMarket.loadCached(appContext)") &&
                load.indexOf("scope.launch") < load.indexOf("PluginMarket.loadCached(appContext)"))
        val market = ProductionSources.read("skills/PluginMarket.kt")
        assertTrue("compact cache is written and read", market.contains("PluginModels.encodeCompact(snap)") &&
            market.contains("PluginModels.parseCompact(index)"))
    }

    @Test
    fun verdictIsExplicitInTheDetailUiAndNoStaticUnsupportedListRemains() {
        val screen = ProductionSources.read("ui/settings/PluginMarketScreen.kt")
        assertTrue("effective verdict string", screen.contains("R.string.plugins_verdict_effective"))
        assertTrue("inert verdict string", screen.contains("R.string.plugins_verdict_inert"))
        assertTrue("inert reason string", screen.contains("R.string.plugins_verdict_inert_reason"))
        assertFalse("the old static UNSUPPORTED_FEATURES list is gone", screen.contains("UNSUPPORTED_FEATURES"))
        val zh = File("src/main/res/values-zh/strings.xml").readText()
        assertTrue(zh.contains("<string name=\"plugins_verdict_inert\">✘ 不会生效</string>"))
        assertTrue(zh.contains("对模型的行为没有任何影响"))
        val store = ProductionSources.read("skills/PluginStore.kt")
        assertTrue("installed plugin exposes effective", store.contains("val effective: Boolean"))
        assertTrue(store.contains("不会生效：仅 JS 功能，本版无 Node 宿主"))
        val market = ProductionSources.read("skills/PluginMarket.kt")
        assertTrue("install message says 不会生效", market.contains("不会生效：已保存文件"))
        val core = ProductionSources.read("skills/PluginPackageCore.kt")
        assertTrue(core.contains("fun isEffective(c: Classification)"))
        assertTrue(core.contains("fun hasDeclarativePrompt(spec: CordisSpec)"))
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
