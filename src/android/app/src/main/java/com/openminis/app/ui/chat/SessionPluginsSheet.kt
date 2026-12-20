package com.openminis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.data.repository.PluginRepository
import com.openminis.app.skills.PluginStore
import com.openminis.app.ui.components.DialogTextField
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.settings.SettingsSwitch

/**
 * [YF-session-plugins] Per-session enable/disable of installed plugins.
 *
 * Mirrors [SessionSkillsSheet] / [SessionMcpsSheet] (same [StandardChatSheet]
 * shell, same search + Enable-All/Disable-All header, same Switch rows) but is
 * built as a SINGLE LazyColumn — the crash rule that forbids nesting a
 * LazyColumn inside a Column(verticalScroll) applies here too. The sheet body is
 * a fixed-height Box (StandardChatSheet gives it a bounded height), so a single
 * LazyColumn is the correct scroller.
 *
 * Semantics are identical to skills: the toggle is per session, defaults to ON,
 * persists by sessionId, and takes effect immediately (the system prompt and the
 * skills fragment both consult [PluginRepository.isEnabledForSession]).
 */
@Composable
fun SessionPluginsSheet(
    sessionId: String,
    pluginRepository: PluginRepository,
    onDismiss: () -> Unit,
) {
    val plugins by pluginRepository.plugins.collectAsState()

    val overrides = remember(plugins) {
        mutableStateMapOf<String, Boolean>().apply {
            for (p in plugins) put(p.pluginId, pluginRepository.isEnabledForSession(p.pluginId, sessionId))
        }
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    var searchQuery by remember { mutableStateOf("") }

    val filtered by remember(plugins) {
        derivedStateOf {
            val q = searchQuery.trim().lowercase()
            if (q.isEmpty()) plugins
            else plugins.filter {
                it.title.lowercase().contains(q) ||
                    it.packageName.lowercase().contains(q) ||
                    it.summary.lowercase().contains(q)
            }
        }
    }

    fun setAll(enabled: Boolean) {
        for (p in filtered) {
            overrides[p.pluginId] = enabled
            pluginRepository.setSessionOverride(sessionId, p.pluginId, enabled)
        }
    }

    StandardChatSheet(
        title = stringResource(R.string.session_plugins_title),
        onDismiss = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
        ) {
            if (plugins.isEmpty()) {
                item { EmptyPluginsCard() }
            } else {
                item {
                    Column {
                        DialogTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = stringResource(R.string.plugins_search_placeholder),
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.session_skills_header_installed),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.5.sp,
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            MinisTextButton(
                                onClick = { setAll(true) },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 8.dp, vertical = 0.dp,
                                ),
                            ) { Text(stringResource(R.string.session_skills_enable_all), fontSize = 12.sp) }
                            MinisTextButton(
                                onClick = { setAll(false) },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 8.dp, vertical = 0.dp,
                                ),
                            ) { Text(stringResource(R.string.session_skills_disable_all), fontSize = 12.sp) }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.plugins_search_no_match, searchQuery),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        )
                    }
                } else {
                    items(filtered, key = { it.pluginId }) { plugin ->
                        PluginSessionRow(
                            plugin = plugin,
                            enabled = overrides[plugin.pluginId] ?: true,
                            isExpanded = expanded[plugin.pluginId] == true,
                            onToggle = { enabled ->
                                overrides[plugin.pluginId] = enabled
                                pluginRepository.setSessionOverride(sessionId, plugin.pluginId, enabled)
                            },
                            onExpandToggle = { expanded[plugin.pluginId] = expanded[plugin.pluginId] != true },
                        )
                    }
                }
                item { Spacer(modifier = Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun PluginSessionRow(
    plugin: PluginStore.InstalledPlugin,
    enabled: Boolean,
    isExpanded: Boolean,
    onToggle: (Boolean) -> Unit,
    onExpandToggle: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onExpandToggle)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Widgets,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = plugin.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (plugin.version.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "v${plugin.version}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = plugin.displaySummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(8.dp))
            SettingsSwitch(checked = enabled, onCheckedChange = onToggle)
        }

        if (isExpanded) {
            PluginSessionDetail(plugin)
        }
    }
}

@Composable
private fun PluginSessionDetail(plugin: PluginStore.InstalledPlugin) {
    Column(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
        if (plugin.personaPrefix.isNotBlank()) {
            Text(
                text = stringResource(R.string.session_plugins_persona_preview),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val preview = if (plugin.personaPrefix.length > 400) {
                plugin.personaPrefix.substring(0, 400) + "…"
            } else plugin.personaPrefix
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
            )
        }
        if (!plugin.effective) {
            Text(
                text = stringResource(R.string.plugins_verdict_inert_reason),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            Text(
                text = stringResource(R.string.session_plugins_skills_count, plugin.skillIds.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (plugin.unsupported.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.session_plugins_unsupported),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            plugin.unsupported.forEach {
                Text(
                    text = "· $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun EmptyPluginsCard() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Outlined.Widgets,
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
            )
            Text(
                stringResource(R.string.session_plugins_empty_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.session_plugins_empty_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
    }
}
