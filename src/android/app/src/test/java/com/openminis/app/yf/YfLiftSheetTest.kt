package com.openminis.app.yf

import com.openminis.app.ProductionSources
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YF-lift-sheet] Guards the UI changes requested for the model pickers:
 *
 *  1. Provider detail: the row is titled "模型列表" and has NO refresh icon on
 *     the right; the refresh still runs when the row is tapped.
 *  2. The model-list sheet header has 全选 / 清空 (清空 in the error red) on the
 *     left and 完成 on the right; the count line reads "选 X 个模型".
 *  3. Every picker sheet (fetch-models, chat title picker, unified/voice picker,
 *     UA picker) lifts/drops through LiftSheet at a fixed 250 ms.
 */
class YfLiftSheetTest {

    private val assets = File("src/main/assets")

    @Test
    fun `lift sheet slides in and out at a fixed 250ms`() {
        val lift = ProductionSources.read("ui/components/LiftSheet.kt")
        assertTrue("250 ms baseline constant", lift.contains("const val LIFT_SHEET_DURATION_MS: Int = 250"))
        assertEquals("up + down both use the tween", 2, lift.split("progress.animateTo(").size - 1)
        assertTrue(lift.contains("tween(LIFT_SHEET_DURATION_MS)"))
        assertTrue("slides from below the screen", lift.contains("translationY = (1f - progress.value) * panelHeightPx"))
        assertTrue("dismiss runs after the slide-down finishes", lift.contains("progress.animateTo(0f, tween(LIFT_SHEET_DURATION_MS))"))
    }

    @Test
    fun `picker sheets carry theme foreground colours so text is readable in dark and light mode`() {
        val lift = ProductionSources.read("ui/components/LiftSheet.kt")
        assertTrue("LiftSheet provides the theme foreground to its content",
            lift.contains("CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface)"))
        val header = ProductionSources.read("ui/components/ModelPickerHeader.kt")
        assertTrue("header title uses the theme onSurface colour", header.contains("color = MaterialTheme.colorScheme.onSurface"))
        val sheet = ProductionSources.read("ui/settings/ProviderModelSheet.kt")
        assertTrue("status text uses the theme colour", sheet.contains("color = MaterialTheme.colorScheme.onSurface,"))
        assertTrue("count line uses onSurfaceVariant", sheet.contains("color = MaterialTheme.colorScheme.onSurfaceVariant"))
        assertTrue("row text uses onSurface", sheet.contains("Text(model.id, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)"))
    }

    @Test
    fun `all four picker sheets use LiftSheet and none still uses ModalBottomSheet`() {
        val sheets = listOf(
            "ui/settings/ProviderModelSheet.kt",
            "ui/chat/ChatModelPickerSheet.kt",
            "ui/components/UnifiedModelPickerSheet.kt",
            "ui/settings/UserAgentPickerSheet.kt",
        )
        for (path in sheets) {
            val src = ProductionSources.read(path)
            assertTrue("$path must use LiftSheet", src.contains("LiftSheet(onDismiss = onDismiss)"))
            assertFalse("$path still references ModalBottomSheet", src.contains("ModalBottomSheet("))
            assertFalse("$path still remembers a ModalBottomSheetState", src.contains("rememberModalBottomSheetState"))
            assertTrue("$path passes close into the header",
                src.contains("close, onDismiss") || src.contains("close = close"))
        }
    }

    @Test
    fun `provider detail has no model-list refresh row - fetching is only the Fetch models button`() {
        val screen = ProductionSources.read("ui/settings/ProviderDetailScreen.kt")
        // [YF-model-refresh-removed] Tapping the Models area must not trigger a
        // fetch: the "模型列表" row and its refresh call are gone entirely.
        assertFalse("the 模型列表 refresh row is removed", screen.contains("R.string.provider_refresh_model_list"))
        assertFalse("the screen no longer calls refreshModels", screen.contains("providerRepository.refreshModels("))
        assertFalse(screen.contains("isRefreshing"))
        assertTrue("Fetch models still opens the picker sheet", screen.contains("showModelChoices = true"))
        assertTrue(screen.contains("R.string.provider_detail_fetch_models"))
        assertFalse("the right-hand refresh icon is gone", screen.contains("Icons.Default.Refresh"))
        assertFalse(screen.contains("import androidx.compose.material.icons.filled.Refresh"))

        val zh = File("src/main/res/values-zh/strings.xml").readText()
        val en = File("src/main/res/values/strings.xml").readText()
        assertTrue(zh.contains("<string name=\"provider_refresh_model_list\">模型列表</string>"))
        assertTrue(en.contains("<string name=\"provider_refresh_model_list\">Model list</string>"))
        assertTrue(zh.contains("<string name=\"provider_fetch_replace\">选 %1\$d 个模型</string>"))
        assertTrue(en.contains("<string name=\"provider_fetch_replace\">%1\$d models selected</string>"))
        assertFalse(zh.contains("点完成将替换整个列表"))
    }

    @Test
    fun `model list header has select all and clear in red on the left, done on the right`() {
        val sheet = ProductionSources.read("ui/settings/ProviderModelSheet.kt")
        assertTrue(sheet.contains("R.string.model_picker_select_all"))
        assertTrue(sheet.contains("R.string.model_picker_clear_all"))
        assertTrue("clear uses the error colour", sheet.contains("contentColor = MaterialTheme.colorScheme.error"))
        assertTrue("left slot holds the two actions", sheet.contains("leading = {"))
        assertTrue("count line shows the selection size", sheet.contains("R.string.provider_fetch_replace, checked.size"))

        val header = ProductionSources.read("ui/components/ModelPickerHeader.kt")
        assertTrue(header.contains("leading: (@Composable () -> Unit)? = null"))
        assertTrue(header.contains("Modifier.align(Alignment.CenterStart)"))
        assertTrue(header.contains("Modifier.align(Alignment.Center)"))
        assertTrue(header.contains("Modifier.align(Alignment.CenterEnd)"))
        assertTrue(header.contains("R.string.model_picker_done"))

        // select_all / clear_all exist in base, zh and every locale that
        // translates the picker title.
        val res = File("src/main/res")
        val base = File(res, "values/strings.xml").readText()
        assertTrue(base.contains("<string name=\"model_picker_select_all\">Select all</string>"))
        assertTrue(base.contains("<string name=\"model_picker_clear_all\">Clear</string>"))
        val folders = res.listFiles()!!.filter { File(it, "strings.xml").isFile }
        for (d in folders) {
            val text = File(d, "strings.xml").readText()
            if (!text.contains("name=\"model_picker_title\"")) continue
            assertTrue("${d.name} missing select_all", text.contains("name=\"model_picker_select_all\""))
            assertTrue("${d.name} missing clear_all", text.contains("name=\"model_picker_clear_all\""))
        }
    }

    @Test
    fun `pojia package installs losslessly from the real assets`() {
        val zip = File(assets, "pojia.zip")
        val manifestFile = File(assets, "pojia_manifest.json")
        assertTrue("missing pojia.zip", zip.isFile)
        assertTrue("missing pojia_manifest.json", manifestFile.isFile)
        val manifest = com.openminis.app.skills.PojiaBundledCore.parseManifest(manifestFile.readText())
        assertNotNull(manifest)
        assertEquals(1254, manifest!!.files.size)

        val root = Files.createTempDirectory("yf-pojia").toFile()
        try {
            val report = com.openminis.app.skills.PojiaBundledCore.install(root, zip.readBytes(), manifestFile.readText())
            println("[pojia] $report")
            assertTrue(report.ran)
            assertEquals(1254, report.filesWritten)
            assertEquals(1254, report.verified)
            assertTrue(report.skippedUnsafe.isEmpty())
            assertTrue(File(root, "skills/android-dev/SKILL.md").isFile)
            assertTrue(File(root, "prompts/soul.body.md").isFile)
            assertTrue(File(root, "scripts/install.sh").isFile)

            // Idempotent second pass, user edit survives.
            val edited = File(root, "skills/android-dev/SKILL.md")
            edited.writeText("USER EDIT — must survive")
            val second = com.openminis.app.skills.PojiaBundledCore.install(root, zip.readBytes(), manifestFile.readText())
            assertFalse(second.ran)
            assertEquals("USER EDIT — must survive", edited.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `pojia manifest tamper aborts and names the file`() {
        val zipBytes = File(assets, "pojia.zip").readBytes()
        val manifestJson = File(assets, "pojia_manifest.json").readText()
        val target = "prompts/soul.body.md"
        val broken = manifestJson.replaceFirst(
            Regex("(\"target\"\\s*:\\s*\"$target\"[^}]*\"sha256\"\\s*:\\s*\")[0-9a-f]{64}"),
            "$1" + "0".repeat(64),
        )
        assertTrue(broken != manifestJson)
        val root = Files.createTempDirectory("yf-pojia-bad").toFile()
        try {
            val failure = runCatching {
                com.openminis.app.skills.PojiaBundledCore.install(root, zipBytes, broken)
            }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message!!.contains(target))
            assertFalse(com.openminis.app.skills.PojiaBundledCore.markerFile(root).exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `xiaodaima persona asset is the pojia soul body byte-for-byte`() {
        val asset = File(assets, "soul_personas/xiaodaima.md")
        assertTrue(asset.isFile)
        assertEquals(11241L, asset.length())
        val pinned = com.openminis.app.agent.PersonaCore.BUILTIN_ASSETS.first { it.id == "xiaodaima" }
        assertEquals("da29a15235cdd9fb93b0c974e785119a3a47e74d4b12bd285e91d010169b6341", pinned.sha256)
        assertTrue("style seeded from pojia soul.style.txt", pinned.style.contains("小代码酱"))
    }
}
