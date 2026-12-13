package me.rerere.rikkihub.ui.pages.chat.cli

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.hugeicons.stroke.Settings01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.AcpCommand
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionContext
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkihub.ui.components.ai.completion.ChatCompletionProvider
import me.rerere.rikkihub.ui.components.ui.AlertDialog

@Composable
internal fun rememberCliSlashProvider(agentId: String?, runtime: AcpRuntimeInfo?): CliSlashCompletionProvider? {
    if (agentId == null) return null
    val local = mapOf(
        CliInput.Local.MODEL to stringResource(R.string.cli_model),
        CliInput.Local.MODE to stringResource(R.string.cli_mode),
        CliInput.Local.EFFORT to stringResource(R.string.cli_effort),
        CliInput.Local.STATUS to stringResource(R.string.cli_title),
        CliInput.Local.RESTART to stringResource(R.string.cli_restart),
        CliInput.Local.LOGIN to stringResource(R.string.cli_login),
    )
    val source = stringResource(R.string.cli_source_app)
    val awaiting = stringResource(R.string.cli_commands_waiting)
    val summary = stringResource(R.string.cli_summary_app)
    val native = stringResource(R.string.cli_summary_native)
    val commands = runtime?.takeIf { it.commandsReady }?.commands
    return remember(agentId, commands, local, source, awaiting, summary, native) {
        CliSlashCompletionProvider(agentId, commands, local, source, awaiting, summary, native)
    }
}

internal class CliSlashCompletionProvider(
    private val agentId: String,
    private val commands: List<AcpCommand>?,
    private val localLabels: Map<CliInput.Local, String>,
    private val app: String,
    private val waiting: String,
    private val summary: String,
    private val native: String,
) : ChatCompletionProvider {
    override val id: String = "cli_commands"

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection || !context.text.startsWith("/") || context.cursor == 0) return null
        val token = context.text.substring(0, context.cursor)
        if (token.any { it.isWhitespace() }) return null
        val query = token.drop(1).lowercase()
        val agy = agentId == CliAgent.AGY
        val items = buildList {
            localLabels.forEach { (local, label) ->
                val name = local.command.drop(1)
                val alias = local == CliInput.Local.EFFORT && query.isNotEmpty() && "thinking".startsWith(query)
                if (alias || name.startsWith(query)) {
                    val command = if (alias) "/thinking" else local.command
                    add(ChatCompletionItem(command, command, "$app · $label", HugeIcons.Settings01, 100))
                }
            }
            if (agy && "compact".startsWith(query)) {
                val nativeAvailable = commands?.any { it.name == "compact" } == true
                val detail = when {
                    nativeAvailable -> native
                    commands == null -> "$waiting · $summary"
                    else -> summary
                }
                add(ChatCompletionItem("/compact", "/compact", detail, HugeIcons.CommandLine, 90))
            }
            val available = commands ?: if (agy) CliInput.agyTextCommands.map { AcpCommand(it, waiting) } else emptyList()
            available.forEach { command ->
                val name = command.name
                if (agy && name == "compact" || CliInput.parse("/$name") is CliInput.LocalCommand) return@forEach
                if (!name.contains(query, ignoreCase = true)) return@forEach
                val detail = listOfNotNull(
                    if (agy) "agy" else "CLI", command.inputHint, command.description,
                ).map { it.substringBefore('\n').trim() }.filter { it.isNotEmpty() }.joinToString(" · ").take(140)
                add(ChatCompletionItem(
                    label = "/$name",
                    insertText = "/$name ",
                    detail = detail,
                    icon = HugeIcons.CommandLine,
                    sortScore = if (name.startsWith(query, ignoreCase = true)) 50 else 10,
                ))
            }
        }
        if (items.isEmpty()) return null
        return ChatCompletionList(id, TextRange(0, context.cursor), items, displayLimit = items.size)
    }
}

@Composable
internal fun CliCommandHint(
    input: TextFieldState,
    runtime: AcpRuntimeInfo?,
    isAgy: Boolean,
    onOpenOption: (CliInput.Local) -> Unit,
) {
    val text = input.text
    if (text.firstOrNull { !it.isWhitespace() } != '/') return
    val prompt = text.toString()
    val name = CliInput.slashName(prompt)
    val ready = runtime?.commandsReady == true
    val available = ready && runtime.commands.any { it.name == name }
    val option = (CliInput.parse("/$name") as? CliInput.LocalCommand)?.local
        ?.takeIf { CliInput.arguments(prompt).isNotEmpty() && it in setOf(CliInput.Local.MODEL, CliInput.Local.MODE, CliInput.Local.EFFORT) }
    val hint = when {
        name == null && !ready && prompt.trim() == "/" -> R.string.cli_commands_waiting
        name == null -> return
        isAgy && name == "compact" -> if (available) R.string.cli_summary_native else R.string.cli_summary_app
        CliInput.parse(prompt) is CliInput.LocalCommand -> return
        option != null && !available -> R.string.cli_command_text
        isAgy && !ready && name in CliInput.agyTextCommands -> R.string.cli_commands_waiting
        isAgy && !available && name in setOf("help", "clear", "goal", "schedule", "browser", "swarm", "grill-me", "plan", "learn") ->
            if (ready) R.string.cli_command_text else R.string.cli_commands_waiting
        isAgy && available && name !in CliInput.agyTextCommands -> R.string.cli_command_context
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(hint), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        if (option != null) {
            TextButton(onClick = { onOpenOption(option) }) {
                Text(stringResource(R.string.cli_open_option))
            }
        }
    }
}

private class CompactOffer(val message: String, val continueTask: Boolean) {
    val decision = CompletableDeferred<Boolean?>()
}

/** true selects the summary, false keeps the ordinary send path, null leaves the draft intact. */
@Composable
internal fun rememberCompactDecision(): suspend (String, Boolean) -> Boolean? {
    var pending by remember { mutableStateOf<CompactOffer?>(null) }
    pending?.let { offer ->
        DisposableEffect(offer) {
            onDispose { offer.decision.complete(null) }
        }
        AlertDialog(
            onDismissRequest = { offer.decision.complete(null) },
            title = { Text(stringResource(R.string.chat_page_compress_context_title)) },
            text = { Text(offer.message) },
            confirmButton = {
                TextButton(onClick = { offer.decision.complete(true) }) {
                    Text(stringResource(if (offer.continueTask) R.string.cli_summary_continue else R.string.confirm))
                }
            },
            dismissButton = {
                Row {
                    if (offer.continueTask) {
                        TextButton(onClick = { offer.decision.complete(false) }) {
                            Text(stringResource(R.string.cli_send_text))
                        }
                    }
                    TextButton(onClick = { offer.decision.complete(null) }) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
    return { message, followUp ->
        if (pending != null) null else {
            val offer = CompactOffer(message, followUp)
            pending = offer
            try {
                offer.decision.await()
            } finally {
                if (pending === offer) pending = null
            }
        }
    }
}
