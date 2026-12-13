package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.rikkihub.data.board.modules.AmbientModule
import me.rerere.rikkihub.data.board.modules.ArtifactModule
import me.rerere.rikkihub.data.board.modules.BuiltinCardModule
import me.rerere.rikkihub.data.board.modules.BuiltinImageModule
import me.rerere.rikkihub.data.board.modules.BuiltinMapModule
import me.rerere.rikkihub.data.board.modules.BuiltinStatusModule
import me.rerere.rikkihub.data.board.modules.ClockModule
import me.rerere.rikkihub.data.board.modules.CorkboardModule
import me.rerere.rikkihub.data.board.modules.GraphModule
import me.rerere.rikkihub.data.board.modules.MessengerModule
import me.rerere.rikkihub.data.board.modules.TabletopModule

data class BoardDiagnostic(
    val severity: Severity,
    val code: String,
    val message: String,
    val path: String? = null,
) {
    enum class Severity { INFO, WARNING, ERROR }
}

sealed interface DraftCommitResult {
    data class Success(
        val appliedCount: Int,
        val diagnostics: List<BoardDiagnostic> = emptyList(),
    ) : DraftCommitResult

    data class Failure(val reason: String) : DraftCommitResult
}

data class BoardValidationContext(
    val snapshot: BoardSnapshot,
    val availableAssets: Set<String>,
    val availableIcons: Map<String, Set<String>>,
    val registeredComponentTypes: Set<String>,
)

/**
 * Thread-safe transactional facade exposed by [BoardAgent.Draft] to semantic tools and extension modules.
 * All read-modify-commit operations execute under [BoardAgent.Draft]'s monitor so parallel tool calls never race.
 */
interface BoardDraftContext {
    fun currentSnapshot(): BoardSnapshot

    fun readBlob(hash: String): String?

    fun availableAssets(): Set<String>

    fun availableIcons(): Map<String, Set<String>>

    /**
     * Keeps [bytes] as a board image named after its content, written to the board's asset folder only when the run
     * commits and the board (its state or a panel) still refers to `asset:<name>`; returns the name. Call it inside [transact] so a rejected
     * call leaves nothing behind.
     */
    fun stageAsset(extension: String, bytes: ByteArray): String

    fun commitToDraft(
        ops: List<BoardOp>,
        diagnostics: List<BoardDiagnostic> = emptyList(),
    ): DraftCommitResult

    /**
     * Runs [block] inside the draft lock with the latest snapshot and blob lookup, then atomically validates
     * and applies the returned ops without releasing the lock in between.
     */
    fun <T> transact(
        block: (snapshot: BoardSnapshot, readBlob: (String) -> String?) -> TransactPlan<T>,
    ): TransactOutcome<T>
}

data class TransactPlan<T>(
    val ops: List<BoardOp>,
    val value: T,
    val diagnostics: List<BoardDiagnostic> = emptyList(),
)

sealed interface TransactOutcome<out T> {
    data class Committed<T>(
        val value: T,
        val appliedCount: Int,
        val diagnostics: List<BoardDiagnostic>,
    ) : TransactOutcome<T>

    data class Rejected(val reason: String) : TransactOutcome<Nothing>
}

/**
 * Pluggable contract for independent board extension modules (Phase 1 built-in modules & Phase 2–4 extensions).
 * Each module declares its pure-declarative component types, optional preset asset directories, optional agent tools,
 * optional node validator, and optional main-model digest summarizer without touching core files.
 */
interface BoardExtensionModule {
    /** Must match frontend BoardModuleSpec.id (e.g. "builtin.status", "map", "clock"). */
    val id: String

    /** Pure declarative component node types owned by this module (recognized as non-script). */
    val componentTypes: Set<String>

    /** Optional asset directories under `assets/board/` scanned by [BoardPresetRegistry]. */
    val presetAssetDirs: List<String> get() = emptyList()

    /** Optional high-level semantic tools registered into [BoardAgent.Draft] (auto-bridged to `agy` as `rk__*`). */
    fun tools(draft: BoardDraftContext): List<Tool> = emptyList()

    /** Optional node validation producing micro-diagnostics for the board agent. */
    fun validateNode(node: JsonObject, ctx: BoardValidationContext): List<BoardDiagnostic> = emptyList()

    /** Optional compact deterministic summary appended to main-model `<board>` notes; null = omit. */
    fun summarizeForMainModel(
        snapshot: BoardSnapshot,
        blobs: Map<String, String>,
        settings: BoardSettings,
    ): String? = null
}

/** Core declarative component types rendered natively by `board.js` (excluding `"html"`, which is iframe-scripted). */
object BoardCoreTypes {
    val DECLARATIVE: Set<String> = setOf(
        "column",
        "row",
        "grid",
        "card",
        "list",
        "text",
        "divider",
        "bar",
        "gauge",
        "chip",
        "kv",
        "tags",
        "image",
        "button",
        "timeline",
        "items",
        "tabs",
        "map",
        "icon",
    )

    fun allDeclarative(modules: List<BoardExtensionModule>): Set<String> =
        DECLARATIVE + modules.flatMap { it.componentTypes }
}

/** Single-point registration table for built-in extension modules. */
object BoardModules {
    val BUILTIN: List<BoardExtensionModule> = listOf(
        BuiltinStatusModule,
        BuiltinCardModule,
        BuiltinImageModule,
        BuiltinMapModule,
        ArtifactModule,
        ClockModule,
        GraphModule,
        MessengerModule,
        CorkboardModule,
        TabletopModule,
        AmbientModule,
    )
}
