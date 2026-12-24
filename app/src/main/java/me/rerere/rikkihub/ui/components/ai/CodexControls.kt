package me.rerere.rikkihub.ui.components.ai

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.CODEX_IMAGE_MODEL_REASON
import me.rerere.rikkihub.data.codex.CODEX_IMAGE_PLAN_REASON
import me.rerere.rikkihub.data.codex.CodexAccount
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.CodexSessions
import me.rerere.rikkihub.data.codex.displayIdentity
import me.rerere.rikkihub.data.codex.isAvailable
import me.rerere.rikkihub.data.codex.isKnownFreePlan
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal enum class CodexImageGenMode {
    DEFAULT,
    ALLOW,
    OFF,
}

internal enum class CodexLiteHint {
    AUTO,
    SOFT,
    FOLLOW,
}

internal enum class CodexAccountImageHint {
    FREE,
    NO_VISION,
    INELIGIBLE,
}

internal data class CodexImageHints(
    val liteHint: CodexLiteHint?,
    val accountHint: CodexAccountImageHint?,
)

internal enum class CodexTrialKind {
    IMAGE_GENERATION_PLAN,
    IMAGE_GENERATION_MODEL,
    LEGACY,
}

internal data class ParsedCodexTrial(
    val accountKey: String,
    val modelUuid: String,
    val reason: String,
    val kind: CodexTrialKind,
)

private val KNOWN_LITE_56_REGEX = Regex("^gpt-5\\.6-(?:sol|terra|luna)(?:$|-)")
private val CONFLICT_SPLIT_REGEX = Regex("[,/]+")

internal fun isKnownLiteModelSlug(slug: String): Boolean {
    val normalized = slug.trim().lowercase()
    if (normalized.isEmpty()) return false
    if (normalized.startsWith("gpt-6")) return true
    return KNOWN_LITE_56_REGEX.containsMatchIn(normalized)
}

internal fun resolveCodexImageGenMode(dialog: CodexDialog, modelId: String): CodexImageGenMode =
    when (dialog.imageGeneration[modelId]) {
        true -> CodexImageGenMode.ALLOW
        false -> CodexImageGenMode.OFF
        null -> CodexImageGenMode.DEFAULT
    }

internal fun evaluateCodexImageHints(
    model: Model,
    dialog: CodexDialog,
    reasoningLevel: ReasoningLevel,
    accounts: List<CodexAccount>,
    usable: List<CodexAccount>,
): CodexImageHints {
    val mode = resolveCodexImageGenMode(dialog, model.id.toString())
    val enabled = when (mode) {
        CodexImageGenMode.ALLOW -> true
        CodexImageGenMode.OFF -> false
        CodexImageGenMode.DEFAULT -> BuiltInTools.ImageGeneration in model.tools
    }
    if (!enabled) return CodexImageHints(null, null)

    val targetAccounts = if (dialog.account != null) {
        accounts.filter { it.key == dialog.account }
    } else {
        usable
    }
    val matchedCaps = targetAccounts.mapNotNull { account ->
        account.models.find { it.slug == model.modelId }
    }
    val hasKnownLite = matchedCaps.any { it.useResponsesLite == true }
    val allCandidatesConfirmedLite = targetAccounts.isNotEmpty() &&
        matchedCaps.size == targetAccounts.size &&
        matchedCaps.all { it.useResponsesLite == true }
    val hasKnownNonLiteOnly = matchedCaps.isNotEmpty() && matchedCaps.all { it.useResponsesLite == false }
    val isSoftLiteGuess = !hasKnownLite && !hasKnownNonLiteOnly && isKnownLiteModelSlug(model.modelId)
    val isPotentialLite = hasKnownLite || isSoftLiteGuess
    val liteHint = when {
        !isPotentialLite -> null
        mode == CodexImageGenMode.ALLOW -> if (allCandidatesConfirmedLite) CodexLiteHint.AUTO else CodexLiteHint.SOFT
        reasoningLevel != ReasoningLevel.AUTO -> CodexLiteHint.FOLLOW
        else -> null
    }

    val accountHint = if (dialog.account != null) {
        val pinned = targetAccounts.firstOrNull()
        when {
            pinned == null -> null
            pinned.isKnownFreePlan() -> CodexAccountImageHint.FREE
            pinned.models.find { it.slug == model.modelId }?.image == false -> CodexAccountImageHint.NO_VISION
            else -> null
        }
    } else if (usable.isNotEmpty()) {
        val eligible = usable.filter { account ->
            !account.isKnownFreePlan() &&
                account.models.find { it.slug == model.modelId }?.image != false
        }
        if (eligible.isEmpty()) {
            when {
                usable.all { it.isKnownFreePlan() } -> CodexAccountImageHint.FREE
                usable.all { it.models.find { cap -> cap.slug == model.modelId }?.image == false } ->
                    CodexAccountImageHint.NO_VISION
                else -> CodexAccountImageHint.INELIGIBLE
            }
        } else null
    } else null

    return CodexImageHints(liteHint, accountHint)
}

internal fun parseCodexConflictCodes(conflict: String?): List<String> {
    if (conflict.isNullOrBlank()) return emptyList()
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<String>()
    for (raw in conflict.split(CONFLICT_SPLIT_REGEX)) {
        val code = raw.trim()
        if (code.isEmpty()) continue
        if (seen.add(code.lowercase())) {
            result += code
        }
    }
    return result
}

@StringRes
internal fun codexConflictReasonRes(code: String): Int? = when (code.trim().lowercase()) {
    CODEX_IMAGE_PLAN_REASON -> R.string.codex_conflict_image_plan
    CODEX_IMAGE_MODEL_REASON -> R.string.codex_conflict_image_model
    "image" -> R.string.codex_conflict_image
    "model" -> R.string.codex_conflict_model
    "fast" -> R.string.codex_conflict_fast
    "search" -> R.string.codex_conflict_search
    "audio" -> R.string.codex_conflict_audio
    "original" -> R.string.codex_conflict_original
    "account" -> R.string.codex_conflict_account
    "relink" -> R.string.codex_conflict_relink
    "interrupted" -> R.string.codex_retry_warning
    else -> null
}

internal fun hasImageGenConflict(conflict: String?): Boolean =
    parseCodexConflictCodes(conflict).any { code ->
        code.equals(CODEX_IMAGE_PLAN_REASON, ignoreCase = true) ||
            code.equals(CODEX_IMAGE_MODEL_REASON, ignoreCase = true)
    }

internal fun shouldShowPausedCodexAccountSwitcher(
    dialog: CodexDialog,
    accounts: List<CodexAccount>,
    isTrial: Boolean,
): Boolean {
    val turn = dialog.turn?.takeIf { it.paused } ?: return false
    val available = accounts.filter { it.isAvailable() }
    return !isTrial || available.any { it.key != turn.key }
}

internal fun parseCodexTrial(trial: String?): ParsedCodexTrial? {
    if (trial.isNullOrBlank()) return null
    val firstSlash = trial.indexOf('/')
    if (firstSlash <= 0) {
        return ParsedCodexTrial("", "", trial.trim(), CodexTrialKind.LEGACY)
    }
    val secondSlash = trial.indexOf('/', firstSlash + 1)
    val accountKey = trial.substring(0, firstSlash)
    val modelUuid = if (secondSlash >= 0) trial.substring(firstSlash + 1, secondSlash) else ""
    val reason = if (secondSlash >= 0) trial.substring(secondSlash + 1).trim() else ""
    val tokens = parseCodexConflictCodes(reason).map { it.lowercase() }
    val kind = when {
        CODEX_IMAGE_PLAN_REASON in tokens -> CodexTrialKind.IMAGE_GENERATION_PLAN
        CODEX_IMAGE_MODEL_REASON in tokens -> CodexTrialKind.IMAGE_GENERATION_MODEL
        else -> CodexTrialKind.LEGACY
    }
    return ParsedCodexTrial(accountKey, modelUuid, reason, kind)
}

@Composable
internal fun CodexAvailability(model: String) {
    val accounts by koinInject<CodexAccountRepository>().accounts.collectAsStateWithLifecycle()
    val enabled = accounts.filter { it.enabled }
    val supported = enabled.count { account ->
        account.isAvailable() && model !in account.deniedModels && account.models.any { it.slug == model }
    }
    Text(stringResource(R.string.codex_available, supported, enabled.size),
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CodexConnectionSettings(repository: CodexAccountRepository) {
    val options by repository.preferences.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Text("${stringResource(R.string.codex_connection)} · Codex ${CodexProvider.CLIENT_VERSION} · ${CodexProvider.CHECKED_ON}",
        style = MaterialTheme.typography.labelMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("auto" to R.string.codex_mode_auto, "http" to R.string.codex_mode_http,
            "websocket" to R.string.codex_mode_ws).forEach { (name, label) ->
            FilterChip(selected = options.transport == name,
                onClick = { scope.launch { repository.configure { it.copy(transport = name) } } },
                label = { Text(stringResource(label)) })
        }
    }
}

@Composable
internal fun CodexModelControls(id: Uuid, model: Model, setting: ProviderSetting.Codex, dialog: CodexDialog) {
    val repository = koinInject<CodexAccountRepository>()
    val sessions = koinInject<CodexSessions>()
    val provider = koinInject<ProviderManager>()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val state by repository.preferences.collectAsStateWithLifecycle()
    val accounts = state.accounts.filter { it.enabled }
    val usable = accounts.filter { it.isAvailable() && model.modelId !in it.deniedModels &&
        it.models.any { cap -> cap.slug == model.modelId } }
    val selected = usable.filter { dialog.account == null || it.key == dialog.account }
    val capabilities = selected.mapNotNull { account -> account.models.find { it.slug == model.modelId } }
    val windows = capabilities.mapNotNull { it.context }
    val maximums = capabilities.mapNotNull { it.maxContext }
    val fast = model.id.toString() in dialog.fast
    val supportsFast = selected.any { account -> account.models.any { it.slug == model.modelId && it.fast } }
    val modelHasImageGen = BuiltInTools.ImageGeneration in model.tools
    val imageMode = resolveCodexImageGenMode(dialog, model.id.toString())
    val reasoningLevel = settings.getCurrentAssistant().reasoningLevel
    val imageHints = evaluateCodexImageHints(model, dialog, reasoningLevel, accounts, usable)
    var confirmFast by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf(false) }
    val missing = dialog.account != null && state.accounts.none { it.key == dialog.account }
    fun change(action: String, key: String? = null) {
        scope.launch { sessions.change(id.toString(), action, key, model.id.toString(), repository) }
    }

    LaunchedEffect(setting.id) {
        (provider.getProvider("codex") as CodexProvider).refreshCatalog(setting)
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        fun range(values: List<Int>) = listOfNotNull(values.minOrNull(), values.maxOrNull()).distinct().joinToString("–")
        Text(listOfNotNull(stringResource(R.string.codex_available, usable.size, accounts.size),
            windows.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.codex_default_window, range(it)) },
            maximums.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.codex_max_window, range(it)) })
            .filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
        if (missing) {
            Text(stringResource(R.string.codex_relink), color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(batch, { batch = it })
                Text(stringResource(R.string.codex_rebind), style = MaterialTheme.typography.bodySmall)
            }
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(dialog.account == null, { change(if (batch && missing) "rebind" else "account") },
                    label = { Text(stringResource(R.string.codex_auto)) })
                FilterChip(fast, { if (!fast && !state.fastInformed) confirmFast = true else change("fast") },
                    enabled = supportsFast || fast, label = { Text("Fast") })
                accounts.forEach { account ->
                    val suffixes = buildList {
                        if (account.isKnownFreePlan()) add(stringResource(R.string.codex_free_plan))
                        if (account.catalogFailed || account !in usable) add(stringResource(R.string.codex_pending))
                    }
                    FilterChip(dialog.account == account.key, {
                        change(if (batch && missing) "rebind" else "account", account.key)
                    }, label = {
                        val labelText = if (suffixes.isEmpty()) account.displayIdentity()
                        else "${account.displayIdentity()} · ${suffixes.joinToString(" · ")}"
                        Text(labelText, maxLines = 1)
                    })
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.codex_image_gen_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CliChoiceChip(
                    label = stringResource(
                        if (modelHasImageGen) R.string.codex_image_gen_follow_on
                        else R.string.codex_image_gen_follow_off
                    ),
                    selected = imageMode == CodexImageGenMode.DEFAULT,
                    onClick = { change("image_default") },
                )
                CliChoiceChip(
                    label = stringResource(R.string.codex_image_gen_allow),
                    selected = imageMode == CodexImageGenMode.ALLOW,
                    onClick = { change("image_allow") },
                )
                CliChoiceChip(
                    label = stringResource(R.string.codex_image_gen_off),
                    selected = imageMode == CodexImageGenMode.OFF,
                    onClick = { change("image_off") },
                )
            }
        }
        imageHints.liteHint?.let { hint ->
            Text(
                text = stringResource(
                    when (hint) {
                        CodexLiteHint.AUTO -> R.string.codex_image_lite_auto
                        CodexLiteHint.SOFT -> R.string.codex_image_lite_soft
                        CodexLiteHint.FOLLOW -> R.string.codex_image_lite_follow
                    }
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        imageHints.accountHint?.let { hint ->
            Text(
                text = stringResource(
                    when (hint) {
                        CodexAccountImageHint.FREE -> R.string.codex_conflict_image_plan
                        CodexAccountImageHint.NO_VISION -> R.string.codex_conflict_image_model
                        CodexAccountImageHint.INELIGIBLE -> R.string.codex_image_ineligible
                    }
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    if (confirmFast) AlertDialog(
        onDismissRequest = { confirmFast = false },
        text = { Text(stringResource(R.string.codex_fast_hint)) },
        confirmButton = { TextButton(onClick = { confirmFast = false; change("fast") }) { Text(stringResource(R.string.confirm)) } },
        dismissButton = { TextButton(onClick = { confirmFast = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun CodexNotices(id: Uuid, dialog: CodexDialog, openModels: () -> Unit) {
    val repository = koinInject<CodexAccountRepository>()
    val sessions = koinInject<CodexSessions>()
    val providerManager = koinInject<ProviderManager>()
    val chat = koinInject<ChatService>()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val state by repository.preferences.collectAsStateWithLifecycle()
    val accounts = state.accounts.filter { it.enabled }
    val issue = dialog.conflict
    var expanded by remember(id, issue, dialog.trial) { mutableStateOf(issue != null) }
    var key by remember(id, issue, dialog.trial, dialog.turn?.key) { mutableStateOf<String?>(null) }
    var once by remember(id, issue, dialog.trial, dialog.turn?.key) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (accounts.size > 1 && !state.informed && dialog.account == null) {
        AlertDialog(onDismissRequest = {}, text = { Text(stringResource(R.string.codex_share_history)) },
            confirmButton = {
                TextButton(onClick = { scope.launch { repository.configure { it.copy(informed = true) } } }) {
                    Text(stringResource(R.string.confirm))
                }
            })
        return
    }
    if (issue == null) return
    val trial = issue == "trial"
    val parsedTrial = if (trial) parseCodexTrial(dialog.trial) else null
    val isImageTrial = parsedTrial?.kind == CodexTrialKind.IMAGE_GENERATION_PLAN ||
        parsedTrial?.kind == CodexTrialKind.IMAGE_GENERATION_MODEL
    val conflictCodes = if (trial) emptyList() else parseCodexConflictCodes(issue)
    val imageConflict = isImageTrial || hasImageGenConflict(issue)
    val fastConflict = conflictCodes.any { it.equals("fast", ignoreCase = true) }
    val showPausedSwitcher = shouldShowPausedCodexAccountSwitcher(dialog, accounts, trial)
    fun resume(normal: Boolean, disableImageGen: Boolean = false) {
        busy = true
        failed = false
        scope.launch {
            try {
                if (trial && !disableImageGen && key == null) {
                    sessions.change(id.toString(), "trial", null, null, repository)
                }
                chat.resumeCodex(id, key, once, normal, disableImageGen = disableImageGen)
                expanded = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally { busy = false }
        }
    }
    fun refreshAccounts() {
        busy = true
        failed = false
        scope.launch {
            try {
                val failures = repository.refreshAll()
                val codexSetting = settings.providers.filterIsInstance<ProviderSetting.Codex>()
                    .firstOrNull { it.enabled }
                val catalogError = codexSetting?.let { setting ->
                    runCatching {
                        (providerManager.getProvider("codex") as? CodexProvider)
                            ?.refreshCatalog(setting, forced = true)
                    }.exceptionOrNull()
                }
                if (catalogError is CancellationException) throw catalogError
                val refreshSucceeded = accounts.isNotEmpty() && failures < accounts.size
                val catalogSucceeded = codexSetting != null && catalogError == null
                if (!refreshSucceeded && !catalogSucceeded) {
                    failed = true
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    TextButton(onClick = { expanded = true }) {
        Text(stringResource(if (trial) R.string.codex_pending else R.string.codex_conflict))
    }
    if (expanded) AlertDialog(
        onDismissRequest = { expanded = false },
        title = { Text(stringResource(if (trial) R.string.codex_pending else R.string.codex_conflict)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (trial) {
                    if (isImageTrial) {
                        Text(
                            stringResource(
                                if (parsedTrial.kind == CodexTrialKind.IMAGE_GENERATION_PLAN) {
                                    R.string.codex_conflict_image_plan
                                } else {
                                    R.string.codex_conflict_image_model
                                }
                            )
                        )
                        Text(
                            stringResource(R.string.codex_image_trial_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(stringResource(R.string.codex_trial))
                    }
                    accounts.find { account ->
                        (parsedTrial?.accountKey?.isNotEmpty() == true && account.key == parsedTrial.accountKey) ||
                            dialog.trial?.startsWith(account.key + "/") == true
                    }?.let { Text(it.displayIdentity(), style = MaterialTheme.typography.labelMedium) }
                } else {
                    val localizedReasons = conflictCodes.map { code ->
                        val res = codexConflictReasonRes(code)
                        if (res != null) stringResource(res) else stringResource(R.string.codex_conflict_unknown, code)
                    }
                    Text(localizedReasons.joinToString("\n"))
                    if (dialog.turn?.paused == true) {
                        Text(stringResource(R.string.codex_history), style = MaterialTheme.typography.bodySmall)
                        val running by sessions.running.collectAsStateWithLifecycle()
                        running.keys.filter { it.owner == id.toString() }.forEach { task ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val label = accounts.find { it.key == task.account }?.displayIdentity().orEmpty()
                                Text("${task.model} · $label", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { sessions.stop(task.owner, task.id) }) {
                                    Text(stringResource(R.string.stop))
                                }
                            }
                        }
                    }
                }
                if (showPausedSwitcher && dialog.turn != null) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            accounts.filter { it.isAvailable() }.forEach { account ->
                                val accountLabel = if (account.isKnownFreePlan()) {
                                    "${account.displayIdentity()} · ${stringResource(R.string.codex_free_plan)}"
                                } else {
                                    account.displayIdentity()
                                }
                                FilterChip(
                                    account.key == (key ?: dialog.turn.key),
                                    { key = if (account.key == dialog.turn.key) null else account.key },
                                    label = { Text(accountLabel) },
                                )
                            }
                        }
                    }
                    if (key != null) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(once, { once = it })
                        Text(stringResource(R.string.codex_once))
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (dialog.turn?.paused != true && (isImageTrial || !trial)) {
                        TextButton(enabled = !busy, onClick = { expanded = false; openModels() }) {
                            Text(
                                stringResource(
                                    if (imageConflict) R.string.codex_action_switch_account
                                    else R.string.codex_pinned
                                )
                            )
                        }
                    }
                    TextButton(enabled = !busy, onClick = { refreshAccounts() }) {
                        Text(stringResource(R.string.codex_refresh_accounts))
                    }
                    if (imageConflict) {
                        TextButton(enabled = !busy, onClick = { resume(normal = false, disableImageGen = true) }) {
                            Text(stringResource(R.string.codex_action_disable_image_gen))
                        }
                    }
                    if (fastConflict) {
                        TextButton(enabled = !busy, onClick = { resume(normal = true) }) {
                            Text(stringResource(R.string.codex_ordinary))
                        }
                    }
                }
                if (failed) Text(stringResource(R.string.codex_refresh_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { resume(normal = false) }) {
                Text(
                    stringResource(
                        when {
                            isImageTrial && key == null -> R.string.codex_image_trial_action
                            trial && key == null -> R.string.confirm
                            else -> R.string.codex_resume
                        }
                    )
                )
            }
        },
        dismissButton = { TextButton(onClick = { expanded = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
