package me.rerere.rikkihub.ui.pages.share.handler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.creator.visibleAssistants
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.utils.base64Encode
import me.rerere.rikkihub.utils.chatScreen
import kotlin.uuid.Uuid
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.components.ui.CompactListItem

@Composable
fun ShareHandlerPage(text: String, image: String?) {
    val vm: ShareHandlerVM = koinViewModel(parameters = { parametersOf(text) })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val tablet = LocalTablet.current
    val assistants = settings.visibleAssistants()
    var opening by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.share_handler_page_title))
                },
            )
        }
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 680.dp),
            contentPadding = it + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Card {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = vm.shareText,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )

                        image?.let {
                            AsyncImage(
                                model = it,
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)
                            )
                        }
                    }
                }
            }

            items(assistants.filter { it.enabled || it.id == settings.assistantId }) { assistant ->
                Surface(
                    enabled = !opening,
                    onClick = {
                        val open: suspend () -> Unit = dispatch@{
                            if (opening) return@dispatch
                            opening = true
                            try {
                                vm.updateAssistant(assistant.id)
                                navController.replace(
                                    chatScreen(
                                        chatId = Uuid.random(),
                                        initText = vm.shareText.base64Encode(),
                                        initFiles = image?.let { listOf(it.toUri()) }.orEmpty(),
                                    )
                                )
                            } finally {
                                opening = false
                            }
                        }
                        if (tablet?.enabled == true) tablet.leave(changingChat = true, action = open)
                        else scope.launch { open() }
                    },
                    tonalElevation = 4.dp,
                    shape = MaterialTheme.shapes.medium
                ) {
                    CompactListItem(
                        headlineContent = {
                            Text(
                                text = assistant.name.ifEmpty {
                                    stringResource(R.string.assistant_page_default_assistant)
                                },
                                maxLines = 1
                            )
                        },
                    )
                }
            }
        }
    }
}
