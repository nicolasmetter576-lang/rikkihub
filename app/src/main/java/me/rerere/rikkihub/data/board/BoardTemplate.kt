package me.rerere.rikkihub.data.board

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.uuid.Uuid

/**
 * A starting board: the ops that set it up, and design notes for whoever maintains it. Templates are data, not
 * code, so more can be added without touching the protocol: they may only add notes and starting content.
 */
data class BoardTemplate(
    val id: String,
    val name: String,
    val description: String,
    /** Model-facing design notes, sent to the maintainer next to the user's own instructions. */
    val guide: String,
    val ops: List<BoardOp>,
    private val images: List<File> = emptyList(),
) {
    suspend fun assets(): Map<String, ByteArray> = withContext(Dispatchers.IO) {
        images.associate { it.name to it.readBytes() }
    }
}

/**
 * The templates offered when a board is created. Built-ins live in `assets/board/templates/<id>/<lang>.json`; the
 * same layout under `filesDir/board/templates/` adds more (where template plugins install), and wins on the same id.
 * Boards the user saves as templates go there too, under ids starting with [USER_PREFIX].
 */
class BoardTemplates(private val context: Context) {
    @Serializable
    private class TemplateFile(
        val name: String,
        val description: String = "",
        val guide: String = "",
        val ops: JsonArray = JsonArray(emptyList()),
        val images: List<String> = emptyList(),
    )

    private val installedRoot = File(context.filesDir, "board/templates")

    private val _revision = MutableStateFlow(0)

    /** Bumped whenever the user saves or deletes a template. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    suspend fun list(locale: Locale = Locale.getDefault()): List<BoardTemplate> = withContext(Dispatchers.IO) {
        val installed = installedRoot.listFiles { file -> file.isDirectory && !file.name.startsWith(".saving-") }.orEmpty().map { it.name }.sorted()
        (BUILT_IN.filter { it !in installed } + installed).mapNotNull { load(it, locale) }
    }

    suspend fun get(id: String, locale: Locale = Locale.getDefault()): BoardTemplate? = withContext(Dispatchers.IO) { load(id, locale) }

    private fun load(id: String, locale: Locale): BoardTemplate? {
        val text = languages(locale).firstNotNullOfOrNull { lang ->
            File(installedRoot, "$id/$lang.json").takeIf { it.isFile }?.readText()
                ?: if (id in BUILT_IN) runCatching { context.assets.open("board/templates/$id/$lang.json").bufferedReader().use { it.readText() } }.getOrNull()
                else null
        } ?: return null
        return runCatching {
            val file = JsonInstant.decodeFromString(TemplateFile.serializer(), text)
            val images = file.images.map { name ->
                require(BoardRepository.isValidAssetName(name))
                File(installedRoot, "$id/images/$name")
            }
            BoardTemplate(id, file.name, file.description, file.guide, BoardOp.parseList(file.ops), images)
        }.onFailure { Log.w(TAG, "bad board template $id", it) }.getOrNull()
    }

    /**
     * Saves a board as a template of the user's: its panels, theme and state as the starting ops, and [guide] as the
     * design notes. It is written as the English file, which every UI language falls back to.
     */
    suspend fun save(
        name: String,
        guide: String,
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
        assetDir: File,
    ): Int = withContext(Dispatchers.IO) {
        val ops = buildJsonArray {
            if (snapshot.theme.isNotEmpty()) add(buildJsonObject { put("op", "theme.set"); put("value", snapshot.theme) })
            snapshot.panels.forEach { panel ->
                add(buildJsonObject {
                    put("op", "panel.add")
                    put("id", panel.id)
                    put("title", panel.title)
                    put("type", panel.type.name.lowercase())
                    put("content", blobs.getValue(panel.contentHash))
                    panel.dockHash?.let { put("dock", blobs.getValue(it)) }
                    put("pinned", panel.pinned)
                    put("collapsed", panel.collapsed)
                    put("background", panel.background)
                    put("bare", panel.bare)
                    if (panel.dockOnly) put("dockOnly", true)
                    if (panel.tray) put("tray", true)
                    if (panel.userLocked) put("userLocked", true)
                    panel.presetId?.let { put("presetId", it) }
                })
            }
            if (snapshot.state.isNotEmpty()) add(buildJsonObject { put("op", "state.set"); put("value", snapshot.state) })
        }
        val refs = BoardReachableAssets.collectReferencedAssetNames(snapshot, blobs, revealHidden = true) +
            BoardCharacterPackBridge.collectReachableAssetNames(snapshot, blobs)
        val images = refs.map { File(assetDir, it) }.filter { it.isFile }
        val id = USER_PREFIX + Uuid.random().toString().take(8)
        val staging = File(installedRoot, ".saving-$id")
        try {
            staging.mkdirs()
            images.forEach { it.copyTo(File(staging, "images/${it.name}")) }
            val template = TemplateFile(name, guide = guide, ops = ops, images = images.map { it.name })
            File(staging, "en.json").writeText(JsonInstant.encodeToString(TemplateFile.serializer(), template))
            if (!staging.renameTo(File(installedRoot, id))) throw IOException("Cannot save template")
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
        _revision.update { it + 1 }
        refs.size - images.size
    }

    /** Deletes a template the user saved; other templates cannot be deleted here. */
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        require(id.startsWith(USER_PREFIX))
        WorkspaceSafeDelete.deleteTreeNoFollow(File(installedRoot, id))
        _revision.update { it + 1 }
    }

    /** The UI language first, then English. */
    private fun languages(locale: Locale) = listOf(locale.language, "en").distinct()

    companion object {
        const val USER_PREFIX = "user-"
        private const val TAG = "BoardTemplates"
        private val BUILT_IN = listOf("roleplay-v2", "blank", "roleplay")
    }
}
