package me.rerere.rikkihub.data.management.ports

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardBlueprintSpec
import me.rerere.rikkihub.data.board.BoardIdentifiers
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPresetSpec
import me.rerere.rikkihub.data.board.BoardSkinSpec
import me.rerere.rikkihub.data.management.common.ManagementDomain
import me.rerere.rikkihub.data.management.common.ObjectRef
import me.rerere.rikkihub.data.management.common.ReadSetEntry
import me.rerere.rikkihub.data.management.common.VersionToken
import me.rerere.rikkihub.data.management.persistence.ParticipationStore
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
enum class BoardAssetKind(
    val wire: String,
    val subDir: String,
    val collectionId: String,
) {
    PRESET("preset", BoardPresetRegistry.DIR_PRESETS, BoardAssetCollections.PRESETS),
    SKIN("skin", BoardPresetRegistry.DIR_SKINS, BoardAssetCollections.SKINS),
    BLUEPRINT("blueprint", BoardPresetRegistry.DIR_BLUEPRINTS, BoardAssetCollections.BLUEPRINTS),
    ;

    companion object {
        fun fromWire(wire: String): BoardAssetKind? =
            entries.firstOrNull { it.wire.equals(wire.trim(), ignoreCase = true) }
    }
}

/** Frozen collection namespace for board presets, skins, and blueprints under `StoreKind.USER_FILES`. */
object BoardAssetCollections {
    const val PREFIX = "files.board."
    const val PRESETS = "files.board.presets"
    const val SKINS = "files.board.skins"
    const val BLUEPRINTS = "files.board.blueprints"

    fun forKind(kind: BoardAssetKind): String = kind.collectionId

    fun kindForCollection(collectionId: String): BoardAssetKind? = when (collectionId) {
        PRESETS -> BoardAssetKind.PRESET
        SKINS -> BoardAssetKind.SKIN
        BLUEPRINTS -> BoardAssetKind.BLUEPRINT
        else -> null
    }

    fun objectRef(kind: BoardAssetKind, id: String): ObjectRef =
        ObjectRef(ManagementDomain.BOARD_ASSET, "${kind.wire}:$id")

    fun collectionRef(kind: BoardAssetKind): ObjectRef =
        ObjectRef(ManagementDomain.BOARD_ASSET, "collection:${kind.collectionId}")

    fun parseObjectRef(ref: ObjectRef): Pair<BoardAssetKind, String>? {
        if (ref.domain != ManagementDomain.BOARD_ASSET) return null
        val sep = ref.id.indexOf(':')
        if (sep <= 0 || sep == ref.id.lastIndex) return null
        val kind = BoardAssetKind.fromWire(ref.id.substring(0, sep)) ?: return null
        val id = ref.id.substring(sep + 1)
        return kind to id
    }
}

/**
 * Durable typed storage operations for user board assets (`files.board_asset.v1`, `StoreKind.USER_FILES`).
 * Writes target canonical single-item `<id>.json` files under `filesDir/board/{presets,skins,blueprints}/`.
 */
@Serializable
sealed interface BoardAssetStoreOp : StoreOperation {
    override val store: StoreKind get() = StoreKind.USER_FILES
    val kind: BoardAssetKind
    val id: String

    @Serializable
    data class Put(
        override val kind: BoardAssetKind,
        override val id: String,
        val json: String,
        val previousJson: String? = null,
        val containsCustomScript: Boolean = false,
        val scriptDigest: String? = null,
        override val objectRefs: List<ObjectRef>,
        override val summaryKey: String = "board_asset.put",
    ) : BoardAssetStoreOp

    @Serializable
    data class Delete(
        override val kind: BoardAssetKind,
        override val id: String,
        val previousJson: String,
        override val objectRefs: List<ObjectRef>,
        override val summaryKey: String = "board_asset.delete",
    ) : BoardAssetStoreOp
}

/** Direct file operation executed by [BoardAssetManagementPort.applyOperation]. */
sealed interface BoardAssetFileOp {
    val kind: BoardAssetKind
    val id: String

    data class Put(
        override val kind: BoardAssetKind,
        override val id: String,
        val json: String,
        val containsCustomScript: Boolean = false,
        val scriptDigest: String? = null,
    ) : BoardAssetFileOp

    data class Delete(
        override val kind: BoardAssetKind,
        override val id: String,
    ) : BoardAssetFileOp
}

data class BoardAssetApplyResult(
    val kind: BoardAssetKind,
    val id: String,
    val previousBytes: ByteArray?,
    val afterToken: VersionToken?,
    val inverseOp: BoardAssetStoreOp,
)

data class BoardAssetSummary(
    val kind: BoardAssetKind,
    val id: String,
    val name: String,
    val category: String?,
    val description: String,
    val tags: List<String>,
    val builtIn: Boolean,
    val containsCustomScript: Boolean,
    val contentDigest: String,
    val token: VersionToken,
)

data class BoardAssetItem(
    val kind: BoardAssetKind,
    val id: String,
    val name: String,
    val category: String?,
    val description: String,
    val tags: List<String>,
    val builtIn: Boolean,
    val containsCustomScript: Boolean,
    val rawBytes: ByteArray,
    val rawJson: String,
    val contentDigest: String,
    val token: VersionToken,
)

/**
 * Board asset (USER_FILES) side of management: reads built-in + user specs from [BoardPresetRegistry],
 * validates safe IDs and canonical filesystem boundaries, writes canonical single-item `<id>.json`
 * files under `filesDir/board/{presets,skins,blueprints}/` with atomic temp-file + rename, reloads
 * [BoardPresetRegistry] after every mutation, and persists idempotent receipts + inverse data for Undo.
 */
class BoardAssetManagementPort(
    val presetRegistry: BoardPresetRegistry,
    private val receiptsDir: File,
    private val epochProvider: suspend () -> Long = { 1L },
    private val participation: ParticipationStore? = null,
) : StoreGateway {
    override val store: StoreKind = StoreKind.USER_FILES

    private val writeMutex: Mutex = rootMutexFor(presetRegistry.userRoot)

    suspend fun currentEpoch(): Long = epochProvider()

    override suspend fun storageEpoch(): Long = currentEpoch()

    // ------------------------------------------------------------------ typed item read/list

    suspend fun listItems(kind: BoardAssetKind): List<BoardAssetSummary> = withContext(Dispatchers.IO) {
        val catalog = presetRegistry.ensureLoaded()
        val epoch = currentEpoch()
        collectItems(catalog, kind, epoch).map { item ->
            BoardAssetSummary(
                kind = item.kind,
                id = item.id,
                name = item.name,
                category = item.category,
                description = item.description,
                tags = item.tags,
                builtIn = item.builtIn,
                containsCustomScript = item.containsCustomScript,
                contentDigest = item.contentDigest,
                token = item.token,
            )
        }
    }

    suspend fun readItem(kind: BoardAssetKind, id: String): BoardAssetItem? = withContext(Dispatchers.IO) {
        if (!isSafeId(id)) return@withContext null
        val catalog = presetRegistry.ensureLoaded()
        val epoch = currentEpoch()
        readItemFromCatalog(catalog, kind, id, epoch)
    }

    suspend fun applyOperation(op: BoardAssetFileOp): BoardAssetApplyResult = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val target = resolveUserFile(op.kind, op.id)
            val previousBytes = if (target.isFile && !Files.isSymbolicLink(target.toPath())) {
                readBoundedBytes(target)
            } else null
            val previousJson = previousBytes?.toString(Charsets.UTF_8)

            when (op) {
                is BoardAssetFileOp.Put -> {
                    writeAtomic(target, op.json)
                }
                is BoardAssetFileOp.Delete -> {
                    require(previousBytes != null) { "User ${op.kind.wire} '${op.id}' does not exist" }
                    Files.delete(target.toPath())
                }
            }

            presetRegistry.reload()
            val ref = BoardAssetCollections.objectRef(op.kind, op.id)
            val afterToken = currentToken(ref)
            val inverseOp: BoardAssetStoreOp = when (op) {
                is BoardAssetFileOp.Put -> if (previousJson != null) {
                    BoardAssetStoreOp.Put(
                        kind = op.kind,
                        id = op.id,
                        json = previousJson,
                        previousJson = op.json,
                        objectRefs = listOf(ref),
                        summaryKey = "board_asset.undo_put",
                    )
                } else {
                    BoardAssetStoreOp.Delete(
                        kind = op.kind,
                        id = op.id,
                        previousJson = op.json,
                        objectRefs = listOf(ref),
                        summaryKey = "board_asset.undo_create",
                    )
                }
                is BoardAssetFileOp.Delete -> BoardAssetStoreOp.Put(
                    kind = op.kind,
                    id = op.id,
                    json = requireNotNull(previousJson),
                    previousJson = null,
                    objectRefs = listOf(ref),
                    summaryKey = "board_asset.undo_delete",
                )
            }

            BoardAssetApplyResult(
                kind = op.kind,
                id = op.id,
                previousBytes = previousBytes,
                afterToken = afterToken,
                inverseOp = inverseOp,
            )
        }
    }

    // ------------------------------------------------------------------ ManagementReadPort projection

    suspend fun snapshotIds(collectionId: String): List<String> {
        val kind = BoardAssetCollections.kindForCollection(collectionId)
            ?: throw IllegalArgumentException("Unknown board asset collection '$collectionId'")
        return listItems(kind).map { it.id }
    }

    suspend fun readObjectJson(collectionId: String, id: String): JsonObject? {
        val kind = BoardAssetCollections.kindForCollection(collectionId)
            ?: throw IllegalArgumentException("Unknown board asset collection '$collectionId'")
        val item = readItem(kind, id) ?: return null
        val parsedSpec: JsonElement = runCatching { JsonInstant.parseToJsonElement(item.rawJson) }.getOrNull()
            ?: JsonNull
        return buildJsonObject {
            put("id", item.id)
            put("kind", item.kind.wire)
            put("name", item.name)
            item.category?.let { put("category", it) }
            put("description", item.description)
            put("tags", JsonArray(item.tags.map(::JsonPrimitive)))
            put("builtIn", item.builtIn)
            put("containsCustomScript", item.containsCustomScript)
            put("contentDigest", item.contentDigest)
            put("rawJson", item.rawJson)
            put("spec", parsedSpec)
        }
    }

    suspend fun objectToken(collectionId: String, id: String): VersionToken? {
        val kind = BoardAssetCollections.kindForCollection(collectionId)
            ?: throw IllegalArgumentException("Unknown board asset collection '$collectionId'")
        return currentToken(BoardAssetCollections.objectRef(kind, id))
    }

    // ------------------------------------------------------------------ StoreGateway tokens

    override suspend fun currentToken(ref: ObjectRef): VersionToken? {
        if (ref.domain != ManagementDomain.BOARD_ASSET) {
            throw IllegalArgumentException("Object does not belong to BOARD_ASSET")
        }
        if (ref.id.startsWith("collection:")) {
            return collectionToken(ref.id.removePrefix("collection:"))
        }
        val (kind, id) = BoardAssetCollections.parseObjectRef(ref) ?: return null
        return readItem(kind, id)?.token
    }

    override suspend fun collectionToken(collectionId: String): VersionToken = withContext(Dispatchers.IO) {
        val kind = BoardAssetCollections.kindForCollection(collectionId)
            ?: throw IllegalArgumentException("Unknown board asset collection '$collectionId'")
        val items = listItems(kind)
        val digest = RoomManagementPort.digest64(
            items.joinToString("\n") { "${it.id}|${it.builtIn}|${it.contentDigest}" }
        )
        VersionToken(currentEpoch(), 0L, digest)
    }

    // ------------------------------------------------------------------ StoreGateway apply / reconcile / compensate

    override suspend fun apply(
        op: StoreOperation,
        operationId: String,
        expected: List<ReadSetEntry>,
    ): StoreReceipt = writeMutex.withLock {
        require(op is BoardAssetStoreOp && op.store == store) { "Not a board asset file operation" }
        val fingerprint = RoomManagementPort.fingerprint(op)
        readReceipt(operationId)?.let { stored ->
            val receipt = JsonInstant.decodeFromString(StoreReceipt.serializer(), stored)
            require(receipt.operationFingerprint == fingerprint) { "Operation ID changed payload" }
            return@withLock receipt
        }
        verifyExpected(expected)

        val detail = withContext(Dispatchers.IO) {
            val target = resolveUserFile(op.kind, op.id)
            val existingUserBytes = if (target.isFile && !Files.isSymbolicLink(target.toPath())) {
                readBoundedBytes(target)
            } else null

            when (op) {
                is BoardAssetStoreOp.Put -> {
                    writeAtomic(target, op.json)
                    if (existingUserBytes == null) "created" else "updated"
                }
                is BoardAssetStoreOp.Delete -> {
                    if (existingUserBytes == null) {
                        throw ConcurrencyConflict(
                            BoardAssetCollections.objectRef(op.kind, op.id),
                            null,
                            null,
                            null,
                        )
                    }
                    Files.delete(target.toPath())
                    "deleted"
                }
            }
        }

        presetRegistry.reload()

        val afterTokens = buildList {
            for (ref in op.objectRefs) {
                currentToken(ref)?.let { add(TokenRef(ref, it)) }
            }
            val collRef = BoardAssetCollections.collectionRef(op.kind)
            add(TokenRef(collRef, collectionToken(op.kind.collectionId)))
        }.distinctBy { it.ref }

        val receipt = StoreReceipt(
            operationId = operationId,
            store = store,
            appliedAtMillis = System.currentTimeMillis(),
            afterTokens = afterTokens,
            detail = detail,
            operationFingerprint = fingerprint,
            storageEpoch = currentEpoch(),
        )
        writeReceipt(operationId, JsonInstant.encodeToString(StoreReceipt.serializer(), receipt))
        receipt
    }

    override suspend fun reconcile(op: StoreOperation, operationId: String): OperationFact {
        readReceipt(operationId)?.let { stored ->
            val receipt = JsonInstant.decodeFromString(StoreReceipt.serializer(), stored)
            return if (receipt.operationFingerprint == RoomManagementPort.fingerprint(op)) {
                OperationFact(OperationFactStatus.APPLIED, receipt)
            } else {
                OperationFact(OperationFactStatus.UNKNOWN)
            }
        }
        return OperationFact(OperationFactStatus.UNKNOWN)
    }

    override suspend fun compensate(
        op: StoreOperation,
        operationId: String,
        afterTokens: List<TokenRef>,
    ): CompensationResult = writeMutex.withLock {
        if (op !is BoardAssetStoreOp) {
            return@withLock CompensationResult(CompensationStatus.FAILED, reason = "Not a board asset operation")
        }
        if (afterTokens.isEmpty()) {
            return@withLock CompensationResult(CompensationStatus.FAILED, reason = "Missing afterTokens baseline")
        }
        for (tokenRef in afterTokens) {
            val current = currentToken(tokenRef.ref)
            if (current != tokenRef.token) {
                return@withLock CompensationResult(
                    CompensationStatus.SKIPPED_TOKEN_MISMATCH,
                    reason = "Board asset changed since step applied",
                )
            }
        }
        val target = resolveUserFile(op.kind, op.id)
        withContext(Dispatchers.IO) {
            when (op) {
                is BoardAssetStoreOp.Put -> {
                    val prev = op.previousJson
                    if (prev != null) {
                        writeAtomic(target, prev)
                    } else if (target.isFile && !Files.isSymbolicLink(target.toPath())) {
                        Files.delete(target.toPath())
                    }
                }
                is BoardAssetStoreOp.Delete -> {
                    writeAtomic(target, op.previousJson)
                }
            }
        }
        presetRegistry.reload()
        val after = buildList {
            for (ref in op.objectRefs) {
                currentToken(ref)?.let { add(TokenRef(ref, it)) }
            }
            val collRef = BoardAssetCollections.collectionRef(op.kind)
            add(TokenRef(collRef, collectionToken(op.kind.collectionId)))
        }.distinctBy { it.ref }
        val receipt = StoreReceipt(
            operationId = operationId,
            store = store,
            appliedAtMillis = System.currentTimeMillis(),
            afterTokens = after,
            detail = "compensated",
            operationFingerprint = RoomManagementPort.fingerprint(op),
            storageEpoch = currentEpoch(),
        )
        writeReceipt(operationId, JsonInstant.encodeToString(StoreReceipt.serializer(), receipt))
        CompensationResult(CompensationStatus.APPLIED, receipt = receipt)
    }

    override suspend fun writeParticipation(record: ParticipationRecord) {
        require(record.store == store)
        participation?.write(store, record)
    }

    override suspend fun readParticipation(operationId: String): ParticipationRecord? =
        participation?.read(store, operationId)

    override suspend fun pendingParticipations(): List<ParticipationRecord> =
        participation?.pending().orEmpty().filter { it.store == store }

    override suspend fun releaseParticipation(operationId: String) {
        val store = participation ?: return
        val record = store.read(this.store, operationId) ?: return
        store.write(
            this.store,
            record.copy(
                phase = ParticipationPhase.RELEASED,
                fenceHeld = false,
                updatedAtMillis = System.currentTimeMillis(),
            ),
        )
    }

    // ------------------------------------------------------------------ internals

    private suspend fun verifyExpected(expected: List<ReadSetEntry>) {
        for (entry in expected) {
            when (entry) {
                is ReadSetEntry.Object -> {
                    val actual = currentToken(entry.ref)
                    if (actual != entry.expected) {
                        throw ConcurrencyConflict(entry.ref, null, entry.expected, actual)
                    }
                }
                is ReadSetEntry.Collection -> {
                    val actual = collectionToken(entry.collectionId)
                    if (actual != entry.expected) {
                        throw ConcurrencyConflict(null, entry.collectionId, entry.expected, actual)
                    }
                }
            }
        }
    }

    private fun collectItems(catalog: BoardPresetCatalog, kind: BoardAssetKind, epoch: Long): List<BoardAssetItem> =
        when (kind) {
            BoardAssetKind.PRESET -> catalog.presets.keys.sorted().mapNotNull { id ->
                readItemFromCatalog(catalog, kind, id, epoch)
            }
            BoardAssetKind.SKIN -> catalog.skins.keys.sorted().mapNotNull { id ->
                readItemFromCatalog(catalog, kind, id, epoch)
            }
            BoardAssetKind.BLUEPRINT -> catalog.blueprints.keys.sorted().mapNotNull { id ->
                readItemFromCatalog(catalog, kind, id, epoch)
            }
        }

    private fun readItemFromCatalog(
        catalog: BoardPresetCatalog,
        kind: BoardAssetKind,
        id: String,
        epoch: Long,
    ): BoardAssetItem? {
        return when (kind) {
            BoardAssetKind.PRESET -> {
                val reg = catalog.presets[id] ?: return null
                val builtIn = reg.origin == BoardAssetOrigin.BUILTIN
                val rawBytes = readCanonicalBytes(kind, id, builtIn) {
                    BoardPackCodec.EXPORT_JSON.encodeToString(BoardPresetSpec.serializer(), reg.spec)
                }
                buildItem(
                    kind = kind,
                    id = reg.spec.id,
                    name = reg.spec.name,
                    category = reg.spec.category,
                    description = reg.spec.description,
                    tags = reg.spec.tags,
                    builtIn = builtIn,
                    containsCustomScript = reg.containsCustomScript,
                    rawBytes = rawBytes,
                    epoch = epoch,
                )
            }
            BoardAssetKind.SKIN -> {
                val reg = catalog.skins[id] ?: return null
                val builtIn = reg.origin == BoardAssetOrigin.BUILTIN
                val rawBytes = readCanonicalBytes(kind, id, builtIn) {
                    BoardPackCodec.EXPORT_JSON.encodeToString(BoardSkinSpec.serializer(), reg.spec)
                }
                buildItem(
                    kind = kind,
                    id = reg.spec.id,
                    name = reg.spec.name,
                    category = null,
                    description = reg.spec.description,
                    tags = reg.spec.tags,
                    builtIn = builtIn,
                    containsCustomScript = false,
                    rawBytes = rawBytes,
                    epoch = epoch,
                )
            }
            BoardAssetKind.BLUEPRINT -> {
                val reg = catalog.blueprints[id] ?: return null
                val builtIn = reg.origin == BoardAssetOrigin.BUILTIN
                val rawBytes = readCanonicalBytes(kind, id, builtIn) {
                    BoardPackCodec.EXPORT_JSON.encodeToString(BoardBlueprintSpec.serializer(), reg.spec)
                }
                buildItem(
                    kind = kind,
                    id = reg.spec.id,
                    name = reg.spec.name,
                    category = null,
                    description = reg.spec.description,
                    tags = reg.spec.tags,
                    builtIn = builtIn,
                    containsCustomScript = reg.containsCustomScript,
                    rawBytes = rawBytes,
                    epoch = epoch,
                )
            }
        }
    }

    private fun readCanonicalBytes(
        kind: BoardAssetKind,
        id: String,
        builtIn: Boolean,
        fallbackJson: () -> String,
    ): ByteArray {
        if (!builtIn && isSafeId(id)) {
            val file = runCatching { resolveUserFile(kind, id) }.getOrNull()
            if (file != null && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return readBoundedBytes(file)
            }
        }
        return fallbackJson().toByteArray(Charsets.UTF_8)
    }

    private fun buildItem(
        kind: BoardAssetKind,
        id: String,
        name: String,
        category: String?,
        description: String,
        tags: List<String>,
        builtIn: Boolean,
        containsCustomScript: Boolean,
        rawBytes: ByteArray,
        epoch: Long,
    ): BoardAssetItem {
        val digest = sha256(rawBytes)
        val gen = if (builtIn) 0L else 1L
        val rev = RoomManagementPort.digest64("${if (builtIn) "builtin" else "user"}|$digest")
        return BoardAssetItem(
            kind = kind,
            id = id,
            name = name,
            category = category,
            description = description,
            tags = tags,
            builtIn = builtIn,
            containsCustomScript = containsCustomScript,
            rawBytes = rawBytes,
            rawJson = rawBytes.toString(Charsets.UTF_8),
            contentDigest = digest,
            token = VersionToken(epoch, gen, rev),
        )
    }

    private fun resolveUserFile(kind: BoardAssetKind, id: String): File {
        require(isSafeId(id)) { "Invalid board asset id '$id'" }
        val userRoot = presetRegistry.userRoot.canonicalFile
        val dir = File(userRoot, kind.subDir)
        require(!Files.isSymbolicLink(dir.toPath())) { "Board asset directory must not be a symlink" }
        val dirCanon = dir.canonicalFile.toPath()
        val target = File(dir, "$id.json")
        require(!Files.isSymbolicLink(target.toPath())) { "Board asset file must not be a symlink" }
        val targetCanon = target.canonicalFile.toPath()
        require(targetCanon.startsWith(dirCanon) && targetCanon.parent == dirCanon) {
            "Board asset path escapes target directory"
        }
        return target
    }

    private fun readBoundedBytes(file: File): ByteArray {
        require(file.length() <= MAX_ASSET_JSON_BYTES) { "Board asset file exceeds read budget" }
        return file.readBytes()
    }

    private fun writeAtomic(target: File, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_ASSET_JSON_BYTES) { "Board asset JSON exceeds ${MAX_ASSET_JSON_BYTES / 1024} KB limit" }
        val parent = requireNotNull(target.parentFile)
        if (!parent.exists()) check(parent.mkdirs()) { "Cannot create board asset directory" }
        require(!Files.isSymbolicLink(parent.toPath())) { "Board asset directory must not be a symlink" }
        val temp = File.createTempFile(".${target.name}-", ".tmp", parent)
        try {
            temp.outputStream().use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun receiptFile(operationId: String): File {
        val digest = sha256(operationId.toByteArray(Charsets.UTF_8))
        return File(receiptsDir, "$digest.json")
    }

    private suspend fun readReceipt(operationId: String): String? = withContext(Dispatchers.IO) {
        receiptFile(operationId).takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }?.readText()
    }

    private suspend fun writeReceipt(operationId: String, json: String) = withContext(Dispatchers.IO) {
        if (!receiptsDir.exists()) receiptsDir.mkdirs()
        val target = receiptFile(operationId)
        val temp = File.createTempFile(".board-receipt-", ".tmp", receiptsDir)
        try {
            temp.outputStream().use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    companion object {
        /** Single asset JSON limit: leaves headroom for durable step envelope (1 MiB) with previousJson for Undo. */
        const val MAX_ASSET_JSON_BYTES = 400 * 1024

        private val rootMutexes = ConcurrentHashMap<String, Mutex>()

        internal fun rootMutexFor(userRoot: File): Mutex =
            rootMutexes.computeIfAbsent(userRoot.canonicalPath) { Mutex() }

        fun isSafeId(id: String): Boolean =
            id.isNotBlank() &&
                !id.startsWith('.') &&
                !id.contains('/') &&
                !id.contains('\\') &&
                !id.contains("..") &&
                id.none { it < ' ' } &&
                BoardIdentifiers.isSafeAssetId(id)

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
