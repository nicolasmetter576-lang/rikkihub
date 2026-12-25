package me.rerere.rikkihub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

/** Null means no mutation. Keys are resolved against the latest list, never filtered UI indices. */
internal fun reorderProvidersByKey(
    providers: List<ProviderSetting>,
    searchQuery: String,
    fromKey: Any?,
    toKey: Any?,
): List<ProviderSetting>? {
    if (searchQuery.isNotBlank() || fromKey == toKey) return null
    val from = providers.indexOfFirst { it.id == fromKey }
    val to = providers.indexOfFirst { it.id == toKey }
    if (from < 0 || to < 0 || providers.map { it.id }.distinct().size != providers.size) return null
    return providers.toMutableList().apply { add(to, removeAt(from)) }
}

internal fun reorderProvidersByStep(
    providers: List<ProviderSetting>,
    searchQuery: String,
    id: Uuid,
    step: Int,
): List<ProviderSetting>? {
    if (step == 0 || searchQuery.isNotBlank()) return null
    val index = providers.indexOfFirst { it.id == id }
    if (index < 0) return null
    val neighbor = providers.getOrNull(index + step) ?: return null
    return reorderProvidersByKey(providers, searchQuery, id, neighbor.id)
}

internal fun topProviderIdAfterReorder(
    before: List<ProviderSetting>,
    after: List<ProviderSetting>?,
): Uuid? {
    val newTop = after?.firstOrNull()?.id ?: return null
    return newTop.takeIf { it != before.firstOrNull()?.id }
}
