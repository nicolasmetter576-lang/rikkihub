package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.formLabel
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.rikkihub.web.routes.StorageDeleteOutcome
import me.rerere.rikkihub.web.routes.StorageDeleter
import me.rerere.rikkihub.web.routes.StorageProtectionEvaluator
import me.rerere.rikkihub.web.routes.StorageProtectionFacts
import me.rerere.rikkihub.web.routes.StorageProtectionReason
import me.rerere.rikkihub.web.routes.filterStorageFiles
import me.rerere.rikkihub.web.routes.cleanStorageFilesProtected
import me.rerere.rikkihub.web.routes.collectSettingsFileRefs
import org.koin.compose.koinInject
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingFilesPage(
    filesManager: FilesManager = koinInject(),
    conversationRepo: ConversationRepository = koinInject(),
    settingsStore: SettingsStore = koinInject(),
    chatService: ChatService = koinInject(),
) {
    val context = LocalContext.current
    val gridState = rememberLazyStaggeredGridState()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val folders = remember { listOf(FileFolders.UPLOAD) }

    val evaluator = remember(conversationRepo, settingsStore, chatService) {
        StorageProtectionEvaluator(
            dbHasReference = { url, relativePath ->
                conversationRepo.hasStorageFileReference(url, relativePath)
            },
            sessionRefUrls = { chatService.referencedFileUrlsSnapshot() },
            settingsRefUrls = {
                collectSettingsFileRefs(
                    settingsStore.settingsFlow.value.takeUnless { it.init } ?: error("settings not loaded")
                )
            },
            isRetained = { relativePath -> conversationRepo.isRetained(relativePath) },
            dbCollectReferencedUploadPaths = { candidates ->
                conversationRepo.collectReferencedUploadPaths(candidates)
            },
            activeRetainedPaths = { now ->
                conversationRepo.getActiveRetainedPaths(now)
            },
            restoreGeneration = { conversationRepo.getRestoreGenerationStamp() },
        )
    }
    val deleter = remember(evaluator, filesManager) {
        StorageDeleter(
            evaluator = evaluator,
            registry = filesManager.attachmentLeases,
            resolveUpload = { id -> filesManager.resolveUploadEntity(id) },
            deleteRow = { id -> filesManager.deleteManagedRow(id) },
        )
    }

    // 预先获取字符串资源
    val deletedToast = stringResource(R.string.setting_files_page_deleted_toast)
    val deleteFailedToast = stringResource(R.string.setting_files_page_delete_failed_toast)
    val deleteProtectedToast = stringResource(R.string.setting_files_page_delete_protected_toast)
    val cleanedToast = stringResource(R.string.setting_files_page_cleaned_toast)
    val cleanFailedToast = stringResource(R.string.setting_files_page_clean_failed_toast)

    var selectedFolder by remember { mutableStateOf(FileFolders.UPLOAD) }
    var pendingDelete by remember { mutableStateOf<ManagedFileEntity?>(null) }
    var showCleanSheet by remember { mutableStateOf(false) }
    var selectedCleanRange by remember { mutableStateOf(CleanRange.DAYS_7) }
    var cleaning by remember { mutableStateOf(false) }
    val rawFiles = remember(filesManager, selectedFolder) { filesManager.observe(selectedFolder) }
        .collectAsState(initial = emptyList()).value
    val files = remember(rawFiles, selectedFolder) {
        if (selectedFolder == FileFolders.UPLOAD) {
            rawFiles.filterNot { me.rerere.ai.provider.AIAvatar.isDedicatedAvatarPrefix(it.relativePath) }
        } else rawFiles
    }
    val totalSize = remember(files) { files.sumOf { it.sizeBytes }.fileSizeToString() }

    if (pendingDelete != null) {
        val target = pendingDelete!!
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.setting_files_page_delete_file_title)) },
            text = { Text(target.displayName) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (settingsStore.settingsFlow.value.init) {
                                runCatching { settingsStore.settingsSnapshot() }
                            }
                            when (val resolved = deleter.resolve(target.id)) {
                                is StorageDeleter.Resolve.NotFound -> toaster.show(deleteFailedToast)
                                is StorageDeleter.Resolve.Found -> {
                                    when (val outcome = deleter.deleteResolved(resolved.entity, resolved.file)) {
                                        is StorageDeleteOutcome.Deleted -> toaster.show(deletedToast)
                                        is StorageDeleteOutcome.Protected -> {
                                            val onlyCheckFailed =
                                                outcome.reasons == listOf(StorageProtectionReason.CHECK_FAILED.wireName)
                                            toaster.show(
                                                if (onlyCheckFailed) deleteFailedToast else deleteProtectedToast
                                            )
                                        }
                                        is StorageDeleteOutcome.Failed -> toaster.show(deleteFailedToast)
                                    }
                                }
                            }
                            pendingDelete = null
                        }
                    }
                ) {
                    Text(stringResource(R.string.setting_files_page_delete_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.setting_files_page_cancel_action))
                }
            }
        )
    }

    if (showCleanSheet) {
        var estimates by remember(files) { mutableStateOf<Map<CleanRange, CleanEstimate>?>(null) }
        LaunchedEffect(files) {
            estimates = withContext(Dispatchers.IO) {
                if (settingsStore.settingsFlow.value.init) {
                    runCatching { settingsStore.settingsSnapshot() }
                }
                val now = System.currentTimeMillis()
                val batch = evaluator.prepareBatch(files.map { it.relativePath }, now)
                val sizes = mutableMapOf<Long, Long>()
                for (entity in files) {
                    currentCoroutineContext().ensureActive()
                    val file = filesManager.resolveUploadFile(entity) ?: continue
                    val facts = StorageProtectionFacts(
                        relativePath = entity.relativePath,
                        canonicalFileUrl = "file://${file.absolutePath}",
                        leaseExpiresAt = filesManager.attachmentLeases.leaseExpiry(entity.relativePath),
                        nowMillis = now,
                    )
                    if (batch.evaluateProtection(facts).isEmpty()) {
                        sizes[entity.id] = file.length()
                    }
                }
                CleanRange.entries.associateWith { range ->
                    val eligible = filterStorageFiles(files, query = null, olderThanDays = range.days, nowMillis = now)
                    val deletable = eligible.filterTo(mutableSetOf()) { it.id in sizes }
                    CleanEstimate(
                        files = deletable,
                        bytes = deletable.sumOf { sizes.getValue(it.id) },
                        skipped = eligible.size - deletable.size,
                    )
                }
            }
        }
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        ModalBottomSheet(
            onDismissRequest = { showCleanSheet = false },
            sheetState = sheetState,
        ) {
            CleanFilesSheet(
                selectedRange = selectedCleanRange,
                estimates = estimates,
                onRangeSelected = { selectedCleanRange = it },
                onClean = { estimate ->
                    showCleanSheet = false
                    cleaning = true
                    scope.launch {
                        val summary = try {
                            withContext(Dispatchers.IO) {
                                // Recheck protection without expanding the set the user approved.
                                cleanStorageFilesProtected(
                                    entities = filesManager.list(selectedFolder).filter { it in estimate.files },
                                    olderThanDays = null,
                                    nowMillis = System.currentTimeMillis(),
                                    evaluator = evaluator,
                                    deleter = deleter,
                                    resolveFile = filesManager::resolveUploadFile,
                                )
                            }
                        } finally {
                            cleaning = false
                        }
                        when {
                            summary.failedCount > 0 -> toaster.show(cleanFailedToast)
                            summary.skippedProtectedCount > 0 -> toaster.show(
                                context.getString(
                                    R.string.setting_files_page_cleaned_with_protected_toast,
                                    summary.deletedCount,
                                    summary.skippedProtectedCount,
                                )
                            )
                            summary.deletedCount == 0 -> toaster.show(context.getString(R.string.setting_files_clean_empty))
                            else -> toaster.show(cleanedToast)
                        }
                    }
                },
            )
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Column {
                        Text(stringResource(R.string.setting_files_page_title), maxLines = 1)
                        Text(
                            stringResource(R.string.setting_files_total, files.size, totalSize),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalFinishes.current.barInk.copy(alpha = .8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(
                        onClick = { showCleanSheet = true },
                        enabled = files.isNotEmpty() && !cleaning,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Clean,
                            contentDescription = stringResource(R.string.setting_files_page_clean_content_description),
                        )
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = innerPadding.calculateTopPadding(),
                    start = innerPadding.calculateStartPadding(layoutDirection),
                    end = innerPadding.calculateEndPadding(layoutDirection),
                )
        ) {
            if (folders.size > 1) {
                FolderRow(
                    folders = folders,
                    selectedFolder = selectedFolder,
                    onFolderSelected = { selectedFolder = it },
                )
            }

            if (files.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.setting_files_page_no_files))
                }
            } else {
                LazyVerticalStaggeredGrid(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        top = 16.dp,
                        end = 16.dp,
                        bottom = innerPadding.calculateBottomPadding() + 16.dp,
                    ),
                    verticalItemSpacing = 8.dp,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    state = gridState,
                    columns = StaggeredGridCells.Fixed(2)
                ) {
                    items(files, key = { it.id }) { file ->
                        FileItem(
                            file = file,
                            fileOnDisk = filesManager.getFile(file),
                            onDelete = { pendingDelete = file }
                        )
                    }
                }
            }
        }
    }
}

private enum class CleanRange(val days: Int?) {
    DAYS_7(7),
    DAYS_14(14),
    DAYS_30(30),
    ALL(null),
}

private data class CleanEstimate(
    val files: Set<ManagedFileEntity>,
    val bytes: Long,
    val skipped: Int,
)

@Composable
private fun CleanFilesSheet(
    estimates: Map<CleanRange, CleanEstimate>?,
    selectedRange: CleanRange,
    onRangeSelected: (CleanRange) -> Unit,
    onClean: (CleanEstimate) -> Unit,
) {
    val selected = estimates?.getValue(selectedRange)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.setting_files_page_clean_title),
            style = MaterialTheme.typography.compactSheetTitle,
        )
        Text(
            text = stringResource(R.string.setting_files_page_clean_range_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )

        Column(Modifier.selectableGroup()) {
            CleanRange.entries.forEach { range ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .selectable(
                            selected = selectedRange == range,
                            role = Role.RadioButton,
                            onClick = { onRangeSelected(range) },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedRange == range,
                        onClick = null,
                    )
                    Text(
                        text = range.days?.let {
                            stringResource(R.string.setting_files_page_clean_older_than_days, it)
                        } ?: stringResource(R.string.setting_files_page_clean_all),
                        style = MaterialTheme.typography.formLabel,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    val estimate = estimates?.getValue(range)
                    Text(
                        text = if (estimate == null) "…" else stringResource(
                            R.string.setting_files_clean_estimate,
                            estimate.files.size,
                            estimate.bytes.fileSizeToString(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (selected != null && selected.skipped > 0) {
            Text(
                stringResource(R.string.setting_files_clean_skipped, selected.skipped),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = { selected?.let(onClean) },
            enabled = selected != null && selected.files.isNotEmpty(),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        ) {
            Text(
                when {
                    selected == null -> stringResource(R.string.calculating)
                    selected.files.isEmpty() -> stringResource(R.string.setting_files_clean_empty)
                    else -> stringResource(
                        R.string.setting_files_clean_delete,
                        selected.files.size,
                        selected.bytes.fileSizeToString(),
                    )
                }
            )
        }
    }
}

@Composable
private fun FolderRow(
    folders: List<String>,
    selectedFolder: String,
    onFolderSelected: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        folders.forEach { folder ->
            FilterChip(
                selected = selectedFolder == folder,
                onClick = { onFolderSelected(folder) },
                label = { Text(folderDisplayName(folder)) }
            )
        }
    }
}

@Composable
private fun folderDisplayName(folder: String): String = when (folder) {
    FileFolders.UPLOAD -> stringResource(R.string.setting_files_page_folder_upload)
    else -> folder
}

@Composable
private fun FileItem(
    file: ManagedFileEntity,
    fileOnDisk: File,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor)
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth()
            ) {
                if (file.mimeType.startsWith("image/")) {
                    AsyncImage(
                        model = fileOnDisk,
                        contentDescription = file.displayName,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(4f / 3f),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(4f / 3f),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = HugeIcons.Image02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.align(Alignment.TopEnd)
                ) {
                    Icon(
                        HugeIcons.Delete01,
                        contentDescription = stringResource(R.string.setting_files_page_delete_content_description)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp)
            ) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = file.mimeType,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = file.sizeBytes.fileSizeToString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
