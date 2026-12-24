package me.rerere.ai.provider

import me.rerere.ai.ccdisguise.ClaudeCodeDisguiseConfig
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleClient
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.ImageEncodeCache
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.File

/**
 * Provider管理器，负责注册和获取Provider实例
 */
class ProviderManager(
    client: OkHttpClient,
    cacheDir: File? = null,
    identityDir: File? = null,
    generationCalls: Call.Factory = client,
    ccDisguiseConfigProvider: () -> ClaudeCodeDisguiseConfig = { ClaudeCodeDisguiseConfig() },
) {
    val credentialPool: CredentialPool = CredentialPool()
    val deepSeekTitleClient: DeepSeekTitleClient = DeepSeekTitleClient(client, credentialPool)

    // 存储已注册的Provider实例
    private val providers = mutableMapOf<String, Provider<*>>()

    init {
        if (cacheDir != null) {
            ImageEncodeCache.init(cacheDir)
        }
        // 注册默认Provider
        registerProvider("openai", OpenAIProvider(client, credentialPool, generationCalls))
        registerProvider("google", GoogleProvider(client, credentialPool, generationCalls))
        registerProvider("claude", ClaudeProvider(client, identityDir, ccDisguiseConfigProvider, credentialPool, generationCalls))
    }

    /**
     * 注册Provider实例
     *
     * @param name Provider名称
     * @param provider Provider实例
     */
    fun registerProvider(name: String, provider: Provider<*>) {
        providers[name] = provider
    }

    /**
     * 获取Provider实例
     *
     * @param name Provider名称
     * @return Provider实例，如果不存在则返回null
     */
    fun getProvider(name: String): Provider<*> {
        return providers[name] ?: throw IllegalArgumentException("Provider not found: $name")
    }

    /**
     * 根据ProviderSetting获取对应的Provider实例
     *
     * @param setting Provider设置
     * @return Provider实例，如果不存在则返回null
     */
    fun <T : ProviderSetting> getProviderByType(setting: T): Provider<T> {
        @Suppress("UNCHECKED_CAST")
        return when (setting) {
            is ProviderSetting.OpenAI -> getProvider("openai")
            is ProviderSetting.Google -> getProvider("google")
            is ProviderSetting.Claude -> getProvider("claude")
            is ProviderSetting.Siwc -> getProvider("siwc")
            is ProviderSetting.Codex -> getProvider("codex")
            is ProviderSetting.Devin -> getProvider("devin")
            is ProviderSetting.AntigravityCli -> getProvider("antigravity_cli")
            is ProviderSetting.Antigravity -> getProvider("antigravity")
        } as Provider<T>
    }
}
