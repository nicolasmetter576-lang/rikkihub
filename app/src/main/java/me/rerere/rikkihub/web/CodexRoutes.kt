package me.rerere.rikkihub.web

import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.codex.CodexOAuthManager
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexCapability
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.codex.isAvailable
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.web.routes.toUuid
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.codex.CodexOAuthStatus
import me.rerere.rikkihub.data.codex.CodexUsageSnapshot
import me.rerere.rikkihub.data.codex.displayIdentity
import me.rerere.rikkihub.data.codex.freePlan

@Serializable
private data class AccountView(
    val key: String,
    val label: String,
    val enabled: Boolean,
    val status: String,
    val usage: CodexUsageSnapshot?,
    val available: Boolean,
    val models: List<CodexCapability>,
    val catalogAt: Long,
    val stale: Boolean,
    val freePlan: Boolean? = null,
)

@Serializable
private data class AccountList(
    val allowed: Boolean,
    val accounts: List<AccountView> = emptyList(),
    val login: CodexOAuthStatus? = null,
    val transport: String = "auto",
    val version: String = CodexProvider.CLIENT_VERSION,
    val checked: String = CodexProvider.CHECKED_ON,
    val informed: Boolean = false,
    val fastInformed: Boolean = false,
)

@Serializable
private data class AccountAction(
    val action: String,
    val key: String? = null,
    val attempt: String = "",
    val model: String? = null,
    val once: Boolean = false,
    val normal: Boolean = false,
    val disableImageGen: Boolean = false,
)

@Serializable
private data class ResponseDetails(
    val request: me.rerere.ai.ui.CodexReceipt,
    val usage: me.rerere.ai.core.TokenUsage?,
    val complete: Boolean?,
    val contextLength: Int?,
    val attribution: String? = null,
)

@Serializable
private data class DialogView(
    val allowed: Boolean,
    val dialog: CodexDialog,
    val running: List<me.rerere.rikkihub.data.codex.CodexSessions.Running> = emptyList(),
)

internal fun Route.codexRoutes(
    manager: CodexOAuthManager,
    chat: ChatService,
    conversations: ConversationRepository,
    providers: ProviderManager,
    settingsStore: SettingsStore? = null,
) {
    val codexProvider = providers.getProvider("codex") as CodexProvider
    val sessions = checkNotNull(codexProvider.sessions)
    val repository = manager.repository
    route("/codex") {
        get("/dialog/{id}") {
            val id = call.parameters["id"]!!.toUuid("id")
            val dialog = sessions.get(id.toString())
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(DialogView(true, dialog, sessions.running.value.keys.filter { it.owner == id.toString() }))
        }
        post("/dialog/{id}") {
            val id = call.parameters["id"]!!.toUuid("id")
            val change = call.receive<AccountAction>()
            if (change.action == "stop") {
                sessions.stop(id.toString(), change.attempt)
            } else if (change.action == "resume" || change.action == "trial") {
                if (change.action == "trial") sessions.change(id.toString(), "trial", null, null, repository)
                chat.resumeCodex(id, change.key, change.once, change.normal, change.disableImageGen)
            } else sessions.change(id.toString(), change.action, change.key, change.model, repository)
            call.respond(mapOf("ok" to true))
        }
        get("/dialog/{id}/details/{message}") {
            val id = call.parameters["id"]!!.toUuid("id")
            val message = call.parameters["message"]!!.toUuid("message")
            val entry = chat.getConversationFlow(id).value.getMessageNodeByMessageId(message)
                ?: conversations.getConversationById(id, seedBaseline = false)?.getMessageNodeByMessageId(message)
            val reply = entry?.messages?.find { it.id == message } ?: throw NotFoundException("No message")
            val receipt = reply.codex ?: throw NotFoundException("No details")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val timing = reply.codexTiming
            // Older clients place the whole message's counters directly beside the last account.
            val details = if (timing == null || timing.sameSource == true) {
                ResponseDetails(receipt, reply.usage, reply.usageComplete, reply.contextLength)
            } else {
                ResponseDetails(receipt, null, null, null, if (timing.sameSource == false) "mixed" else "unknown")
            }
            call.respond(details)
        }
        get("/accounts") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val options = repository.preferences.value
            call.respond(AccountList(
                true,
                repository.accounts.value.map {
                    AccountView(it.key, it.displayIdentity(), it.enabled, it.tokenStatus.name, it.usage, it.isAvailable(),
                        it.models.filter { model -> model.listed && model.slug !in it.deniedModels },
                        it.catalogAt, it.catalogFailed, freePlan = it.freePlan())
                },
                manager.status.value, transport = options.transport,
                informed = options.informed, fastInformed = options.fastInformed,
            ))
        }
        post("/accounts") {
            val command = call.receive<AccountAction>()
            val account = command.key?.let { key ->
                repository.accounts.value.find { it.key == key } ?: throw NotFoundException("Codex account missing")
            }
            when (command.action) {
                "auto", "http", "websocket" -> repository.configure { it.copy(transport = command.action) }
                "device", "phone" -> manager.startLogin(account?.key, command.action == "device", fromWeb = true)
                "cancel" -> manager.cancel(command.attempt)
                "confirm" -> {
                    if (manager.status.value.phase != "confirm") throw ConflictException("No pending account")
                    manager.confirm(command.attempt)
                }
                else -> {
                    if (account == null) throw BadRequestException("Missing Codex account")
                    when (command.action) {
                        "enable", "disable" -> repository.setEnabled(account.id, command.action == "enable")
                        "delete" -> repository.delete(account.id)
                        "refresh" -> refreshCodexAccountAndCatalog(codexProvider, account.id, settingsStore)
                        else -> throw BadRequestException("Unknown Codex operation")
                    }
                }
            }
            call.respond(mapOf("ok" to true))
        }
    }
}

internal suspend fun refreshCodexAccountAndCatalog(
    provider: CodexProvider,
    accountId: String,
    settingsStore: SettingsStore? = null,
) {
    provider.repository.refreshAccount(accountId)
    val codexSetting = settingsStore?.settingsFlow?.value?.providers
        ?.filterIsInstance<ProviderSetting.Codex>()
        ?.let { configured -> configured.firstOrNull { it.enabled } ?: configured.firstOrNull() }
        ?: ProviderSetting.Codex()
    val catalogError = runCatching {
        provider.refreshCatalog(codexSetting, forced = true, accountId = accountId)
    }.exceptionOrNull()
    if (catalogError is CancellationException) throw catalogError
}
