package me.rerere.rikkihub.data.siwc

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.await
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthCallback
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.oauth.AesGcmCredentialCipher
import me.rerere.rikkihub.data.oauth.awaitNetworkUnblocked
import me.rerere.rikkihub.data.oauth.writeFileAtomically
import me.rerere.rikkihub.di.FORCE_HTTP1_PREFERENCE
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import okhttp3.FormBody
import okhttp3.Request
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class SiwcPermit internal constructor(internal val epoch: Any, internal val modelId: Uuid, internal val slug: String)

@Serializable
internal data class SiwcAccount(
    val clientId: String,
    val subject: String? = null,
    val email: String? = null,
    val tokens: SiwcTokens? = null,
    val pending: SiwcTokens? = null,
    val limited: Boolean = false,
    val revocationUnconfirmed: Boolean = false,
    val welcomed: Boolean = false,
    val catalog: List<String> = emptyList(),
    val catalogDefaults: List<Model> = emptyList(),
    val efforts: Map<String, List<String>> = emptyMap(),
    val summaries: Set<String> = emptySet(),
    val noSearch: Set<String> = emptySet(),
)

@Serializable
internal data class SiwcState(
    val host: String = "urn:uuid:${UUID.randomUUID()}",
    val accounts: List<SiwcAccount> = emptyList(),
    val active: String? = null,
) {
    val selected get() = accounts.find { it.clientId == active }

    fun replace(account: SiwcAccount): SiwcState {
        val updated = accounts.toMutableList()
        val index = updated.indexOfFirst { it.clientId == account.clientId }
        if (index < 0) updated.add(account) else updated[index] = account
        return copy(accounts = updated)
    }
}

private fun siwcCatalog(payload: JsonObject): List<Model> {
    return (payload["models"] as JsonArray).filterIsInstance<JsonObject>().mapNotNull { entry ->
        if (entry.field("visibility") != "list") return@mapNotNull null
        val slug = entry.field("slug")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val image = (entry["input_modalities"] as? JsonArray)?.contains(JsonPrimitive("image")) == true
        val reasoning = listOf("supported_reasoning_levels", "supported_reasoning_efforts").any {
            (entry[it] as? JsonArray)?.isNotEmpty() == true
        }
        Model(
            id = Uuid.parse(UUID.nameUUIDFromBytes("siwc/$slug".encodeToByteArray()).toString()),
            modelId = slug,
            displayName = entry.field("display_name")?.takeIf { it.isNotBlank() } ?: slug,
            contextLength = entry.field("context_window")?.toIntOrNull()?.takeIf { it > 0 }
                ?: me.rerere.ai.provider.DEFAULT_MODEL_CONTEXT_LENGTH,
            inputModalities = if (image) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT),
            abilities = buildList {
                add(ModelAbility.TOOL)
                if (reasoning) add(ModelAbility.REASONING)
            },
        )
    }.distinctBy { it.modelId }
}

internal class SiwcAccounts(
    internal val protocol: SiwcProtocol,
    private val read: () -> SiwcState?,
    private val write: (SiwcState) -> Unit,
    private val publish: suspend ((List<Model>) -> List<Model>) -> Unit,
) {
    companion object {
        fun create(context: Context, settings: SettingsStore): SiwcAccounts {
            val file = File(context.noBackupFilesDir, "siwc_accounts.enc")
            val cipher = AesGcmCredentialCipher("rikkihub_siwc_accounts")
            val forceHttp1 = context.readBooleanPreference(FORCE_HTTP1_PREFERENCE, false)
            return SiwcAccounts(
                SiwcProtocol(client = SiwcProtocol.defaultClient(forceHttp1)),
                read = {
                    if (file.exists()) Json.decodeFromString<SiwcState>(cipher.decrypt(file.readBytes()).decodeToString())
                    else null
                },
                write = { writeFileAtomically(file, cipher.encrypt(Json.encodeToString(it).encodeToByteArray())) },
                publish = { update ->
                    settings.update { latest ->
                        latest.copy(providers = latest.providers.map {
                            if (it is ProviderSetting.Siwc && it.id == DEFAULT_SIWC_PROVIDER_ID) {
                                it.copy(models = update(it.models))
                            } else it
                        })
                    }
                },
            )
        }
    }

    private val mutex = Mutex()
    private val mutable = MutableStateFlow<SiwcState?>(null)
    val state = mutable.asStateFlow()
    private val jobs = mutableSetOf<Job>()
    @Volatile private var epoch = Any()
    private var signInAttempt: SiwcAttempt? = null

    private suspend fun clearCatalog() {
        publish { emptyList() }
    }

    private fun save(next: SiwcState): SiwcState {
        write(next)
        mutable.value = next
        return next
    }

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            mutable.value ?: read()?.also { mutable.value = it } ?: save(SiwcState())
        }
    }

    fun permit(model: Model) = SiwcPermit(epoch, model.id, model.modelId)

    // Earlier versions only kept the slugs. Capture the original catalog before the first web edit.
    suspend fun rememberCatalogDefaults(models: List<Model>) = withContext(Dispatchers.IO) {
        load()
        mutex.withLock {
            val current = state.value!!
            val account = current.selected ?: return@withLock
            if (account.catalogDefaults.isNotEmpty() || account.catalog.isEmpty()) return@withLock
            val defaults = models.filter { it.modelId in account.catalog }.map {
                Model(
                    id = it.id, modelId = it.modelId, displayName = it.displayName, contextLength = it.contextLength,
                    inputModalities = it.inputModalities, abilities = it.abilities,
                )
            }
            save(current.replace(account.copy(catalogDefaults = defaults)))
        }
    }

    private fun invalidate() {
        signInAttempt = null
        epoch = Any()
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    suspend fun signIn(context: Context, account: SiwcAccount?) {
        val host = load().host
        val attempt = SiwcAttempt(account?.clientId, host)
        mutex.withLock { signInAttempt = attempt }
        val server = OAuthLoopbackCallbackServer(
            callbackPath = "/auth/callback",
            returnMessage = context.getString(R.string.siwc_return),
        )
        val session = server.openSession(context, attempt.state)
        try {
            val url = attempt.authorize(session.redirectUri, account?.tokens?.idToken, account?.tokens?.granted == false)
            CustomTabsOAuthAuthorizationLauncher.launch(context, url)
            val callback = session.awaitCallback(5.minutes) ?: throw SiwcFailure("callback_timeout")
            withTimeoutOrNull(10_000) { context.awaitNetworkUnblocked() }
            mutex.withLock {
                if (signInAttempt !== attempt) throw SiwcFailure("selection_changed")
                exchange(attempt, session.redirectUri, callback)
            }
        } finally {
            withContext(NonCancellable) {
                session.close()
                mutex.withLock { if (signInAttempt === attempt) signInAttempt = null }
            }
        }
    }

    internal suspend fun exchange(attempt: SiwcAttempt, redirect: String, callback: OAuthCallback) =
        withContext(Dispatchers.IO) {
            val id = attempt.issued(callback)
            val before = state.value!!
            val existing = before.accounts.find { it.clientId == id }
            if (attempt.clientId == null && existing != null || attempt.hostId != before.host) {
                throw SiwcFailure("registration_conflict")
            }
            val profile = existing ?: SiwcAccount(id).also { save(before.replace(it)) }
            val data = protocol.token(id, FormBody.Builder().add("grant_type", "authorization_code")
                .add("code", callback.code!!).add("redirect_uri", redirect).add("code_verifier", attempt.verifier))
            val tokens = siwcTokens(data)
            val (subject, email) = protocol.verify(tokens, id, attempt.nonce, profile.subject)
            currentCoroutineContext().ensureActive()
            val verified = profile.copy(subject = subject, email = email, tokens = tokens, pending = null,
                catalog = emptyList(), revocationUnconfirmed = false)
            invalidate()
            save(before.replace(verified).copy(active = id))
            if (before.active != id || !tokens.granted) clearCatalog()
        }

    suspend fun select(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = state.value!!
            val account = current.accounts.single { it.clientId == id && it.tokens != null }
            invalidate()
            save(current.replace(account.copy(catalog = emptyList(), catalogDefaults = emptyList())).copy(active = id))
            clearCatalog()
        }
    }

    suspend fun acknowledge() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = state.value!!
            val account = current.selected ?: return@withLock
            save(current.replace(account.copy(welcomed = true)))
        }
    }

    suspend fun signOut(id: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = state.value!!
            val account = current.accounts.single { it.clientId == id }
            signInAttempt = null
            if (current.active == id) invalidate()
            val refresh = (account.pending ?: account.tokens)?.refresh
            withContext(NonCancellable) {
                val confirmed = refresh == null || protocol.revoke(id, refresh)
                save(current.replace(account.copy(tokens = null, pending = null, catalog = emptyList(), catalogDefaults = emptyList(),
                    limited = false, revocationUnconfirmed = !confirmed)))
                if (current.active == id) clearCatalog()
                confirmed
            }
        }
    }

    // A rotating grant must be durable before JWKS retrieval, even if the caller goes away.
    private suspend fun fresh(): SiwcAccount = withContext(NonCancellable) {
        var profile = state.value!!.selected ?: throw SiwcFailure("sign_in_required")
        val previous = profile.tokens ?: throw SiwcFailure("sign_in_required")
        val now = System.currentTimeMillis()
        if (profile.pending == null) {
            if (!previous.granted) throw SiwcFailure("plan_permission_required")
            if (previous.expires > now + 60_000 || now < previous.earliest || previous.refresh == null) {
                if (previous.expires <= now) throw SiwcFailure("sign_in_required")
                return@withContext profile
            }
        }
        try {
            val rotation = profile.pending ?: run {
                val result = protocol.token(profile.clientId, FormBody.Builder().add("grant_type", "refresh_token")
                    .add("refresh_token", previous.refresh!!))
                val replacement = siwcTokens(result, previous)
                if ("id_token" in result) {
                    profile = profile.copy(pending = replacement)
                    save(state.value!!.replace(profile))
                }
                replacement
            }
            if (profile.pending != null) {
                protocol.verify(rotation, profile.clientId, null, profile.subject)
            }
            profile = profile.copy(tokens = rotation, pending = null)
            save(state.value!!.replace(profile))
            if (!rotation.granted) {
                clearCatalog()
                throw SiwcFailure("plan_permission_required")
            }
            if (rotation.expires <= System.currentTimeMillis()) throw SiwcFailure("refresh_required")
            profile
        } catch (error: SiwcFailure) {
            if (error.terminalRefresh || error.code in setOf("invalid_id_token", "invalid_token_response")) {
                invalidate()
                save(state.value!!.replace(profile.copy(tokens = null, pending = null, catalog = emptyList(), catalogDefaults = emptyList())))
                clearCatalog()
            }
            throw error
        }
    }

    suspend fun refreshCatalog() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val account = fresh()
            val request = Request.Builder().url("$SIWC_RESOURCE/models")
                .header("Authorization", "Bearer ${account.tokens!!.access}").build()
            val payload = protocol.auth.newCall(request).await().use {
                if (!it.isSuccessful) throw siwcHttpError(it)
                Json.parseToJsonElement(it.body.string()).jsonObject
            }
            val models = siwcCatalog(payload)
            val previous = account.catalogDefaults.associateBy { it.modelId }
            publish { current ->
                val saved = current.associateBy { it.modelId }
                models.map { model ->
                    val existing = saved[model.modelId] ?: return@map model
                    // Follow catalog changes only for fields the user has left at their previous defaults.
                    val old = previous[model.modelId] ?: existing
                    existing.copy(
                        displayName = if (existing.displayName == old.displayName) model.displayName else existing.displayName,
                        contextLength = if (existing.contextLength == old.contextLength) model.contextLength else existing.contextLength,
                        inputModalities = if (existing.inputModalities == old.inputModalities) model.inputModalities else existing.inputModalities,
                        abilities = if (existing.abilities == old.abilities) model.abilities else existing.abilities,
                        tools = existing.tools.intersect(setOf(BuiltInTools.Search)),
                    )
                }
            }
            val entries = (payload["models"] as JsonArray).filterIsInstance<JsonObject>()
                .filter { it.field("visibility") == "list" }.associateBy { it.field("slug") }
            val capabilities = models.associate { it.modelId to entries.getValue(it.modelId) }
            save(state.value!!.replace(account.copy(
                catalog = models.map { it.modelId },
                catalogDefaults = models,
                limited = false,
                efforts = capabilities.mapValues { (_, entry) ->
                    ((entry["supported_reasoning_levels"] ?: entry["supported_reasoning_efforts"]) as? JsonArray)
                        .orEmpty().mapNotNull { (it as? JsonObject)?.field("effort") ?: (it as? JsonPrimitive)?.content }
                },
                summaries = capabilities.filterValues {
                    (it.field("supports_reasoning_summary_parameter") ?: it.field("supports_reasoning_summaries")) == "true"
                }.keys.toSet(),
                noSearch = capabilities.filterValues {
                    it.field("supports_web_search") == "false" || it.field("web_search_tool_type") == "disabled"
                }.keys.toSet(),
            )))
            if (models.isEmpty()) throw SiwcFailure("no_models")
        }
    }

    suspend fun <T> authorized(permit: SiwcPermit, model: Model, send: suspend (SiwcAccount) -> T): T {
        load()
        val job = currentCoroutineContext()[Job]!!
        val verified = mutex.withLock {
            if (permit.epoch !== epoch || model.id != permit.modelId || model.modelId != permit.slug) {
                throw SiwcFailure("selection_changed")
            }
            val current = state.value!!.selected ?: throw SiwcFailure("sign_in_required")
            if (current.limited) throw SiwcFailure("subscription_sharing_usage_limit_exceeded")
            if (current.tokens == null) throw SiwcFailure("sign_in_required")
            if (!current.tokens.granted) throw SiwcFailure("plan_permission_required")
            if (model.modelId !in current.catalog) throw SiwcFailure("refresh_catalog")
            val account = fresh()
            currentCoroutineContext().ensureActive()
            jobs.add(job)
            account
        }
        try {
            return send(verified)
        } catch (error: SiwcFailure) {
            if (error.limited) mutex.withLock {
                val current = state.value!!
                if (permit.epoch === epoch) save(current.replace(current.selected!!.copy(limited = true)))
            }
            throw error
        } finally {
            withContext(NonCancellable) { mutex.withLock { jobs.remove(job) } }
        }
    }
}
