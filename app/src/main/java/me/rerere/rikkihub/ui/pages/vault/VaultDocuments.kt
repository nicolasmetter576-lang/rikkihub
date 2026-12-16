package me.rerere.rikkihub.ui.pages.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.vault.VaultEntry
import me.rerere.rikkihub.data.vault.VaultState
import me.rerere.rikkihub.data.vault.VaultVersion
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.pages.work.HubRow
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.compose.koinInject
import java.time.Instant

internal fun VaultState.documentsByVersion(): Map<String, Pair<VaultEntry, VaultVersion>> = buildMap {
    this@documentsByVersion.entries.filter { visible(it) && !it.folder }.sortedBy { it.createdAt }.forEach { entry ->
        entry.versions.forEach { version ->
            version.workId?.let { putIfAbsent(it, entry to version) }
        }
    }
}

internal fun WorkVersion.matchingFile(index: Map<String, Pair<VaultEntry, VaultVersion>>) =
    index[id]?.takeIf { (_, v) -> sha256 == v.hash && bytes == v.size }

@Composable
internal fun VaultVersion.versionLabel() = if (backup) stringResource(R.string.vault_backup_version)
else stringResource(R.string.vault_version, number)

@Composable
internal fun VaultDocuments(
    ledger: WorkLedger,
    conversationId: String?,
    privateOnly: Boolean = false,
    onDocument: (WorkVersion) -> Unit,
) {
    val vault = koinInject<WorkVault>()
    val state by vault.state.collectAsStateWithLifecycle()
    val documents by remember(ledger, conversationId) { ledger.observeVersions(conversationId) }
        .collectAsStateWithLifecycle(null)
    val rows = documents ?: return
    val index = remember(state) { state.documentsByVersion() }
    val groups = remember(rows, index, privateOnly) {
        rows.filter { !privateOnly || it.matchingFile(index) == null }
            .groupBy { it.matchingFile(index)?.first?.id ?: it.documentId }
    }
    var expanded by rememberSaveable(conversationId) { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxWidth()) {
        if (groups.isEmpty()) item { Text(stringResource(R.string.work_empty), Modifier.padding(vertical = 12.dp)) }
        groups.forEach { (id, versions) ->
            if (versions.size > 1) item(key = "group/$id") {
                HubRow(Glyphs.Document, versions.first().label, stringResource(R.string.vault_version_count, versions.size),
                    trailing = { GlyphIcon(if (expanded == id) Glyphs.Expand else Glyphs.Forward, null, size = 16.dp) },
                ) { expanded = if (expanded == id) null else id }
            }
            if (versions.size == 1 || expanded == id) items(versions, key = { it.id }) { document ->
                val found = document.matchingFile(index)
                val version = found?.second?.versionLabel() ?: stringResource(R.string.vault_version, document.version)
                val shown = if (conversationId != null && conversationId != document.conversationId) {
                    stringResource(R.string.vault_referenced, version)
                } else version
                val source = when {
                    found == null -> stringResource(R.string.vault_chat_only)
                    found.first.version().id != found.second.id -> stringResource(
                        R.string.vault_current_version, found.first.version().versionLabel(),
                    )
                    else -> state.path(found.first.id)
                }
                Row(Modifier.fillMaxWidth().testTag("work_doc_${document.id}").clickable { onDocument(document) }
                    .padding(start = if (versions.size > 1) 20.dp else 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlyphIcon(Glyphs.Document, null, size = 20.dp, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text(document.label, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("$shown · $source", style = MaterialTheme.typography.bodySmall)
                        Text(Instant.ofEpochMilli(document.createdAt).toLocalDateTime().toString(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
