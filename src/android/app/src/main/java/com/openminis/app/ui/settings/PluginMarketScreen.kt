package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.data.repository.PluginRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.skills.PluginMarket
import com.openminis.app.skills.PluginModels
import com.openminis.app.skills.PluginStore
import com.openminis.app.ui.components.DialogTextField
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.components.openExternalUrl
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * [YF-plugin-market-spec] Settings → 插件. One LazyColumn, exactly as the spec
 * demands:
 *
 *   item        header (market address + refresh + search + category filter)
 *   items       plugin catalogue (icon, title/version/summary, category badge,
 *               official badge, install/uninstall)
 *   item        the "installed" block
 *
 * Tapping a row opens the detail page (also a single LazyColumn) with the full
 * summary, screenshots, homepage, license, source, size, blockedVersions and the
 * explicit "本版不支持" list. A broken/offline market shows the cached copy plus a
 * "刷新失败" hint — it never crashes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginMarketScreen(
    pluginRepository: PluginRepository,
    skillRepository: SkillRepository,
    onBack: () -> Unit,
) {
    val market by pluginRepository.market.collectAsState()
    val installed by pluginRepository.plugins.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lang = Locale.getDefault().language

    var selected by remember { mutableStateOf<PluginModels.MarketPlugin?>(null) }
    var search by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var urlText by remember { mutableStateOf(pluginRepository.baseUrl) }
    var busyName by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { pluginRepository.loadMarket() }

    selected?.let { plugin ->
        PluginDetailScreen(
            plugin = plugin,
            snapshot = market.snapshot,
            installedVersion = installed.firstOrNull { it.packageName == plugin.name }?.version,
            installedInert = installed.firstOrNull { it.packageName == plugin.name }?.let { inst ->
                inst.personaPrefix.isBlank() && inst.personaSuffix.isBlank() && inst.postPrompt.isBlank() && inst.skillIds.isEmpty()
            } == true,
            onInstall = {
                scope.launch {
                    busyName = plugin.name
                    message = null
                    val r = pluginRepository.install(plugin, skillRepository)
                    busyName = null
                    // [YF-plugin-market-real] Name the outcome: skills that went
                    // live, persona injected, or an inert JS-only plugin.
                    message = if (r.ok) {
                        buildString {
                            append(r.message)
                            if (r.skillCount > 0 && !r.message.contains("技能")) append(" · ${r.skillCount} 个技能")
                            if (r.personaInjected && !r.message.contains("persona") && !r.message.contains("人格")) append(" · persona 已注入")
                        }
                    } else r.message
                }
            },
            onUninstall = {
                val pid = installed.firstOrNull { it.packageName == plugin.name }?.pluginId
                if (pid != null) {
                    pluginRepository.uninstall(pid, skillRepository)
                    message = "已卸载"
                }
            },
            busy = busyName == plugin.name,
            message = message,
            onBack = { selected = null },
        )
        return
    }

    SettingsScaffold(title = stringResource(R.string.plugins_market_title), onBack = onBack, scrollable = false) {
        val snapshot = market.snapshot
        val allPlugins = snapshot?.plugins ?: emptyList()
        val filtered = allPlugins.filter { p ->
            val matchesCat = category == null || p.category == category
            val q = search.trim().lowercase()
            val matchesSearch = q.isEmpty() ||
                p.name.lowercase().contains(q) ||
                p.displayTitle(lang).lowercase().contains(q) ||
                p.title.pick(lang).lowercase().contains(q) ||
                p.summary.pick(lang).lowercase().contains(q) ||
                p.summary.pick("en").lowercase().contains(q)
            matchesCat && matchesSearch
        }
        // [YF-plugin-market-real] Chips come from the index's own categories
        // table (23 ids in the live catalogue), not a fixed 5-item list.
        val catTable = snapshot?.categories.orEmpty()
        val catTitles = remember(catTable) { catTable.associate { it.id to it.title } }
        val catIds = remember(allPlugins, catTable) {
            val present = allPlugins.map { it.category }.filter { it.isNotBlank() }.distinct()
            if (catTable.isNotEmpty()) catTable.map { it.id }.filter { it in present } + present.filter { id -> catTable.none { it.id == id } }
            else present
        }

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    DialogTextField(
                        value = urlText,
                        onValueChange = { urlText = it },
                        placeholder = stringResource(R.string.plugins_market_address),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MinisButton(
                            onClick = {
                                pluginRepository.baseUrl = urlText.trim()
                                message = null
                                pluginRepository.loadMarket()
                            },
                            enabled = !market.loading,
                        ) { Text(stringResource(R.string.plugins_action_refresh)) }
                        if (market.loading) {
                            Spacer(Modifier.width(12.dp))
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        Spacer(Modifier.width(12.dp))
                        val count = allPlugins.size
                        Text(
                            text = stringResource(R.string.plugins_count, count),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (market.error != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = market.error!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (message != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = message!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    DialogTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = stringResource(R.string.plugins_search_placeholder),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = category == null,
                            onClick = { category = null },
                            label = { Text(stringResource(R.string.plugins_category_all)) },
                        )
                        for (cat in catIds) {
                            val label = catTitles[cat]?.pick(lang)?.takeIf { it.isNotBlank() } ?: cat
                            FilterChip(
                                selected = category == cat,
                                onClick = { category = if (category == cat) null else cat },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }

            if (allPlugins.isEmpty()) {
                item {
                    Text(
                        text = when {
                            market.loading -> stringResource(R.string.plugins_loading)
                            market.error != null -> stringResource(R.string.plugins_refresh_failed)
                            else -> stringResource(R.string.plugins_no_plugins)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                    )
                }
            } else if (filtered.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.plugins_search_no_match, search.trim()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                    )
                }
            } else {
                items(filtered, key = { it.name }) { plugin ->
                    val inst = installed.firstOrNull { it.packageName == plugin.name }
                    PluginRow(
                        plugin = plugin,
                        lang = lang,
                        official = snapshot?.policy?.isOfficial(plugin.name) == true,
                        installedVersion = inst?.version,
                        blocked = snapshot?.policy?.isBlocked(plugin.name, plugin.version) == true,
                        busy = busyName == plugin.name,
                        onClick = { selected = plugin },
                        onInstall = {
                            scope.launch {
                                busyName = plugin.name
                                message = null
                                val r = pluginRepository.install(plugin, skillRepository)
                                busyName = null
                                message = if (r.ok) {
                                    buildString {
                                        append(r.message)
                                        if (r.skillCount > 0 && !r.message.contains("技能")) append(" · ${r.skillCount} 个技能")
                                        if (r.personaInjected && !r.message.contains("persona") && !r.message.contains("人格")) append(" · persona 已注入")
                                    }
                                } else r.message
                            }
                        },
                        onUninstall = {
                            inst?.let {
                                pluginRepository.uninstall(it.pluginId, skillRepository)
                                message = "已卸载"
                            }
                        },
                    )
                }
            }

            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        text = stringResource(R.string.plugins_installed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.5.sp,
                    )
                    if (installed.isEmpty()) {
                        Text(
                            text = stringResource(R.string.plugins_none_installed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        installed.forEach { p ->
                            InstalledRow(
                                plugin = p,
                                onUninstall = {
                                    pluginRepository.uninstall(p.pluginId, skillRepository)
                                    message = "已卸载 ${p.title}"
                                },
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginRow(
    plugin: PluginModels.MarketPlugin,
    lang: String,
    official: Boolean,
    installedVersion: String?,
    blocked: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Outlined.Widgets,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = plugin.displayTitle(lang),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (official) {
                        Spacer(Modifier.width(6.dp))
                        Badge(stringResource(R.string.plugins_badge_official), MaterialTheme.colorScheme.primary)
                    }
                }
                Text(
                    text = "${plugin.name} · v${plugin.version} · ${plugin.category}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = plugin.summary.pick(lang),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
                if (blocked) {
                    Text(
                        text = stringResource(R.string.plugins_blocked_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            when {
                installedVersion != null -> MinisTextButton(onClick = onUninstall) {
                    Text(stringResource(R.string.plugins_action_uninstall), fontSize = 12.sp)
                }
                blocked -> MinisTextButton(onClick = {}, enabled = false) {
                    Text(stringResource(R.string.plugins_blocked), fontSize = 12.sp)
                }
                else -> MinisButton(onClick = onInstall, enabled = !busy) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.plugins_action_install), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun InstalledRow(plugin: PluginStore.InstalledPlugin, onUninstall: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(plugin.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            Text(
                text = listOfNotNull(
                    plugin.packageName.takeIf { it.isNotBlank() },
                    "v${plugin.version}".takeIf { plugin.version.isNotBlank() },
                    "${plugin.skillIds.size} 个技能".takeIf { plugin.skillIds.isNotEmpty() },
                    "不支持 ${plugin.unsupported.size} 项".takeIf { plugin.unsupported.isNotEmpty() },
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MinisTextButton(onClick = onUninstall) {
            Text(stringResource(R.string.plugins_action_uninstall), fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PluginDetailScreen(
    plugin: PluginModels.MarketPlugin,
    snapshot: PluginModels.MarketSnapshot?,
    installedVersion: String?,
    installedInert: Boolean = false,
    busy: Boolean,
    message: String?,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lang = Locale.getDefault().language
    val policy = snapshot?.policy
    val blocked = policy?.isBlocked(plugin.name, plugin.version) == true
    val official = policy?.isOfficial(plugin.name) == true
    // [YF-plugin-market-spec] Detail page shows the real license + unpacked size,
    // fetched from the npm packument for the exact version. Best-effort: when the
    // registry is unreachable it degrades to a placeholder, never crashes.
    var npmMeta by remember(plugin.name, plugin.version) { mutableStateOf<PluginMarket.NpmMeta?>(null) }
    var inspect by remember(plugin.name, plugin.version) { mutableStateOf<PluginMarket.RemoteInspect?>(null) }
    var inspecting by remember(plugin.name, plugin.version) { mutableStateOf(true) }
    LaunchedEffect(plugin.name, plugin.version) {
        npmMeta = runCatching { PluginMarket.fetchNpmMeta(plugin.name, plugin.version) }.getOrNull()
        // [YF-plugin-market-real] What this build can actually apply from this
        // package (skills / persona) vs what needs the Node host.
        inspect = runCatching { PluginMarket.inspectRemote(plugin.name, plugin.version) }.getOrNull()
        inspecting = false
    }

    SettingsScaffold(title = plugin.displayTitle(lang), onBack = onBack, scrollable = false) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = plugin.displayTitle(lang),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (official) {
                            Spacer(Modifier.width(6.dp))
                            Badge(stringResource(R.string.plugins_badge_official), MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text(
                        text = "${plugin.name} · v${plugin.version} · ${plugin.category}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = plugin.summary.pick(lang),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row {
                        if (installedVersion != null) {
                            MinisButton(onClick = onUninstall, enabled = !busy) {
                                Text(stringResource(R.string.plugins_action_uninstall))
                            }
                        } else {
                            MinisButton(onClick = onInstall, enabled = !busy && !blocked) {
                                if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                else Text(stringResource(R.string.plugins_action_install))
                            }
                        }
                    }
                    if (installedInert) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.plugins_installed_inert),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (message != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            // [YF-plugin-verdict] One unambiguous verdict first: does installing
            // this change anything in this build, or not?
            item {
                SettingsSection(header = stringResource(R.string.plugins_effective_header)) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        when {
                            inspecting -> Text(
                                text = stringResource(R.string.plugins_effective_inspecting),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            inspect == null -> Text(
                                text = stringResource(R.string.plugins_effective_unknown),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            else -> {
                                val ins = inspect!!
                                if (ins.effective) {
                                    Text(
                                        text = stringResource(R.string.plugins_verdict_effective),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    val lines = buildList {
                                        add(stringResource(
                                            if (ins.kind == "skill") R.string.plugins_effective_kind_skill else R.string.plugins_effective_kind_cordis,
                                        ))
                                        if (ins.skillCount > 0) add(stringResource(R.string.plugins_effective_skills, ins.skillCount))
                                        if (ins.persona) add(stringResource(R.string.plugins_effective_persona))
                                    }
                                    lines.forEach { line ->
                                        Text(
                                            text = "· $line",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                } else {
                                    Text(
                                        text = stringResource(R.string.plugins_verdict_inert),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = stringResource(R.string.plugins_verdict_inert_reason),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                if (ins.unsupported.isNotEmpty()) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = stringResource(R.string.plugins_unsupported_header),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    ins.unsupported.forEach { u ->
                                        Text(
                                            text = "✕ $u",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (blocked) {
                item {
                    SettingsSection(header = stringResource(R.string.plugins_blocked_hint)) {
                        Text(
                            text = stringResource(R.string.plugins_blocked_versions, (policy?.blockedVersions?.get(plugin.name) ?: emptySet()).joinToString(", ")),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }

            item {
                SettingsSection(header = stringResource(R.string.plugins_detail_meta)) {
                    DetailLine(stringResource(R.string.plugins_detail_source), PluginMarket.npmTarballUrl(plugin.name, plugin.version), monospace = true,
                        onTap = { openExternalUrl(context, PluginMarket.npmTarballUrl(plugin.name, plugin.version)) })
                    if (!plugin.homepage.isNullOrBlank()) {
                        DetailLine(stringResource(R.string.plugins_detail_homepage), plugin.homepage!!, onTap = { openExternalUrl(context, plugin.homepage!!) })
                    }
                    val licenseText = npmMeta?.license?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.plugins_detail_license_at_install)
                    DetailLine(stringResource(R.string.plugins_detail_license), licenseText)
                    val sizeFallback = stringResource(R.string.plugins_detail_at_install)
                    val sizeText = npmMeta?.let { m -> if (m.unpackedSize > 0) humanBytes(m.unpackedSize) else sizeFallback } ?: sizeFallback
                    DetailLine(stringResource(R.string.plugins_detail_size), sizeText)
                    if (plugin.screenshots.isNotEmpty()) {
                        DetailLine(stringResource(R.string.plugins_detail_screenshots), "${plugin.screenshots.size}")
                    }
                }
            }

            if (plugin.screenshots.isNotEmpty()) {
                item {
                    SettingsSection(header = stringResource(R.string.plugins_detail_screenshots)) {
                        plugin.screenshots.forEach { url ->
                            Text(
                                text = url,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openExternalUrl(context, url) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String, monospace: Boolean = false, onTap: (() -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(90.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.let {
                if (monospace) it.copy(fontFamily = FontFamily.Monospace) else it
            },
            color = if (onTap != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 3,
        )
    }
}

@Composable
private fun Badge(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/** Bytes → "1.6 MB" style, for the detail page's unpacked size row. */
private fun humanBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return if (i == 0) "$bytes B" else String.format("%.1f %s", v, units[i])
}
