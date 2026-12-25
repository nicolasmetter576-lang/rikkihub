package me.rerere.rikkihub.ui.pages.share.handler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.utils.base64Encode
import me.rerere.rikkihub.utils.chatScreen
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

@Composable
fun ShareHandlerPage(
    text: String,
    image: String?,
    vm: ShareHandlerVM = koinViewModel(parameters = { parametersOf(text) }),
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val uiState by vm.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val navController = LocalNavController.current
    val tablet = LocalTablet.current
    val normalizedImage = image?.takeIf { it.isNotBlank() }
    var imageLoadFailed by remember(normalizedImage) { mutableStateOf(false) }
    val visibleAssistants = remember(settings.init, settings.assistants, settings.assistantId) {
        visibleShareAssistants(settings)
    }
    val isEmptyState = !settings.init && visibleAssistants.isEmpty()
    val interactionEnabled = !uiState.busy && tablet?.leaving != true
    val hasPreview = vm.shareText.isNotBlank() || normalizedImage != null

    fun openAssistant(assistantId: Uuid, assistantName: String) {
        val open: suspend () -> Unit = {
            if (vm.selectAssistant(assistantId, assistantName)) {
                navController.replace(
                    chatScreen(
                        chatId = Uuid.random(),
                        initText = vm.shareText.base64Encode(),
                        initFiles = normalizedImage?.let { listOf(it.toUri()) }.orEmpty(),
                    )
                )
            }
        }
        if (tablet?.enabled == true) tablet.leave(changingChat = true, action = open)
        else scope.launch(start = CoroutineStart.UNDISPATCHED) { open() }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(
                        text = stringResource(R.string.share_handler_page_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            val contentMaxHeight = maxHeight
            val failure = uiState.failure
            val showErrorBanner = failure != null && !isEmptyState
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxSize(),
            ) {
                if (failure != null && !isEmptyState) {
                    ShareSwitchErrorBanner(
                        failure = failure,
                        retryEnabled = interactionEnabled,
                        onRetry = {
                            val latestName = settings.getAssistantById(failure.assistantId)?.let { assistant ->
                                assistant.name.ifBlank { context.getString(assistantNameFallback(assistant.id)) }
                            } ?: failure.assistantName
                            openAssistant(failure.assistantId, latestName)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = AppSpacing.sm, end = AppSpacing.sm, top = AppSpacing.sm),
                    )
                }

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = AppSpacing.sm,
                        end = AppSpacing.sm,
                        top = if (showErrorBanner) AppSpacing.xs else AppSpacing.sm,
                        bottom = AppSpacing.sm,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                ) {
                    if (hasPreview) {
                        item(key = "preview") {
                            SharePreviewCard(
                                text = vm.shareText,
                                image = normalizedImage,
                                imageLoadFailed = imageLoadFailed,
                                onImageLoadFailed = { imageLoadFailed = true },
                                contentMaxHeight = contentMaxHeight,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    when {
                        settings.init -> {
                            item(key = "loading") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = AppSpacing.lg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        strokeWidth = 2.5.dp,
                                    )
                                }
                            }
                        }

                        isEmptyState -> {
                            item(key = "empty") {
                                ShareEmptyAssistantsCard(
                                    deletedAssistantName = failure
                                        ?.takeIf { it.kind == ShareSwitchErrorKind.ASSISTANT_DELETED }
                                        ?.assistantName,
                                    actionEnabled = interactionEnabled,
                                    onOpenSettings = {
                                        vm.clearFailure()
                                        navController.navigate(Screen.Assistant)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        else -> {
                            items(visibleAssistants, key = { it.id }) { assistant ->
                                val displayName = assistant.name.ifBlank {
                                    stringResource(assistantNameFallback(assistant.id))
                                }
                                val isCurrent = assistant.id == settings.assistantId
                                val isSwitching = uiState.switchingAssistantId == assistant.id
                                val switchingDescription = stringResource(R.string.share_handler_switching)
                                Card(
                                    onClick = { openAssistant(assistant.id, displayName) },
                                    enabled = interactionEnabled,
                                    colors = CustomColors.cardColors,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(
                                            if (isSwitching) {
                                                Modifier.semantics { stateDescription = switchingDescription }
                                            } else {
                                                Modifier
                                            }
                                        ),
                                ) {
                                    CompactListItem(
                                        headlineContent = {
                                            Text(
                                                text = displayName,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        trailingContent = when {
                                            isSwitching -> {
                                                {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier
                                                            .size(16.dp)
                                                            .clearAndSetSemantics {},
                                                        strokeWidth = 2.dp,
                                                    )
                                                }
                                            }

                                            isCurrent -> {
                                                {
                                                    Text(
                                                        text = stringResource(R.string.assistant_page_current_assistant),
                                                        color = MaterialTheme.colorScheme.primary,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        maxLines = 1,
                                                    )
                                                }
                                            }

                                            else -> null
                                        },
                                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareSwitchErrorBanner(
    failure: ShareSwitchFailure,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = MaterialTheme.colorScheme.onErrorContainer
    Surface(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = contentColor,
        border = amoledOutlineBorder(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = AppSpacing.sm,
                    end = if (failure.kind.retryable) AppSpacing.xxs else AppSpacing.sm,
                    top = AppSpacing.xs,
                    bottom = AppSpacing.xs,
                ),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val reasonRes: Int? = when (failure.kind) {
                    ShareSwitchErrorKind.ASSISTANT_DELETED -> null
                    ShareSwitchErrorKind.STORAGE -> R.string.share_handler_error_storage
                    ShareSwitchErrorKind.BUSY -> R.string.share_handler_error_busy
                    ShareSwitchErrorKind.CONFLICT -> R.string.share_handler_error_conflict
                    ShareSwitchErrorKind.REJECTED -> R.string.share_handler_error_rejected
                    ShareSwitchErrorKind.UNAVAILABLE -> R.string.share_handler_error_unavailable
                }
                if (reasonRes == null) {
                    Text(
                        text = stringResource(R.string.share_handler_error_deleted, failure.assistantName),
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.share_handler_switch_failed, failure.assistantName),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        color = contentColor,
                    )
                    Text(
                        text = stringResource(reasonRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.9f),
                    )
                }
            }
            if (failure.kind.retryable) {
                TextButton(
                    onClick = onRetry,
                    enabled = retryEnabled,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = contentColor,
                    ),
                ) {
                    Text(stringResource(R.string.share_handler_retry))
                }
            }
        }
    }
}

@Composable
private fun SharePreviewCard(
    text: String,
    image: String?,
    imageLoadFailed: Boolean,
    onImageLoadFailed: () -> Unit,
    contentMaxHeight: Dp,
    modifier: Modifier = Modifier,
) {
    val compactHeight = contentMaxHeight < 520.dp
    val hasText = text.isNotBlank()
    val hasImage = image != null
    Card(modifier = modifier) {
        if (compactHeight && hasText && hasImage && !imageLoadFailed) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AppSpacing.sm),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    model = image,
                    contentDescription = stringResource(R.string.share_handler_image_preview_cd),
                    contentScale = ContentScale.Fit,
                    onError = { onImageLoadFailed() },
                    modifier = Modifier
                        .size(76.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
                Text(
                    text = text,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                if (hasText) {
                    Text(
                        text = text,
                        maxLines = if (compactHeight) 3 else 5,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (image != null) {
                    if (imageLoadFailed) {
                        Text(
                            text = stringResource(R.string.share_handler_image_preview_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        val imageMaxHeight = if (compactHeight) {
                            (contentMaxHeight * 0.28f).coerceIn(72.dp, 112.dp)
                        } else {
                            minOf(220.dp, contentMaxHeight * 0.32f)
                        }
                        AsyncImage(
                            model = image,
                            contentDescription = stringResource(R.string.share_handler_image_preview_cd),
                            contentScale = ContentScale.Fit,
                            onError = { onImageLoadFailed() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = imageMaxHeight)
                                .clip(RoundedCornerShape(8.dp)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareEmptyAssistantsCard(
    deletedAssistantName: String?,
    actionEnabled: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.then(
            if (deletedAssistantName != null) {
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            } else {
                Modifier
            }
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            horizontalAlignment = Alignment.Start,
        ) {
            Text(
                text = if (deletedAssistantName != null) {
                    stringResource(R.string.share_handler_empty_after_deleted, deletedAssistantName)
                } else {
                    stringResource(R.string.share_handler_empty_assistants)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onOpenSettings,
                enabled = actionEnabled,
            ) {
                Text(stringResource(R.string.assistant_page_title))
            }
        }
    }
}
