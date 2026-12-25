package me.rerere.rikkihub.ui.theme

import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.ReadingDrafts
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationConflictException

private fun ReadingChoice.substitute(ids: Map<String, String>): ReadingChoice = when (this) {
    is ReadingChoice.Fixed -> ReadingChoice.Fixed(ids[id] ?: id)
    is ReadingChoice.Auto -> ReadingChoice.Auto(ids[light] ?: light, ids[dark] ?: dark)
    ReadingChoice.Inherit, ReadingChoice.Original -> this
}

private fun ReadingChoice.ids(): Set<String> = when (this) {
    is ReadingChoice.Fixed -> setOf(id)
    is ReadingChoice.Auto -> setOf(light, dark)
    ReadingChoice.Inherit, ReadingChoice.Original -> emptySet()
}

private fun stale(): Nothing = throw MutationConflictException("Reading appearance was edited elsewhere")

private fun ReadingSettings.mergeChanges(before: ReadingSettings, after: ReadingSettings): ReadingSettings {
    fun <T> merge(old: T, next: T, latest: T): T = when {
        next == old -> latest
        latest == old || latest == next -> next
        else -> stale()
    }
    fun mergeChoice(old: ReadingChoice, next: ReadingChoice, latest: ReadingChoice): ReadingChoice {
        if (old is ReadingChoice.Auto && next is ReadingChoice.Auto && latest is ReadingChoice.Auto) {
            return ReadingChoice.Auto(merge(old.light, next.light, latest.light), merge(old.dark, next.dark, latest.dark))
        }
        return merge(old, next, latest)
    }
    val names = presets.toMutableMap()
    for (id in before.presets.keys + after.presets.keys) {
        val old = before.presets[id]
        val next = after.presets[id]
        if (old == next) continue
        // Editing a single-use style must not unexpectedly change another scene that has just adopted it.
        if (old != null && (references(id) != before.references(id))) stale()
        val value = merge(old, next, presets[id])
        if (value != null && presets.any { (key, item) ->
                key != id && item.style.name == value.style.name && before.presets[key] != item
            }) stale()
        if (value == null) names.remove(id) else names[id] = value
    }
    val changed = scenes.toMutableMap()
    for (scene in ReadingScene.entries) {
        val old = before.choice(scene)
        val next = after.choice(scene)
        if (old == next) continue
        val resolved = mergeChoice(old, next, choice(scene))
        if (resolved == ReadingChoice.Original) changed.remove(scene) else changed[scene] = resolved
    }
    val default = mergeChoice(before.defaults, after.defaults, defaults)
    if (before.defaults != after.defaults && ReadingScene.entries.any {
            (choice(it) == ReadingChoice.Inherit) != (before.choice(it) == ReadingChoice.Inherit)
        }) stale()
    val result = copy(
        presets = names,
        scenes = changed,
        defaults = default,
        assistantOverrides = assistantOverrides - (before.assistantOverrides - after.assistantOverrides) +
            (after.assistantOverrides - before.assistantOverrides),
        recentColors = if (before.recentColors == after.recentColors) recentColors
            else (after.recentColors + recentColors).distinct().take(8),
    )
    for (id in (changed.values + default).flatMap { it.ids() }) {
        if (result.preset(id) == null && before.preset(id) != null) stale()
    }
    return result
}

private fun ReadingSettings.references(id: String) = buildList {
    for (scene in listOf(null) + ReadingScene.entries) {
        val binding = resolve(choice(scene))
        if (binding is ReadingChoice.Auto) {
            if (binding.light == id) add(scene to R.string.setting_page_color_mode_light)
            if (binding.dark == id) add(scene to R.string.setting_page_color_mode_dark)
        } else if (binding is ReadingChoice.Fixed && binding.id == id) {
            add(scene to null)
        }
    }
}

internal class ReadingEditor(
    private val context: Context,
    private val store: SettingsStore,
    private val scope: CoroutineScope,
    initial: Settings,
    val scene: ReadingScene?,
    private val assistant: State<Assistant?>,
) {
    private val epoch = initial.readEpoch
    val files = ReadingDrafts(context)
    val assistantId get() = assistant.value?.takeIf { scene == ReadingScene.CHAT && it.hasReadingBackdrop }?.id?.toString()
    var saved by mutableStateOf(initial.appearance.reading)
        private set
    var choice by mutableStateOf(saved.choice(scene))
        private set
    var targets by mutableStateOf(emptySet<ReadingScene>())
    var assistantOverride by mutableStateOf(assistantId in saved.assistantOverrides)
    var busy by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<Int?>(null)
    var recents by mutableStateOf(saved.recentColors)
    private val builtinNames = mapOf(
        "warm" to context.getString(R.string.reading_warm),
        "jade" to context.getString(R.string.reading_jade),
        "rice" to context.getString(R.string.reading_rice),
    )
    private data class Draft(val source: String?, val preset: ReadingPreset, val update: Boolean)
    private var edits by mutableStateOf(emptyMap<String, Draft>())
    val builtinIds get() = builtinNames.keys
    val ids get() = builtinIds + saved.presets.keys
    val resolved get() = saved.resolve(choice)

    val alsoAffected: Set<Int>
        get() = buildSet {
            if (scene == null) {
                for (other in ReadingScene.entries) if (saved.choice(other) == ReadingChoice.Inherit) add(other.title)
            }
            targets.forEach { add(it.title) }
            for (key in choice.ids()) {
                val source = edits[key]?.takeIf { it.update }?.source ?: continue
                for ((other, _) in saved.references(source)) {
                    if (other != scene) add(other?.title ?: R.string.reading_default)
                }
            }
        }
    val usesAssistant get() = assistantId != null && !assistantOverride

    fun perform(error: Int, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        feedback = null
        scope.launch {
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                feedback = error
            } finally {
                busy = false
            }
        }
    }

    fun preset(id: String?): ReadingPreset? {
        val item = edits[id]?.preset ?: saved.preset(id) ?: return null
        val title = builtinNames[id] ?: return item
        return item.copy(style = item.style.copy(name = title))
    }

    fun name(id: String?) = preset(id)?.style?.name ?: context.getString(R.string.reading_original)

    fun references(id: String): List<String> = saved.references(id).map { (scene, mode) ->
        val title = context.getString(scene?.title ?: R.string.reading_default)
        if (mode == null) title else title + " · " + context.getString(mode)
    }

    private fun freshName(input: String, except: String? = null, library: Map<String, ReadingPreset> = saved.presets): String {
        val stem = input.trim().ifEmpty { context.getString(R.string.reading_custom) }.take(32)
        val names = library.filterKeys { it != except }.values.mapTo(builtinNames.values.toMutableSet()) { it.style.name }
        var value = stem
        var index = 2
        while (value in names) value = stem.take(26) + " " + index++
        return value
    }

    fun bind(next: ReadingChoice) {
        choice = next
        if (next == ReadingChoice.Original) assistantOverride = false
    }

    fun choose(id: String, dark: Boolean) {
        val selection = resolved.select(id, dark)
        if (selection is ReadingChoice.Auto) {
            val other = selection.id(!dark)
            if (other != null && updating(other) && origin(other) == id) sync(other, false)
        }
        choice = selection
        if (assistantId != null) assistantOverride = true
    }

    fun edit(dark: Boolean, fallback: ReadingPreset, change: (ReadingPreset) -> ReadingPreset) {
        val id = resolved.id(dark)
        val draft = edits[id]
        if (id != null && draft != null) {
            edits = edits + (id to draft.copy(preset = change(draft.preset)))
            return
        }
        val source = preset(id) ?: fallback
        val refs = id?.let { saved.references(it) }.orEmpty()
        val other = (resolved as? ReadingChoice.Auto)?.id(!dark)
        val usedElsewhere = other != null && (other == id || origin(other) == id)
        val update = id in saved.presets && !usedElsewhere &&
            (refs.isEmpty() || refs.size == 1 && refs.first().first == scene)
        val title = if (update) source.style.name
            else freshName(context.getString(R.string.reading_copy_name, source.style.name.take(23)))
        val key = Uuid.random().toString()
        val changed = change(source.copy(style = source.style.copy(name = title)))
        edits = edits + (key to Draft(id, changed, update))
        choose(key, dark)
    }

    fun editing(id: String?) = id in edits
    fun origin(id: String?) = edits[id]?.source
    fun updating(id: String?) = edits[id]?.update == true

    fun canSync(id: String) = choice.ids().none { other ->
        other != id && updating(other) && origin(other) == origin(id)
    }

    fun sync(id: String, all: Boolean) {
        val draft = edits.getValue(id)
        val style = draft.preset.style
        val name = if (all) name(draft.source) else freshName(context.getString(R.string.reading_copy_name, style.name.take(23)))
        edits = edits + (id to draft.copy(update = all, preset = draft.preset.copy(style = style.copy(name = name))))
    }

    private suspend fun persist(next: ReadingSettings): Boolean {
        val base = saved
        val committed = files.commit {
            try {
                store.update { latest ->
                    if (latest.readEpoch != epoch) stale()
                    val merged = latest.appearance.reading.mergeChanges(base, next)
                    latest.copy(appearance = latest.appearance.copy(reading = merged))
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                feedback = SettingsWriteFailure.of(e)?.message ?: throw e
                false
            }
        }
        if (committed) saved = next
        return committed
    }

    suspend fun add(value: ReadingPreset): String? {
        val id = Uuid.random().toString()
        val item = value.copy(style = value.style.copy(name = freshName(value.style.name)))
        return id.takeIf { persist(saved.copy(presets = saved.presets + (id to item))) }
    }

    suspend fun rename(id: String, name: String): Boolean {
        val item = saved.presets.getValue(id)
        val updated = item.copy(style = item.style.copy(name = freshName(name, id)))
        if (!persist(saved.copy(presets = saved.presets + (id to updated)))) return false
        edits = edits.mapValues { (_, draft) ->
            if (draft.source == id && draft.update && draft.preset.style.name == item.style.name) {
                draft.copy(preset = draft.preset.copy(style = draft.preset.style.copy(name = updated.style.name)))
            } else draft
        }
        return true
    }

    suspend fun delete(id: String, replacement: String): Boolean {
        val mapping = mapOf(id to replacement)
        val next = saved.copy(
            presets = saved.presets - id,
            defaults = saved.defaults.substitute(mapping),
            scenes = saved.scenes.mapValues { it.value.substitute(mapping) },
        )
        if (!persist(next)) return false
        choice = choice.substitute(mapping)
        edits = edits.mapValues { (_, draft) -> if (draft.source == id) draft.copy(source = null, update = false) else draft }
        return true
    }

    suspend fun apply(): Boolean {
        val mapping = mutableMapOf<String, String>()
        val presets = saved.presets.toMutableMap()
        for (key in choice.ids()) {
            val draft = edits[key] ?: continue
            val target = draft.source?.takeIf { draft.update } ?: key
            if (target in mapping.values) {
                feedback = R.string.settings_write_conflict
                return false
            }
            val style = draft.preset.style
            val name = freshName(style.name, target, presets)
            presets[target] = draft.preset.copy(style = style.copy(name = name))
            mapping[key] = target
        }
        val selection = choice.substitute(mapping)
        val bindings = saved.scenes.toMutableMap()
        if (scene != null) bindings[scene] = selection
        for (target in targets) bindings[target] = if (scene == null) ReadingChoice.Inherit else selection
        val assistantId = assistantId
        val overrides = when {
            assistantId == null -> saved.assistantOverrides
            assistantOverride && selection != ReadingChoice.Original -> saved.assistantOverrides + assistantId
            else -> saved.assistantOverrides - assistantId
        }
        return persist(saved.copy(
            presets = presets,
            defaults = if (scene == null) selection else saved.defaults,
            scenes = bindings,
            assistantOverrides = overrides,
            recentColors = recents,
        ))
    }
}
