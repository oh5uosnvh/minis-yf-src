package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.skills.PluginInstaller
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisTextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [YF-plugin-market] Install a whole GitHub repository as skills and/or a
 * declaratively-ported Cordis plugin, and manage what has been installed.
 *
 * The result panel is deliberately explicit about three things, because the
 * point of this screen is that "installed successfully" must never mean
 * "installed and silently useless":
 *
 *   - 判型 (what the repo is): skill pack or Cordis plugin,
 *   - 生效项 (what this build actually applied),
 *   - 本版不支持 (what it could not, and why) — listed, never hidden.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginInstallScreen(
    skillRepository: SkillRepository,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<PluginInstaller.Installed?>(null) }
    var installed by remember { mutableStateOf<List<PluginInstaller.InstalledRecord>>(emptyList()) }

    fun refresh() {
        scope.launch {
            installed = withContext(Dispatchers.IO) { PluginInstaller.installedRecords(context) }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    // [YF-crash-fix-infinite-height] SettingsScaffold defaults to scrollable=true,
    // which wraps its content in Column(Modifier.verticalScroll(...)). Nesting the
    // single LazyColumn below inside that unbounded scroll column measures the
    // LazyColumn with an infinite max height and throws
    // "Vertically scrollable component was measured with an infinity maximum
    // height constraints, which is disallowed." This page owns its own scrolling
    // via the one LazyColumn, so the scaffold must not scroll: pass scrollable=false.
    SettingsScaffold(title = "插件 / 技能包", onBack = onBack, scrollable = false) {
        LazyColumn(modifier = Modifier.fillMaxWidth().fillMaxSize()) {
            item {
                SettingsSection(
                    header = "从 GitHub 安装",
                    footer = "支持整仓地址（https://github.com/owner/repo）。仓库里任意层级有 SKILL.md 就按技能包装，" +
                        "package.json + cordis.patch.yml 就按 Cordis 插件做声明式移植；两者都没有会被拒绝，并提示可能是市场列表页。",
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        OutlinedTextField(
                            value = url,
                            onValueChange = { url = it },
                            label = { Text("仓库地址") },
                            singleLine = false,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MinisButton(
                                onClick = {
                                    busy = true
                                    error = null
                                    result = null
                                    scope.launch {
                                        try {
                                            val r = withContext(Dispatchers.IO) {
                                                PluginInstaller.install(context, url.trim(), skillRepository)
                                            }
                                            result = r
                                            refresh()
                                        } catch (t: Throwable) {
                                            error = t.message ?: t.javaClass.simpleName
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                enabled = !busy && url.isNotBlank(),
                            ) { Text(if (busy) "安装中…" else "安装") }
                            if (busy) {
                                Spacer(Modifier.height(0.dp))
                                CircularProgressIndicator(modifier = Modifier.padding(start = 12.dp).height(18.dp))
                            }
                        }
                    }
                }
            }

            if (error != null) {
                item {
                    SettingsSection(header = "安装失败") {
                        Text(
                            error!!,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }

            if (result != null) {
                item {
                    val r = result!!
                    SettingsSection(header = "安装结果") {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = if (r.kind == PluginInstaller.Kind.CORDIS) "判型：Cordis / DSH 插件（声明式移植）"
                                else "判型：技能包",
                                fontSize = 14.sp,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text("生效项：${r.skillIds.size} 个技能" +
                                if (r.skillIds.isNotEmpty()) "（${r.skillIds.joinToString(", ")}）" else "",
                                fontSize = 13.sp)
                            if (r.personaPrefix.isNotBlank()) {
                                Text("personaPrefix：${r.personaPrefix.length} 字符，已注入系统提示", fontSize = 13.sp)
                            }
                            if (r.personaSuffix.isNotBlank()) {
                                Text("personaSuffix：${r.personaSuffix.length} 字符，已注入系统提示", fontSize = 13.sp)
                            }
                            if (r.postPrompt.isNotBlank()) {
                                Text("postPrompt：${r.postPrompt.length} 字符，已注入系统提示", fontSize = 13.sp)
                            }
                            if (r.unsupported.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text("本版不支持：", fontSize = 14.sp, color = MaterialTheme.colorScheme.error)
                                r.unsupported.forEach {
                                    Text("· $it", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            item {
                SettingsSection(
                    header = "已安装（可按来源卸载）",
                    footer = "卸载只删带 .plugin-id 标记的目录，你自己写的技能不会被碰。",
                ) {
                    if (installed.isEmpty()) {
                        Text(
                            "还没有通过仓库安装过东西。",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }

            items(installed) { record ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(record.pluginId, fontSize = 14.sp)
                        Text(
                            "${record.kind} · ${record.skillIds.size} 个技能" +
                                if (record.unsupported.isEmpty()) "" else " · 不支持 ${record.unsupported.size} 项",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (record.sourceUrl.isNotBlank()) {
                            Text(record.sourceUrl, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    MinisTextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                PluginInstaller.uninstall(context, record.pluginId, skillRepository)
                            }
                            refresh()
                        }
                    }) { Text("卸载") }
                }
            }
        }
    }
}
