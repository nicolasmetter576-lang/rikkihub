package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class CodexAccountRepository internal constructor(
    initial: CodexAccountState,
    private val client: OkHttpClient,
    private val json: Json,
    private val persist: (CodexAccountState) -> Unit,
) {
    internal constructor(store: CodexCredentialStore, client: OkHttpClient, json: Json) :
        this(store.read(), client, json, store::write)

    private val mutex = Mutex()
    private var state = initial.copy(accounts = initial.accounts.map { account ->
        val normalized = if (account.tokenStatus != CodexTokenStatus.INVALID && account.expiresAt <= System.currentTimeMillis()) {
            account.copy(tokenStatus = CodexTokenStatus.EXPIRED)
        } else account
        if (normalized.planType == null &&
            normalized.tokenStatus != CodexTokenStatus.INVALID &&
            normalized.tokenStatus != CodexTokenStatus.EXPIRED
        ) {
            val hinted = parseCodexPlanType(normalized.accessToken, normalized.chatgptAccountId, json)
            if (hinted != null) normalized.copy(planType = hinted) else normalized
        } else normalized
    })
    private val _accounts = MutableStateFlow(state.accounts)
    val accounts: StateFlow<List<CodexAccount>> = _accounts.asStateFlow()
    private val refreshing = ConcurrentHashMap<String, CompletableDeferred<CodexAccount>>()
    private val tokenClient by lazy {
        client.newBuilder().retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build()
    }

    internal fun loginCandidate(tokenJson: String): CodexAccount {
        val token = json.parseToJsonElement(tokenJson).jsonObject
        val idToken = token["id_token"]?.jsonPrimitive?.contentOrNull ?: error("Missing ID token")
        val accessToken = token["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        val identity = parseCodexIdentity(idToken, json, accessToken)
        val existing = accounts.value.firstOrNull {
            it.chatgptAccountId == identity.accountId &&
                if (it.userId.isNotBlank() && identity.userId.isNotBlank()) it.userId == identity.userId
                else it.email.isNotBlank() && it.email == identity.email
        }
        return CodexAccount(
            id = existing?.id ?: "${identity.userId.ifBlank { identity.email }}:${identity.accountId}",
            userId = identity.userId,
            name = identity.name,
            email = identity.email,
            chatgptAccountId = identity.accountId,
            accessToken = accessToken ?: error("Missing access token"),
            refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                ?: existing?.refreshToken ?: error("Missing refresh token"),
            expiresAt = token.expiry(),
            tokenStatus = CodexTokenStatus.AVAILABLE,
            planType = identity.planType,
        )
    }

    internal suspend fun saveLogin(candidate: CodexAccount, mismatched: Boolean): CodexAccount = mutex.withLock {
        val previous = state.accounts.find { it.id == candidate.id }
        val saved = candidate.copy(
            enabled = previous?.enabled ?: !mismatched, usage = previous?.usage,
            models = previous?.models.orEmpty(), verifiedInputs = previous?.verifiedInputs.orEmpty(),
        )
        updateState(state.copy(accounts = if (previous == null) state.accounts + saved else
            state.accounts.map { if (it.id == saved.id) saved else it }))
        saved
    }

    internal fun byKey(key: String) = accounts.value.find { it.key == key }
        ?: error("Codex account not found")

    private val options = MutableStateFlow(state)
    internal val preferences = options.asStateFlow()

    internal suspend fun configure(transform: (CodexAccountState) -> CodexAccountState) = mutex.withLock {
        updateState(transform(state))
    }

    internal suspend fun catalog(account: CodexAccount, models: List<CodexCapability>?, started: Long) =
        mutex.withLock {
            replaceAccount(account.id) {
                when {
                    it.accessToken != account.accessToken || it.catalogAt > started -> it
                    models == null -> it.copy(catalogFailed = true)
                    else -> it.copy(
                        models = models, catalogAt = started, catalogFailed = false,
                        deniedModels = it.deniedModels - models.map { m -> m.slug }.toSet(),
                    )
                }
            }
        }

    internal suspend fun verified(account: CodexAccount, model: String, inputs: Set<String>) = mutex.withLock {
        replaceAccount(account.id) {
            if (it.accessToken != account.accessToken) it else it.copy(
                verifiedInputs = it.verifiedInputs + inputs.map { input -> "$model/$input" },
                deniedModels = it.deniedModels - model,
                models = if (it.models.any { cap -> cap.slug == model }) it.models
                    else it.models + CodexCapability(model, model, listed = false),
            )
        }
    }

    internal suspend fun denied(account: CodexAccount, model: String) = mutex.withLock {
        replaceAccount(account.id) {
            if (it.accessToken == account.accessToken) it.copy(deniedModels = it.deniedModels + model) else it
        }
    }

    internal suspend fun select(
        required: CodexRequirements,
        runId: String,
        assigned: String?,
        task: Boolean,
        preferred: String? = null,
        approvedTrial: String? = null,
        approvedImageTrial: String? = null,
    ): CodexTurn = mutex.withLock {
        val accounts = state.accounts
        val candidates = accounts.filter { assigned == null || it.key == assigned }
        if (candidates.isEmpty()) throw CodexSelectionError(listOf(if (assigned == null) "account" else "relink"))
        val reasons = candidates.associate { it.key to required.conflicts(it, assigned != null) }
        val available = candidates.filter { reasons.getValue(it.key).isEmpty() }
        if (available.isEmpty()) {
            val eligible = candidates.filter { it.isAvailable() }
            throw CodexSelectionError(eligible.ifEmpty { candidates }.flatMap { reasons.getValue(it.key) }.distinct())
        }
        val start = if (task) state.taskIndex else state.nextAccountIndex
        val imageEligible = available.filter { required.imageGenerationReason(it) == null }
        val pool = if (assigned == null && imageEligible.isNotEmpty()) imageEligible else available
        val preferredAccount = pool.find { it.key == preferred }
        val approvedAccount = if (preferredAccount == null && assigned == null &&
            (!approvedTrial.isNullOrBlank() || !approvedImageTrial.isNullOrBlank())
        ) {
            pool.find { candidate ->
                val img = if (task) null else required.imageTrial(candidate)
                val inp = required.trial(candidate)
                val imgMatches = img == null || img == approvedImageTrial
                val inpMatches = inp == null || inp == approvedTrial
                (img != null || inp != null) && imgMatches && inpMatches
            } ?: pool.find { candidate ->
                val img = if (task) null else required.imageTrial(candidate)
                val inp = required.trial(candidate)
                (img != null && img == approvedImageTrial) ||
                    (inp != null && inp == approvedTrial)
            }
        } else null
        val account = preferredAccount ?: approvedAccount ?: run {
            val index = selectCodexAccountIndex(accounts, start) { it in pool }
                ?: throw CodexSelectionError(listOf("account"))
            accounts[index]
        }
        val imageTrial = if (task) null else required.imageTrial(account)
        val imageApproved = imageTrial != null && imageTrial == approvedImageTrial
        if (imageTrial != null && !imageApproved) throw CodexSelectionError(listOf("trial"), imageTrial)
        val trial = required.trial(account)
        if (trial != null && trial != approvedTrial) throw CodexSelectionError(listOf("trial"), trial)
        if (assigned == null && preferredAccount == null) {
            val next = (accounts.indexOf(account) + 1) % accounts.size
            updateState(if (task) state.copy(taskIndex = next) else state.copy(nextAccountIndex = next))
        }
        val model = required.model
        val context = account.models.find { it.slug == model.modelId }?.context
        CodexTurn(
            id = runId,
            key = account.key,
            model = model.modelId,
            pinned = assigned != null,
            fast = required.fast,
            contextLength = model.codexWindow(context),
            modelUuid = model.id.toString(),
            approvedImageTrial = imageTrial.takeIf { imageApproved },
        )
    }

    internal suspend fun fresh(account: CodexAccount, rejected: Boolean = false): CodexAccount {
        val current = byKey(account.key)
        if (current.accessToken != account.accessToken) return current
        if (!rejected && current.tokenStatus != CodexTokenStatus.INVALID &&
            current.expiresAt > System.currentTimeMillis() + REFRESH_MARGIN_MS
        ) return current

        val pending = CompletableDeferred<CodexAccount>()
        val other = refreshing.putIfAbsent(account.key, pending)
        if (other != null) return other.await()
        try {
            // A refresh grant may be consumed even if the initiating chat is cancelled.
            return withContext(Dispatchers.IO + NonCancellable) {
                val latest = byKey(account.key)
                val result = if (latest.accessToken != current.accessToken) latest else renew(latest)
                pending.complete(result)
                result
            }
        } catch (e: Throwable) {
            pending.completeExceptionally(e)
            throw e
        } finally {
            refreshing.remove(account.key, pending)
        }
    }

    internal suspend fun updateUsage(account: CodexAccount, usage: CodexUsageSnapshot) = mutex.withLock {
        replaceAccount(account.id) { current ->
            val old = current.usage
            if (current.accessToken != account.accessToken || old != null && old.updatedAt > usage.updatedAt) current
            else current.copy(usage = usage.copy(
                primary = usage.primary ?: old?.primary,
                secondary = usage.secondary ?: old?.secondary,
            ))
        }
    }

    suspend fun setEnabled(accountId: String, enabled: Boolean) = mutex.withLock {
        replaceAccount(accountId) { it.copy(enabled = enabled) }
    }

    internal suspend fun markInvalid(account: CodexAccount) = mutex.withLock {
        replaceAccount(account.id) {
            if (it.accessToken == account.accessToken) it.copy(tokenStatus = CodexTokenStatus.INVALID) else it
        }
    }

    suspend fun delete(accountId: String) = mutex.withLock {
        updateState(state.copy(accounts = state.accounts.filterNot { it.id == accountId }, nextAccountIndex = 0))
    }

    suspend fun refreshAccount(accountId: String): CodexAccount {
        var current = fresh(accounts.value.first { it.id == accountId })
        repeat(2) { attempt ->
            val request = Request.Builder()
                .url("$CODEX_BASE_URL/wham/usage")
                .header("Authorization", "Bearer ${current.accessToken}")
                .header("ChatGPT-Account-Id", current.chatgptAccountId)
                .header("originator", "codex_cli_rs")
                .header("Accept", "application/json")
                .build()
            val observed = System.currentTimeMillis()
            val usage = withContext(Dispatchers.IO) {
                client.newCall(request).await().use { response ->
                    if (response.code == 401 && attempt == 0) return@use null
                    check(response.isSuccessful) { "Codex usage HTTP ${response.code}" }
                    parseCodexUsage(json.parseToJsonElement(response.body.string()).jsonObject).copy(updatedAt = observed)
                }
            }
            if (usage == null) current = fresh(current, rejected = true)
            else return mutex.withLock {
                replaceAccount(accountId) {
                    if (it.accessToken == current.accessToken && (it.usage?.updatedAt ?: 0) <= observed) {
                        it.copy(tokenStatus = CodexTokenStatus.AVAILABLE, usage = usage)
                    } else it
                }
                byKey(current.key)
            }
        }
        error("Codex usage unavailable")
    }

    suspend fun refreshAll(): Int {
        var failures = 0
        accounts.value.forEach { account ->
            try {
                refreshAccount(account.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failures++
            }
        }
        return failures
    }

    private suspend fun renew(account: CodexAccount): CodexAccount {
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", CodexOAuthManager.CLIENT_ID)
            .add("refresh_token", account.refreshToken)
            .add("scope", CodexOAuthManager.REFRESH_SCOPES)
            .build()
        val request = Request.Builder().url(CodexOAuthManager.TOKEN_URL).post(body).build()
        val token = tokenClient.newCall(request).await().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                if (isCodexRefreshAuthenticationFailure(response.code, raw, json)) markInvalid(account)
                error("Codex refresh HTTP ${response.code}")
            }
            json.parseToJsonElement(raw).jsonObject
        }
        val access = token["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
            ?: error("Missing refreshed access token")
        val idToken = token["id_token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        val planType = resolveCodexPlanType(idToken, access, account.chatgptAccountId, json)
        return mutex.withLock {
            replaceAccount(account.id) { latest ->
                if (latest.accessToken != account.accessToken || latest.refreshToken != account.refreshToken) latest
                else latest.copy(
                    accessToken = access,
                    refreshToken = token["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                        ?: account.refreshToken,
                    expiresAt = token.expiry(),
                    tokenStatus = CodexTokenStatus.AVAILABLE,
                    planType = planType,
                )
            }
            byKey(account.key)
        }
    }

    private fun JsonObject.expiry() = System.currentTimeMillis() +
        (get("expires_in")?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L) * 1000

    private suspend fun replaceAccount(accountId: String, transform: (CodexAccount) -> CodexAccount) {
        updateState(state.copy(accounts = state.accounts.map { if (it.id == accountId) transform(it) else it }))
    }

    private suspend fun updateState(newState: CodexAccountState) {
        if (newState == state) return
        withContext(Dispatchers.IO + NonCancellable) {
            persist(newState)
            state = newState
            options.value = newState
            _accounts.value = newState.accounts
        }
    }

    companion object {
        const val CODEX_BASE_URL = "https://chatgpt.com/backend-api"
        private const val REFRESH_MARGIN_MS = 60_000L
    }
}

internal fun isCodexRefreshAuthenticationFailure(statusCode: Int, responseBody: String, json: Json): Boolean {
    if (statusCode == 401) return true
    if (statusCode != 400) return false
    val code = runCatching {
        val body = json.parseToJsonElement(responseBody).jsonObject
        when (val error = body["error"]) {
            is JsonObject -> error["code"]?.jsonPrimitive?.contentOrNull
            is JsonPrimitive -> error.contentOrNull
            else -> body["code"]?.jsonPrimitive?.contentOrNull
        }
    }.getOrNull()
    return code in setOf("invalid_grant", "invalid_token", "refresh_token_expired", "refresh_token_invalidated",
        "refresh_token_reused", "invalid_refresh_token")
}

internal fun selectCodexAccountIndex(
    accounts: List<CodexAccount>,
    startIndex: Int,
    nowMillis: Long = System.currentTimeMillis(),
    accepts: (CodexAccount) -> Boolean = { true },
): Int? {
    if (accounts.isEmpty()) return null
    repeat(accounts.size) { offset ->
        val index = (startIndex + offset).mod(accounts.size)
        if (accounts[index].isAvailable(nowMillis) && accepts(accounts[index])) return index
    }
    return null
}
